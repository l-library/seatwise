package com.seatwise.policy;

import com.seatwise.common.ProblemException;
import com.seatwise.ops.FeatureFlagService;
import com.seatwise.prediction.ModelGatePolicy;
import com.seatwise.prediction.ModelRepository;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/** C1 advisory quota suggestion: D3 expected waste + D1 P90, never auto-applied. */
@Service
public class QuotaAdviceService {

    private static final double MIN_COVERAGE = 0.90;

    private final JdbcTemplate jdbc;
    private final PolicyRepository policies;
    private final ModelRepository models;
    private final ModelGatePolicy gatePolicy;
    private final FeatureFlagService featureFlags;
    private final ObjectMapper objectMapper;

    public QuotaAdviceService(JdbcTemplate jdbc, PolicyRepository policies,
            ModelRepository models, ModelGatePolicy gatePolicy,
            FeatureFlagService featureFlags, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.policies = policies;
        this.models = models;
        this.gatePolicy = gatePolicy;
        this.featureFlags = featureFlags;
        this.objectMapper = objectMapper;
    }

    public Map<String, Object> advice(LocalDate from, LocalDate to) {
        LocalDate startDate = from == null ? LocalDate.now(ZoneOffset.UTC) : from;
        LocalDate endDate = to == null ? startDate.plusDays(1) : to;
        if (!startDate.isBefore(endDate)) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "from 必须早于 to");
        }
        PolicyRepository.Row policy = policies.findActive().orElse(null);
        ModelRepository.Row d1 = models.active("OCCUPANCY").orElse(null);
        ModelRepository.Row d3 = models.active("WASTE").orElse(null);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("advisory_only", true);
        body.put("applied", false);
        body.put("g4_passed", false);
        body.put("feature_flag_oversell", featureFlags.enabled("oversell"));
        body.put("policy_version", policy == null ? null : policy.version());
        body.put("occupancy_model_version", d1 == null ? null : d1.modelVersion());
        body.put("waste_model_version", d3 == null ? null : d3.modelVersion());
        body.put("window", Map.of("from", startDate.toString(), "to", endDate.toString()));
        List<Map<String, Object>> items = new ArrayList<>();
        boolean predictionEnabled = featureFlags.enabled("prediction");
        if (policy != null && d1 != null && d3 != null && predictionEnabled) {
            double maxRatio = number(parse(policy.params()).get("oversell_ratio_max"), 0.0);
            double capacityMultiplier = Math.max(0.0, maxRatio);
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT w.zone_id, w.duration_minutes, COUNT(*) AS slot_count,
                           AVG(w.expected_waste_seat_minutes) AS waste,
                           MIN(w.coverage) AS waste_coverage,
                           MAX(o.p90) AS p90,
                           MIN(o.coverage) AS d1_coverage,
                           MAX(c.active_seat_count) AS capacity
                    FROM waste_estimate w
                    JOIN occupancy_prediction o
                      ON o.zone_id = w.zone_id AND o.slot_start = w.slot_start
                     AND o.duration_minutes = w.duration_minutes AND o.model_version = ?
                    JOIN v_prediction_zone_capacity c ON c.zone_id = w.zone_id
                    WHERE w.model_version = ? AND w.slot_start >= ? AND w.slot_start < ?
                      AND w.coverage >= ? AND o.coverage >= ? AND o.p90 IS NOT NULL
                    GROUP BY w.zone_id, w.duration_minutes
                    """, d1.modelVersion(), d3.modelVersion(),
                    Timestamp.valueOf(startDate.atStartOfDay()),
                    Timestamp.valueOf(endDate.atStartOfDay()), MIN_COVERAGE, MIN_COVERAGE);
            boolean assumption = gatePolicy.assumptionOnly(d3);
            for (Map<String, Object> row : rows) {
                double waste = number(row.get("waste"), 0.0);
                double p90 = clamp(number(row.get("p90"), 0.0));
                double capacity = Math.max(1.0, number(row.get("capacity"), 1.0));
                double duration = Math.max(1.0, number(row.get("duration_minutes"), 30.0));
                double wastedSeats = waste / duration;
                double headroom = capacity * (1.0 - p90);
                double cap = capacity * capacityMultiplier;
                int extra = (int) Math.floor(Math.max(0.0,
                        Math.min(Math.min(wastedSeats, headroom), cap)));
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("zone_id", row.get("zone_id"));
                item.put("duration_minutes", row.get("duration_minutes"));
                item.put("slot_count", row.get("slot_count"));
                item.put("expected_waste_seat_minutes", round(waste));
                item.put("d1_p90", round(p90));
                item.put("waste_coverage", round(number(row.get("waste_coverage"), 0.0)));
                item.put("d1_coverage", round(number(row.get("d1_coverage"), 0.0)));
                item.put("capacity", round(capacity));
                item.put("policy_oversell_ratio_max", maxRatio);
                item.put("suggested_extra_seats", extra);
                item.put("suggested_oversell_ratio", round(extra / capacity));
                item.put("assumption_only", assumption);
                item.put("confidence", "MEDIUM");
                items.add(item);
            }
            items.sort(Comparator.comparing(item -> String.valueOf(item.get("zone_id"))));
        }
        body.put("items", items);
        if (!predictionEnabled) {
            body.put("data_notes", List.of(
                    "prediction 开关关闭，C1 不输出建议。",
                    "C1 只给建议，不自动修改配额；G4 未通过，feature_flag.oversell 保持关闭。"));
            return body;
        }
        body.put("data_notes", List.of(
                "C1 只给建议，不自动修改配额；G4 未通过，feature_flag.oversell 保持关闭。",
                "建议值按每个 slot 的平均 waste、实际 duration 与 D1 P90 计算；"
                        + "只使用 waste/D1 coverage 均达到 0.90 且 p90 非空的时段。",
                "当前 D3/D1 可使用 mock/assumption 工件。",
                "C1 不读取历史实际 waste。"));
        return body;
    }

    private Map<String, Object> parse(String json) {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> value = (Map<String, Object>) objectMapper.readValue(json, Map.class);
            return value == null ? Map.of() : value;
        } catch (RuntimeException exception) {
            return Map.of();
        }
    }

    private static double number(Object value, double fallback) {
        return value instanceof Number number ? number.doubleValue() : fallback;
    }

    private static double clamp(double value) {
        return Math.max(0.0, Math.min(1.0, value));
    }

    private static double round(double value) {
        return Math.round(value * 1_000_000.0) / 1_000_000.0;
    }
}

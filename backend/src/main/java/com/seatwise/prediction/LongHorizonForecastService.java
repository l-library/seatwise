package com.seatwise.prediction;

import com.seatwise.common.ProblemException;
import com.seatwise.insight.ForecastHistoryService;
import com.seatwise.ops.FeatureFlagService;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/** Independent seven-day hourly occupancy and probability inference. */
@Service
public class LongHorizonForecastService {

    private record ModelContract(List<String> zones, boolean usesHistory) {
    }

    private final JdbcTemplate jdbc;
    private final ForecastHistoryService history;
    private final PredictionScorer scorer;
    private final ModelRepository models;
    private final ModelGatePolicy gatePolicy;
    private final PredictionProperties properties;
    private final FeatureFlagService featureFlags;
    private final ObjectMapper mapper;

    public LongHorizonForecastService(JdbcTemplate jdbc, ForecastHistoryService history,
            PredictionScorer scorer, ModelRepository models, ModelGatePolicy gatePolicy,
            PredictionProperties properties, FeatureFlagService featureFlags, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.history = history;
        this.scorer = scorer;
        this.models = models;
        this.gatePolicy = gatePolicy;
        this.properties = properties;
        this.featureFlags = featureFlags;
        this.mapper = mapper;
    }

    public Map<String, Object> forecast(String zoneId, LocalDate from, int days) {
        if (days < 1 || days > 7) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "days 必须在 1 到 7 之间");
        }
        Map<String, Object> body = envelope(zoneId, zoneName(zoneId), from, days);
        if (!properties.isEnabled() || !featureFlags.enabled("prediction")) {
            return unavailable(body, "PREDICTION_DISABLED");
        }
        ModelRepository.Row model = models.active("ZONE_FORECAST_7D").orElse(null);
        if (model == null || !gatePolicy.publishable(model) || !scorer.available(model.artifactFile())) {
            return unavailable(body, "MODEL_UNAVAILABLE");
        }
        ModelContract contract = modelContract(model);
        if (contract == null) {
            return unavailable(body, "MODEL_UNAVAILABLE");
        }
        ForecastHistoryService.Snapshot snapshot;
        try {
            snapshot = history.snapshot(zoneId, from).orElse(null);
        } catch (DataAccessException exception) {
            return unavailable(body, "NOT_READY");
        }
        if (snapshot == null) {
            return unavailable(body, "NOT_READY");
        }
        body.put("coverage", round(snapshot.coverage()));
        if (snapshot.coverage() < 0.90) {
            return unavailable(body, "COVERAGE_INSUFFICIENT");
        }
        WeeklyForecastFeatures.Batch batch;
        try {
            batch = WeeklyForecastFeatures.build(snapshot, zoneId, contract.zones());
        } catch (IllegalArgumentException exception) {
            return unavailable(body, "NOT_READY");
        }
        float[] forecast;
        try {
            Map<String, float[]> inputs = contract.usesHistory()
                    ? Map.of("features", batch.values(), "history", batch.history())
                    : Map.of("features", batch.values());
            forecast = scorer.run(model.artifactFile(), "forecast", inputs);
        } catch (Exception exception) {
            return unavailable(body, "MODEL_UNAVAILABLE");
        }
        if (forecast.length != 168 * 3) {
            return unavailable(body, "MODEL_UNAVAILABLE");
        }
        for (int index = 0; index < forecast.length; index += 3) {
            if (!ratio(forecast[index]) || !ratio(forecast[index + 1]) || !ratio(forecast[index + 2])
                    || forecast[index] > forecast[index + 1]) {
                return unavailable(body, "MODEL_UNAVAILABLE");
            }
        }
        LocalDate target = snapshot.anchor().plusDays(1);
        List<Map<String, Object>> series = new ArrayList<>();
        for (int index = 0; index < days * 24; index++) {
            WeeklyForecastFeatures.Baseline baseline = batch.baselines().get(index % 24);
            double probability = forecast[index * 3 + 2];
            Map<String, Object> point = new LinkedHashMap<>();
            point.put("slot_start", format(target.atStartOfDay().plusHours(index)));
            point.put("hour", index % 24);
            point.put("p50", round(forecast[index * 3]));
            point.put("p90", round(forecast[index * 3 + 1]));
            point.put("find_seat_probability", round(probability));
            point.put("band", probability < 0.4 ? "LOW" : probability < 0.7 ? "MEDIUM" : "HIGH");
            point.put("baseline_p50", round(baseline.mean()));
            point.put("baseline_p90", round(baseline.p90()));
            point.put("baseline_capacity", round(baseline.capacity()));
            series.add(point);
        }
        body.put("available", true);
        body.put("anchor_date", snapshot.anchor().toString());
        body.put("target_start", target.toString());
        body.put("feature_as_of", format(target.atStartOfDay().minusSeconds(1)));
        body.put("occupancy_model_version", model.modelVersion());
        body.put("find_seat_model_version", model.modelVersion());
        body.put("model_version", model.modelVersion());
        body.put("series", series);
        body.put("data_notes", List.of(
                "小时占用由历史在座区间计算，暂离时间不计入在座时长。",
                contract.usesHistory()
                        ? "七天占用模型使用过去 28 天的逐小时记录，找座概率沿用历史统计与校准模型。"
                        : "七天专用模型按历史小时、同星期小时和近期水平特征预测占用与找座概率。"));
        return body;
    }

    private Map<String, Object> envelope(String zoneId, String zoneName, LocalDate from, int days) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("zone", Map.of("id", zoneId, "name", zoneName));
        body.put("available", false);
        body.put("horizon_days", days);
        body.put("granularity", "hour");
        body.put("proxy_metric", true);
        body.put("baseline_source", "BOOKING_EVENTS");
        body.put("method", "direct_hourly_7d");
        if (from != null) {
            body.put("requested_from", from.toString());
        }
        return body;
    }

    private Map<String, Object> unavailable(Map<String, Object> body, String reason) {
        body.put("available", false);
        body.put("insufficient_reason", reason);
        body.put("series", List.of());
        return body;
    }

    private ModelContract modelContract(ModelRepository.Row model) {
        try {
            var metrics = mapper.readTree(model.metrics());
            String version = metrics.path("feature_contract").asString();
            if ((!version.equals("hourly_7d_v1") && !version.equals("hourly_7d_v2"))
                    || !metrics.path("zones").isArray()) {
                return null;
            }
            List<String> zones = new ArrayList<>();
            metrics.path("zones").forEach(node -> zones.add(node.asString()));
            if (zones.isEmpty() || zones.stream().anyMatch(String::isBlank)
                    || zones.stream().distinct().count() != zones.size()) {
                return null;
            }
            return new ModelContract(List.copyOf(zones), version.equals("hourly_7d_v2"));
        } catch (RuntimeException exception) {
            return null;
        }
    }

    private String zoneName(String zoneId) {
        List<String> names = jdbc.query("SELECT name FROM zone WHERE id = ?",
                (rs, rowNumber) -> rs.getString(1), zoneId);
        if (names.isEmpty()) {
            throw new ProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND", "区域不存在：" + zoneId);
        }
        return names.get(0);
    }

    private static boolean ratio(double value) {
        return Double.isFinite(value) && value >= 0 && value <= 1;
    }

    private static double round(double value) {
        return Math.round(value * 1_000_000.0) / 1_000_000.0;
    }

    private static String format(LocalDateTime local) {
        return local.atZone(PredictionScorer.shanghai()).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }
}

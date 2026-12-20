package com.seatwise.prediction;

import com.seatwise.common.ProblemException;
import com.seatwise.insight.ForecastHistoryService;
import com.seatwise.ops.FeatureFlagService;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/** B3-7D demand ratios applied to the same historical window's hourly presence baseline. */
@Service
public class LongHorizonForecastService {

    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_OFFSET_DATE_TIME;
    private static final double MIN_COVERAGE = 0.90;
    private static final int DEMAND_DAYS = 28;
    private static final int HOURS = 24;

    private record DemandRatio(LocalDate targetDate, double p50Ratio, double p90Ratio) {
    }

    private record Baseline(double mean, double p90, double capacity) {
    }

    private final JdbcTemplate jdbc;
    private final ForecastHistoryService history;
    private final PredictionScorer scorer;
    private final ModelRepository models;
    private final ModelGatePolicy gatePolicy;
    private final PredictionProperties properties;
    private final FeatureFlagService featureFlags;
    private final PredictionFeatures features;
    private final ObjectMapper mapper;

    public LongHorizonForecastService(
            JdbcTemplate jdbc,
            ForecastHistoryService history,
            PredictionScorer scorer,
            PredictionCalendar calendar,
            ModelRepository models,
            ModelGatePolicy gatePolicy,
            PredictionProperties properties,
            FeatureFlagService featureFlags,
            ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.history = history;
        this.scorer = scorer;
        this.models = models;
        this.gatePolicy = gatePolicy;
        this.properties = properties;
        this.featureFlags = featureFlags;
        this.features = new PredictionFeatures(calendar, scorer.zoneCategories());
        this.mapper = mapper;
    }

    public Map<String, Object> forecast(String zoneId, LocalDate from, int days) {
        if (days < 1 || days > 7) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "days 必须在 1 到 7 之间");
        }
        String zoneName = zoneName(zoneId);
        Map<String, Object> body = envelope(zoneId, zoneName, from, days);
        if (!properties.isEnabled() || !featureFlags.enabled("prediction")) {
            return unavailable(body, "PREDICTION_DISABLED");
        }
        ModelRepository.Row b3 = models.active("DAILY_DEMAND_7D").orElse(null);
        ModelRepository.Row d2 = models.active("FIND_SEAT").orElse(null);
        if (b3 == null || d2 == null
                || !scorer.available(b3.artifactFile())
                || !scorer.available(d2.artifactFile())
                || !gatePolicy.publishable(b3)
                || !gatePolicy.publishable(d2)) {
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
        LocalDate anchor = snapshot.anchor();
        LocalDate targetStart = anchor.plusDays(1);
        List<Double> values = snapshot.demand();
        Map<Integer, Baseline> baselines = baselines(snapshot.hours());
        double coverage = snapshot.coverage();
        if (coverage < MIN_COVERAGE) {
            body.put("coverage", round(coverage));
            return unavailable(body, "COVERAGE_INSUFFICIENT");
        }
        double anchorMean = mean(values, 0, DEMAND_DAYS);
        if (!(anchorMean > 0.0)) {
            return unavailable(body, "NOT_READY");
        }
        var metadata = mapper.readTree(b3.metrics());
        double reference = metadata.path("input_reference_demand").asDouble(Double.NaN);
        if (!"mean_normalize".equals(metadata.path("input_transform").asString())
                || !Double.isFinite(reference) || reference <= 0.0) {
            return unavailable(body, "MODEL_UNAVAILABLE");
        }
        // The ratio model's absolute input scale is its training demand, not local attendance units.
        List<Double> scaled = values.stream().map(value -> value / anchorMean * reference).toList();
        Map<String, float[]> inputs;
        try {
            inputs = features.b3SevenDayInputs(scaled, anchor);
        } catch (IllegalStateException exception) {
            return unavailable(body, "NOT_READY");
        }
        List<DemandRatio> allRatios = new ArrayList<>();
        try {
            float[] quantiles = scorer.quantiles(b3.artifactFile(), inputs);
            if (quantiles.length != 7 * 2) {
                return unavailable(body, "MODEL_UNAVAILABLE");
            }
            for (int horizon = 0; horizon < 7; horizon++) {
                double p50 = quantiles[horizon * 2];
                double p90 = quantiles[horizon * 2 + 1];
                if (!Double.isFinite(p50) || !Double.isFinite(p90)) {
                    return unavailable(body, "NOT_READY");
                }
                p50 = Math.max(0.0, p50);
                p90 = Math.max(p50, p90);
                allRatios.add(new DemandRatio(anchor.plusDays(horizon + 1L), p50, p90));
            }
            List<DemandRatio> ratios = new ArrayList<>(allRatios.subList(0, days));
            List<Map<String, Object>> ratioRows = new ArrayList<>();
            for (DemandRatio ratio : ratios) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("target_date", ratio.targetDate().toString());
                row.put("p50_ratio", round(ratio.p50Ratio()));
                row.put("p90_ratio", round(ratio.p90Ratio()));
                ratioRows.add(row);
            }
            List<Map<String, Object>> series = series(zoneId, ratios, baselines, d2);
            body.put("demand_ratios", ratioRows);
            body.put("coverage", round(coverage));
            body.put("anchor_date", anchor.toString());
            body.put("target_start", targetStart.toString());
            body.put("anchor_mean_demand", round(anchorMean));
            body.put("feature_as_of", format(toUtc(anchor.plusDays(1).atStartOfDay()).minusSeconds(1)));
            body.put("available", true);
            body.put("demand_model_version", b3.modelVersion());
            body.put("find_seat_model_version", d2.modelVersion());
            body.put("model_version", b3.modelVersion());
            body.put("series", series);
            body.put("data_notes", List.of(
                    "日需求为每日首次签到的去重人数；比例分母为截至锚点的 28 天平均日需求。",
                    "输入按历史均值归一到模型参考尺度，输出需求比例乘回历史小时基线。",
                    "小时基线由同一历史窗口内的在座事件区间计算，暂离时间不计入在座时长。",
                    "占用 = 小时基线 × B3-7D 需求比例；找座概率由 D2 计算。"));
            return body;
        } catch (Exception exception) {
            return unavailable(body, "MODEL_UNAVAILABLE");
        }
    }

    private Map<String, Object> envelope(String zoneId, String zoneName, LocalDate from, int days) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("zone", Map.of("id", zoneId, "name", zoneName));
        body.put("available", false);
        body.put("horizon_days", days);
        body.put("granularity", "hour");
        body.put("proxy_metric", true);
        body.put("baseline_source", "BOOKING_EVENTS");
        body.put("method", "b3_ratio_transfer_presence_baseline");
        if (from != null) {
            body.put("requested_from", from.toString());
        }
        return body;
    }

    private Map<String, Object> unavailable(Map<String, Object> body, String reason) {
        body.put("available", false);
        body.put("insufficient_reason", reason);
        body.put("demand_ratios", List.of());
        body.put("series", List.of());
        body.remove("anchor_date");
        body.remove("anchor_mean_demand");
        body.remove("target_start");
        body.remove("feature_as_of");
        body.remove("demand_model_version");
        body.remove("find_seat_model_version");
        body.remove("model_version");
        body.remove("data_notes");
        return body;
    }

    private String zoneName(String zoneId) {
        List<String> names = jdbc.query(
                "SELECT name FROM zone WHERE id = ?",
                (rs, rowNumber) -> rs.getString(1), zoneId);
        if (names.isEmpty()) {
            throw new ProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND",
                    "区域不存在：" + zoneId);
        }
        return names.get(0);
    }

    private Map<Integer, Baseline> baselines(List<ForecastHistoryService.Hour> rows) {
        Map<Integer, Map<LocalDate, List<Double>>> byHour = new TreeMap<>();
        Map<Integer, DoubleList> capacities = new HashMap<>();
        for (ForecastHistoryService.Hour row : rows) {
            int hour = row.slotStart().getHour();
            double utilization = row.capacity() <= 0.0 ? 0.0
                    : clamp(row.occupied() / row.capacity());
            byHour.computeIfAbsent(hour, ignored -> new TreeMap<>())
                    .computeIfAbsent(row.slotStart().toLocalDate(), ignored -> new ArrayList<>())
                    .add(utilization);
            capacities.computeIfAbsent(hour, ignored -> new DoubleList()).add(row.capacity());
        }
        Map<Integer, Baseline> result = new TreeMap<>();
        for (int hour = 0; hour < HOURS; hour++) {
            Map<LocalDate, List<Double>> days = byHour.get(hour);
            if (days == null || days.isEmpty()) {
                continue;
            }
            List<Double> daily = new ArrayList<>();
            for (List<Double> values : days.values()) {
                daily.add(mean(values, 0, values.size()));
            }
            double capacity = capacities.containsKey(hour)
                    ? capacities.get(hour).mean() : 1.0;
            result.put(hour, new Baseline(mean(daily, 0, daily.size()),
                    percentile(daily, 0.90), capacity));
        }
        return result;
    }

    private List<Map<String, Object>> series(String zoneId, List<DemandRatio> ratios,
            Map<Integer, Baseline> baselines, ModelRepository.Row d2) throws Exception {
        List<Map<String, Object>> series = new ArrayList<>();
        for (DemandRatio ratio : ratios) {
            for (int localHour = 0; localHour < HOURS; localHour++) {
                Baseline baseline = baselines.get(localHour);
                if (baseline == null) {
                    continue;
                }
                double p50 = clamp(baseline.mean() * ratio.p50Ratio());
                double p90 = clamp(baseline.p90() * ratio.p90Ratio());
                if (p90 < p50) {
                    p90 = p50;
                }
                LocalDateTime localSlot = ratio.targetDate().atTime(localHour, 0);
                LocalDateTime slot = toUtc(localSlot);
                float[] d1Path = {
                    (float) p50, (float) p90, (float) p50, (float) p90,
                    (float) p50, (float) p90, (float) p50, (float) p90
                };
                Map<String, float[]> inputs = features.d2Inputs(
                        p50, p90, baseline.capacity(), slot, zoneId, d1Path);
                double probability = clamp(scorer.findSeatProbability(
                        d2.artifactFile(), inputs));
                Map<String, Object> point = new LinkedHashMap<>();
                point.put("slot_start", format(slot));
                point.put("hour", localHour);
                point.put("p50", round(p50));
                point.put("p90", round(p90));
                point.put("find_seat_probability", round(probability));
                point.put("band", band(probability));
                point.put("baseline_p50", round(baseline.mean()));
                point.put("baseline_p90", round(baseline.p90()));
                point.put("baseline_capacity", round(baseline.capacity()));
                series.add(point);
            }
        }
        return series;
    }

    private static double mean(List<Double> values, int from, int to) {
        double sum = 0.0;
        for (int index = from; index < to; index++) {
            sum += values.get(index);
        }
        return to == from ? 0.0 : sum / (to - from);
    }

    private static double percentile(List<Double> values, double quantile) {
        List<Double> sorted = new ArrayList<>(values);
        sorted.sort(Comparator.naturalOrder());
        int index = (int) Math.ceil(quantile * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, index)));
    }

    private static double clamp(double value) {
        return Math.max(0.0, Math.min(1.0, value));
    }

    private static double round(double value) {
        return Math.round(value * 1_000_000.0) / 1_000_000.0;
    }

    private static String band(double probability) {
        return probability < 0.4 ? "LOW" : probability < 0.7 ? "MEDIUM" : "HIGH";
    }

    private static String format(LocalDateTime utc) {
        return utc.atOffset(ZoneOffset.UTC)
                .atZoneSameInstant(PredictionScorer.shanghai()).format(ISO);
    }

    private static LocalDateTime toUtc(LocalDateTime shanghai) {
        return shanghai.atZone(ZoneId.of("Asia/Shanghai"))
                .withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }

    private static final class DoubleList {
        private final List<Double> values = new ArrayList<>();

        void add(double value) {
            values.add(value);
        }

        double mean() {
            return LongHorizonForecastService.mean(values, 0, values.size());
        }
    }
}

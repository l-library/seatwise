package com.seatwise.prediction;

import com.seatwise.common.ProblemException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Read side of D1/D2: only reads pre-computed rows and the model-family pointer. */
@Service
public class PredictionQueryService {

    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_OFFSET_DATE_TIME;
    private static final int SLOT_MINUTES = 30;

    private final JdbcTemplate jdbc;
    private final ModelRepository modelRepository;
    private final PredictionScorer scorer;
    private final PredictionCalendar calendar;
    private final PredictionProperties properties;

    public PredictionQueryService(JdbcTemplate jdbc, ModelRepository modelRepository,
            PredictionScorer scorer, PredictionCalendar calendar, PredictionProperties properties) {
        this.jdbc = jdbc;
        this.modelRepository = modelRepository;
        this.scorer = scorer;
        this.calendar = calendar;
        this.properties = properties;
    }

    public Map<String, Object> findSeat(String zoneId, String slotStart, int durationMinutes) {
        validateDuration(durationMinutes);
        String zoneName = zoneName(zoneId);
        LocalDateTime start = parseSlot(slotStart);
        if (!properties.isEnabled()) {
            return unavailable(zoneId, zoneName, start, durationMinutes, modelVersion("FIND_SEAT"),
                    "LOW", 0.0, now(), "PREDICTION_DISABLED");
        }
        ModelRepository.Row active = modelRepository.active("FIND_SEAT").orElse(null);
        if (active == null || !scorer.available(active.artifactFile())) {
            return unavailable(zoneId, zoneName, start, durationMinutes, modelVersion("FIND_SEAT"),
                    "LOW", 0.0, now(), "MODEL_UNAVAILABLE");
        }
        Map<String, Object> row = windowRow(zoneId, start, durationMinutes, active);
        if (row == null) {
            return unavailable(zoneId, zoneName, start, durationMinutes, active.modelVersion(),
                    "LOW", 0.0, now(), "NOT_READY");
        }
        double coverage = ((Number) row.get("coverage")).doubleValue();
        LocalDateTime featureAsOf = (LocalDateTime) row.get("feature_as_of");
        String band = (String) row.get("band");
        Double probability = row.get("probability") == null
                ? null : ((Number) row.get("probability")).doubleValue();
        if (!fresh(featureAsOf)) {
            return unavailable(zoneId, zoneName, start, durationMinutes, active.modelVersion(),
                    band, coverage, featureAsOf, "NOT_READY");
        }
        if (coverage < 0.90) {
            return unavailable(zoneId, zoneName, start, durationMinutes, active.modelVersion(),
                    band, coverage, featureAsOf, "COVERAGE_INSUFFICIENT");
        }
        Map<String, Object> body = base(zoneId, zoneName, start, durationMinutes,
                active.modelVersion(), band, coverage, featureAsOf, true, probability, null);
        return body;
    }

    public Map<String, Object> alternatives(String zoneId, String slotStart, int durationMinutes,
            int limit) {
        validateDuration(durationMinutes);
        String zoneName = zoneName(zoneId);
        LocalDateTime start = parseSlot(slotStart);
        int safeLimit = Math.max(1, Math.min(limit, 3));
        ModelRepository.Row active = modelRepository.active("FIND_SEAT").orElse(null);
        List<Map<String, Object>> items = new ArrayList<>();
        if (properties.isEnabled() && active != null && scorer.available(active.artifactFile())) {
            Map<String, Object> current = windowRow(zoneId, start, durationMinutes, active);
            List<String> candidates = jdbc.queryForList("""
                    SELECT DISTINCT zone_id FROM occupancy_prediction
                    WHERE slot_start = ? AND duration_minutes = 30 AND model_version = ?
                      AND zone_id <> ?
                    """, String.class, Timestamp.valueOf(start), active.modelVersion(), zoneId);
            for (String candidate : candidates) {
                Integer walking = properties.getWalkingMinutes().get(candidate);
                if (walking == null) {
                    continue;
                }
                String candidateName;
                try {
                    candidateName = zoneName(candidate);
                } catch (ProblemException exception) {
                    continue;
                }
                Map<String, Object> row = windowRow(candidate, start, durationMinutes, active);
                if (row == null || !fresh((LocalDateTime) row.get("feature_as_of"))
                        || ((Number) row.get("coverage")).doubleValue() < 0.90
                        || !betterThanCandidate(row, current)) {
                    continue;
                }
                Map<String, Object> item = base(candidate, candidateName, start, durationMinutes,
                        active.modelVersion(), (String) row.get("band"),
                        ((Number) row.get("coverage")).doubleValue(),
                        (LocalDateTime) row.get("feature_as_of"), true,
                        row.get("probability") == null
                                ? null : ((Number) row.get("probability")).doubleValue(),
                        null);
                item.put("walking_minutes", walking);
                item.put("reason", reason(row, current));
                items.add(item);
            }
        }
        items.sort(Comparator.comparingDouble(item -> -probability(item)));
        if (items.size() > safeLimit) {
            items = new ArrayList<>(items.subList(0, safeLimit));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        return body;
    }

    public Map<String, Object> timeline(String zoneId, String from, String to) {
        String zoneName = zoneName(zoneId);
        LocalDateTime start = parseSlot(from);
        LocalDateTime end = parseSlot(to);
        if (!start.isBefore(end)) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "from 必须早于 to");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("zone", zone(zoneId, zoneName));
        body.put("feature_as_of", format(now()));
        body.put("model_version", modelVersion("OCCUPANCY"));
        body.put("coverage", 0.0);
        body.put("available", false);
        body.put("series", List.of());
        body.put("proxy_metric", true);
        body.put("context", context());
        if (!properties.isEnabled()) {
            body.put("insufficient_reason", "PREDICTION_DISABLED");
            return body;
        }
        ModelRepository.Row active = modelRepository.active("OCCUPANCY").orElse(null);
        if (active == null || !scorer.available(active.artifactFile())) {
            body.put("insufficient_reason", "MODEL_UNAVAILABLE");
            return body;
        }
        body.put("model_version", active.modelVersion());
        List<Map<String, Object>> rows = timelineRows(zoneId, start, end, active);
        if (rows.isEmpty()) {
            body.put("insufficient_reason", "NOT_READY");
            return body;
        }
        double coverage = 1.0;
        LocalDateTime featureAsOf = null;
        List<Map<String, Object>> series = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            LocalDateTime slot = toLocal(row.get("slot_start"));
            LocalDateTime rowAsOf = toLocal(row.get("feature_as_of"));
            double rowCoverage = ((Number) row.get("coverage")).doubleValue();
            coverage = Math.min(coverage, rowCoverage);
            if (featureAsOf == null || rowAsOf.isAfter(featureAsOf)) {
                featureAsOf = rowAsOf;
            }
            Map<String, Object> point = new LinkedHashMap<>();
            point.put("slot_start", format(slot));
            point.put("band", row.get("band"));
            point.put("probability", row.get("probability") == null
                    ? null : ((Number) row.get("probability")).doubleValue());
            point.put("coverage", rowCoverage);
            series.add(point);
        }
        if (!fresh(featureAsOf)) {
            body.put("insufficient_reason", "NOT_READY");
            return body;
        }
        if (coverage < 0.90) {
            body.put("insufficient_reason", "COVERAGE_INSUFFICIENT");
            return body;
        }
        body.put("feature_as_of", format(featureAsOf));
        body.put("coverage", coverage);
        body.put("available", true);
        body.put("series", series);
        return body;
    }

    private Map<String, Object> windowRow(String zoneId, LocalDateTime start, int durationMinutes,
            ModelRepository.Row active) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT slot_start, probability, band, coverage, feature_as_of
                FROM occupancy_prediction
                WHERE zone_id = ? AND duration_minutes = ? AND model_version = ?
                  AND slot_start >= ? AND slot_start < ?
                ORDER BY slot_start
                """, zoneId, SLOT_MINUTES, active.modelVersion(), Timestamp.valueOf(start),
                Timestamp.valueOf(start.plusMinutes(durationMinutes)));
        int periods = durationMinutes / SLOT_MINUTES;
        if (rows.size() != periods) {
            return null;
        }
        double coverage = 1.0;
        double probability = 1.0;
        boolean probabilityAvailable = true;
        LocalDateTime featureAsOf = null;
        String fallbackBand = "HIGH";
        for (int index = 0; index < periods; index++) {
            Map<String, Object> row = rows.get(index);
            if (!toLocal(row.get("slot_start")).equals(start.plusMinutes((long) SLOT_MINUTES * index))) {
                return null;
            }
            coverage = Math.min(coverage, ((Number) row.get("coverage")).doubleValue());
            LocalDateTime rowAsOf = toLocal(row.get("feature_as_of"));
            if (featureAsOf == null || rowAsOf.isAfter(featureAsOf)) {
                featureAsOf = rowAsOf;
            }
            fallbackBand = lowerBand(fallbackBand, String.valueOf(row.get("band")));
            Object stored = row.get("probability");
            if (stored == null) {
                probabilityAvailable = false;
            } else {
                probability *= ((Number) stored).doubleValue();
            }
        }
        Double windowProbability = probabilityAvailable ? round(probability) : null;
        Map<String, Object> combined = new LinkedHashMap<>();
        combined.put("probability", windowProbability);
        combined.put("band", windowProbability == null ? fallbackBand : bandOf(windowProbability));
        combined.put("coverage", coverage);
        combined.put("feature_as_of", featureAsOf);
        return combined;
    }

    private List<Map<String, Object>> timelineRows(String zoneId, LocalDateTime start,
            LocalDateTime end, ModelRepository.Row active) {
        return jdbc.queryForList("""
                SELECT slot_start, probability, band, coverage, feature_as_of
                FROM occupancy_prediction
                WHERE zone_id = ? AND duration_minutes = ? AND model_version = ?
                  AND slot_start >= ? AND slot_start < ?
                ORDER BY slot_start
                """, zoneId, SLOT_MINUTES, active.modelVersion(), Timestamp.valueOf(start),
                Timestamp.valueOf(end));
    }

    private Map<String, Object> unavailable(String zoneId, String zoneName, LocalDateTime start,
            int durationMinutes, String modelVersion, String band, double coverage,
            LocalDateTime featureAsOf, String reason) {
        return base(zoneId, zoneName, start, durationMinutes, modelVersion, band, coverage,
                featureAsOf, false, null, reason);
    }

    private Map<String, Object> base(String zoneId, String zoneName, LocalDateTime start,
            int durationMinutes, String modelVersion, String band, double coverage,
            LocalDateTime featureAsOf, boolean available, Double probability, String reason) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("zone", zone(zoneId, zoneName));
        body.put("slot", Map.of("start", format(start),
                "end", format(start.plusMinutes(durationMinutes))));
        body.put("feature_as_of", format(featureAsOf));
        body.put("model_version", modelVersion);
        body.put("band", band);
        body.put("coverage", coverage);
        body.put("available", available);
        body.put("probability", probability);
        body.put("proxy_metric", true);
        body.put("context", context());
        if (reason != null) {
            body.put("insufficient_reason", reason);
        }
        return body;
    }

    private Map<String, Object> zone(String zoneId, String name) {
        return Map.of("id", zoneId, "name", name);
    }

    private String zoneName(String zoneId) {
        List<String> names = jdbc.queryForList(
                "SELECT name FROM zone WHERE id = ?", String.class, zoneId);
        if (names.isEmpty()) {
            throw new ProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND", "区域不存在");
        }
        return names.get(0);
    }

    private String modelVersion(String family) {
        return modelRepository.active(family).map(ModelRepository.Row::modelVersion)
                .orElse("unavailable");
    }

    private boolean fresh(LocalDateTime featureAsOf) {
        return featureAsOf != null
                && !featureAsOf.isBefore(now().minusMinutes(properties.getMaxAgeMinutes()));
    }

    private Map<String, Object> context() {
        List<String> sources = List.of(
                "campus booking aggregates through read-only views (proxy; groups of at least 5)",
                "KTH library occupancy model trained on 2024-2025 data (course validation)",
                "approximate KTH term calendar (2024-2027, labelled approximate)",
                "B1/B2 assumption ranges (no real check-in or no-show labels)");
        List<String> missing = calendar.missing();
        String assumptions = "Model transfer from KTH is a course-level proxy; campus zones use "
                + "a zero zone prior because the training zone categories are KTH areas; "
                + "30-minute probabilities come from the active test model and longer windows "
                + "multiply the half-hour probabilities (an intentionally uncalibrated test-only "
                + "window estimate; future tuned ONNX can replace the model without changing the "
                + "API); walking minutes come from configured approximations; B1/B2 are "
                + "assumptions, not measured labels"
                + (missing.isEmpty() ? "." : "; missing external sources: "
                + String.join(", ", missing) + ".");
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("data_sources", sources);
        context.put("assumptions", assumptions);
        return context;
    }

    private static double probability(Map<String, Object> item) {
        Object value = item.get("probability");
        return value instanceof Number number ? number.doubleValue() : -1.0;
    }

    private static boolean betterThanCandidate(Map<String, Object> candidate,
            Map<String, Object> current) {
        if (current == null) {
            return true;
        }
        if (candidate.get("probability") instanceof Number candidateProbability
                && current.get("probability") instanceof Number currentProbability) {
            return candidateProbability.doubleValue() > currentProbability.doubleValue();
        }
        return bandRank(String.valueOf(candidate.get("band")))
                >= bandRank(String.valueOf(current.get("band")));
    }

    private static String reason(Map<String, Object> candidate, Map<String, Object> current) {
        if (candidate.get("probability") instanceof Number candidateProbability
                && current != null && current.get("probability") instanceof Number currentProbability) {
            return "同模型同时段预测概率 " + Math.round(candidateProbability.doubleValue() * 100)
                    + "% 高于当前区域的 " + Math.round(currentProbability.doubleValue() * 100) + "%";
        }
        if (current != null) {
            return "同模型同时段分档 " + candidate.get("band") + "（当前区域 "
                    + current.get("band") + "）";
        }
        return "同模型同时段预测可用性排名靠前";
    }

    private static String bandOf(double probability) {
        if (probability < 0.4) {
            return "LOW";
        }
        return probability < 0.7 ? "MEDIUM" : "HIGH";
    }

    private static double round(double value) {
        return Math.round(value * 10_000.0) / 10_000.0;
    }

    private static String lowerBand(String left, String right) {
        return bandRank(left) <= bandRank(right) ? left : right;
    }

    private static int bandRank(String band) {
        return switch (band) {
            case "LOW" -> 0;
            case "MEDIUM" -> 1;
            default -> 2;
        };
    }

    private static void validateDuration(int durationMinutes) {
        if (durationMinutes <= 0 || durationMinutes % SLOT_MINUTES != 0) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "duration_minutes 必须是 30 的正整数倍",
                    Map.of("errors", List.of(Map.of("field", "duration_minutes",
                            "message", "必须是 30 的整数倍"))));
        }
    }

    private static LocalDateTime parseSlot(String value) {
        try {
            OffsetDateTime parsed = OffsetDateTime.parse(value);
            LocalDateTime utc = parsed.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
            if (utc.getSecond() != 0 || utc.getNano() != 0 || utc.getMinute() % SLOT_MINUTES != 0) {
                throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                        "时间必须对齐 30 分钟",
                        Map.of("errors", List.of(Map.of("field", "slot_start",
                                "message", "必须对齐 30 分钟"))));
            }
            return utc;
        } catch (DateTimeParseException exception) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "时间必须是带时区的 ISO-8601，例如 2026-11-23T10:00:00+08:00");
        }
    }

    private static String format(LocalDateTime utc) {
        return utc.atOffset(ZoneOffset.UTC).atZoneSameInstant(PredictionScorer.shanghai())
                .format(ISO);
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC).withNano(0);
    }

    private static LocalDateTime toLocal(Object value) {
        if (value instanceof LocalDateTime local) {
            return local;
        }
        if (value instanceof Timestamp timestamp) {
            return timestamp.toLocalDateTime();
        }
        throw new IllegalArgumentException("unsupported datetime value: " + value);
    }
}

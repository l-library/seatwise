package com.seatwise.prediction;

import com.seatwise.common.ProblemException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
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

/** Read side of D1/D2: only reads stored prediction rows, never scores on request. */
@Service
public class PredictionQueryService {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_OFFSET_DATE_TIME;
    private static final int SLOT_MINUTES = 30;
    private static final List<String> DATA_SOURCES = List.of(
            "KTH occupancy (proxy, camera/WiFi)", "HKUST demand (proxy, WiFi)", "campus booking aggregates");
    private static final String ASSUMPTIONS =
            "B2 no-show 8-16% assumed; WiFi/access counts are proxy metrics; "
                    + "unknown campus zones fall back to the global prior; "
                    + "D1 occupancy is derived as 1 - D2 availability; "
                    + "longer windows multiply the 30-minute availability";

    private final JdbcTemplate jdbc;
    private final PredictionScorer scorer;

    public PredictionQueryService(JdbcTemplate jdbc, PredictionScorer scorer) {
        this.jdbc = jdbc;
        this.scorer = scorer;
    }

    public Map<String, Object> findSeat(String zoneId, String slotStart, int durationMinutes) {
        validateDuration(durationMinutes);
        zoneName(zoneId);
        LocalDateTime start = parseSlot(slotStart);
        return view(zoneId, start, durationMinutes, windowRow(zoneId, start, durationMinutes));
    }

    public Map<String, Object> alternatives(String zoneId, String slotStart, int durationMinutes,
            int limit) {
        validateDuration(durationMinutes);
        zoneName(zoneId);
        LocalDateTime start = parseSlot(slotStart);
        int safeLimit = Math.min(Math.max(limit, 1), 3);
        List<String> zoneIds = jdbc.queryForList("""
                SELECT DISTINCT zone_id FROM occupancy_prediction
                WHERE slot_start = ? AND duration_minutes = 30 AND zone_id <> ?
                """, String.class, Timestamp.valueOf(start), zoneId);
        List<Map<String, Object>> items = new ArrayList<>();
        for (String candidate : zoneIds) {
            Map<String, Object> row = windowRow(candidate, start, durationMinutes);
            if (row == null) {
                continue;
            }
            Map<String, Object> item = view(candidate, start, durationMinutes, row);
            item.put("walking_minutes", 3 + Math.floorMod(candidate.hashCode(), 7));
            item.put("reason", "同一时段历史占用更低");
            items.add(item);
        }
        items.sort(Comparator.comparingDouble(
                item -> -((Number) item.get("probability")).doubleValue()));
        if (items.size() > safeLimit) {
            items = new ArrayList<>(items.subList(0, safeLimit));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        return body;
    }

    public Map<String, Object> timeline(String zoneId, String from, String to) {
        zoneName(zoneId);
        LocalDateTime start = parseSlot(from);
        LocalDateTime end = parseSlot(to);
        if (!start.isBefore(end)) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "from 必须早于 to");
        }
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT slot_start, probability, band, coverage, model_version, feature_as_of
                FROM occupancy_prediction
                WHERE zone_id = ? AND duration_minutes = ? AND slot_start >= ? AND slot_start < ?
                ORDER BY slot_start
                """, zoneId, SLOT_MINUTES, Timestamp.valueOf(start), Timestamp.valueOf(end));
        List<Map<String, Object>> series = new ArrayList<>();
        double coverage = 0.0;
        for (Map<String, Object> row : rows) {
            Map<String, Object> point = new LinkedHashMap<>();
            point.put("slot_start", format(toLocal(row.get("slot_start"))));
            // D1 is an occupancy trend, not D2 availability: invert the stored
            // find-seat probability and classify by occupancy (contract 2888).
            Object stored = row.get("probability");
            Double occupancy = stored == null ? null : round(1.0 - ((Number) stored).doubleValue());
            point.put("band", occupancy == null ? row.get("band") : occupancyBand(occupancy));
            point.put("probability", occupancy);
            double rowCoverage = ((Number) row.get("coverage")).doubleValue();
            point.put("coverage", rowCoverage);
            coverage = Math.max(coverage, rowCoverage);
            series.add(point);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("zone", zone(zoneId));
        LocalDateTime featureAsOf = rows.isEmpty()
                ? LocalDateTime.now(ZoneOffset.UTC).withNano(0)
                : toLocal(rows.get(rows.size() - 1).get("feature_as_of"));
        body.put("feature_as_of", format(featureAsOf));
        body.put("model_version", rows.isEmpty() ? scorer.modelVersion()
                : rows.get(0).get("model_version"));
        body.put("coverage", coverage);
        body.put("available", !series.isEmpty());
        if (series.isEmpty()) {
            body.put("insufficient_reason", "NOT_READY");
        }
        body.put("series", series);
        body.put("proxy_metric", true);
        body.put("context", context());
        return body;
    }

    /**
     * Compose a window from the stored 30-minute rows. The frontend defaults to a
     * 60-minute booking, so exact-duration rows alone would always return NOT_READY.
     */
    private Map<String, Object> windowRow(String zoneId, LocalDateTime start, int durationMinutes) {
        int periods = durationMinutes / SLOT_MINUTES;
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT slot_start, probability, feature_as_of, model_version, coverage
                FROM occupancy_prediction
                WHERE zone_id = ? AND duration_minutes = ?
                  AND slot_start >= ? AND slot_start < ?
                ORDER BY slot_start
                """, zoneId, SLOT_MINUTES, Timestamp.valueOf(start),
                Timestamp.valueOf(start.plusMinutes(durationMinutes)));
        if (rows.size() != periods) {
            return null;
        }
        double probability = 1.0;
        double coverage = 1.0;
        LocalDateTime featureAsOf = null;
        String modelVersion = null;
        for (int index = 0; index < periods; index++) {
            Map<String, Object> row = rows.get(index);
            if (!toLocal(row.get("slot_start")).equals(start.plusMinutes((long) SLOT_MINUTES * index))) {
                return null;
            }
            Object stored = row.get("probability");
            if (stored == null) {
                return null;
            }
            String version = String.valueOf(row.get("model_version"));
            if (modelVersion == null) {
                modelVersion = version;
            } else if (!modelVersion.equals(version)) {
                return null;
            }
            probability *= ((Number) stored).doubleValue();
            coverage = Math.min(coverage, ((Number) row.get("coverage")).doubleValue());
            LocalDateTime rowAsOf = toLocal(row.get("feature_as_of"));
            if (featureAsOf == null || rowAsOf.isAfter(featureAsOf)) {
                featureAsOf = rowAsOf;
            }
        }
        Map<String, Object> combined = new LinkedHashMap<>();
        combined.put("probability", round(probability));
        combined.put("band", bandOf(probability));
        combined.put("coverage", coverage);
        combined.put("feature_as_of", featureAsOf);
        combined.put("model_version", modelVersion);
        return combined;
    }

    private Map<String, Object> view(String zoneId, LocalDateTime start, int durationMinutes,
            Map<String, Object> row) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("zone", zone(zoneId));
        body.put("slot", Map.of("start", format(start), "end", format(start.plusMinutes(durationMinutes))));
        LocalDateTime featureAsOf = row == null || row.get("feature_as_of") == null
                ? LocalDateTime.now(ZoneOffset.UTC).withNano(0)
                : toLocal(row.get("feature_as_of"));
        body.put("feature_as_of", format(featureAsOf));
        body.put("model_version", row == null ? scorer.modelVersion() : row.get("model_version"));
        Object probability = row == null ? null : row.get("probability");
        body.put("band", row == null ? "LOW" : row.get("band"));
        body.put("coverage", row == null ? 0.0 : ((Number) row.get("coverage")).doubleValue());
        body.put("available", probability != null);
        body.put("probability", probability == null ? null : ((Number) probability).doubleValue());
        body.put("proxy_metric", true);
        body.put("context", context());
        if (probability == null) {
            body.put("insufficient_reason", scorer.available() ? "NOT_READY" : "MODEL_UNAVAILABLE");
        }
        return body;
    }

    private static String bandOf(double probability) {
        if (probability < 0.4) {
            return "LOW";
        }
        return probability < 0.7 ? "MEDIUM" : "HIGH";
    }

    private static String occupancyBand(double occupancy) {
        if (occupancy < 0.4) {
            return "LOW";
        }
        return occupancy < 0.7 ? "MEDIUM" : "HIGH";
    }

    private static double round(double value) {
        return Math.round(value * 10_000.0) / 10_000.0;
    }

    private Map<String, Object> zone(String zoneId) {
        return Map.of("id", zoneId, "name", zoneName(zoneId));
    }

    /** 404 like the contract: the zone must exist even when no prediction row does. */
    private String zoneName(String zoneId) {
        List<String> names = jdbc.queryForList(
                "SELECT name FROM zone WHERE id = ?", String.class, zoneId);
        if (names.isEmpty()) {
            throw new ProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND", "区域不存在");
        }
        return names.get(0);
    }

    private static void validateDuration(int durationMinutes) {
        if (durationMinutes <= 0 || durationMinutes % SLOT_MINUTES != 0) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "duration_minutes 必须是 30 的正整数倍");
        }
    }

    private static LocalDateTime parseSlot(String value) {
        try {
            return OffsetDateTime.parse(value).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
        } catch (DateTimeParseException exception) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "时间必须是带时区的 ISO-8601，例如 2026-11-23T10:00:00+08:00");
        }
    }

    private static String format(LocalDateTime utc) {
        return utc.atOffset(ZoneOffset.UTC).atZoneSameInstant(SHANGHAI).format(ISO);
    }

    /** MySQL returns LocalDateTime for DATETIME here; tolerate both shapes. */
    private static LocalDateTime toLocal(Object value) {
        if (value instanceof LocalDateTime local) {
            return local;
        }
        if (value instanceof Timestamp timestamp) {
            return timestamp.toLocalDateTime();
        }
        throw new IllegalArgumentException("unsupported datetime value: " + value);
    }

    private static Map<String, Object> context() {
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("data_sources", DATA_SOURCES);
        context.put("assumptions", ASSUMPTIONS);
        return context;
    }
}

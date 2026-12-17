package com.seatwise.prediction;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Service;

/** On-demand drift checks for SRS 7.3.6; reads business aggregates read-only. */
@Service
public class DriftService {

    public static final String TRIGGER_MAE = "ROLLING_MAE_EXCEEDED";
    public static final String TRIGGER_SHARE = "SHARE_SHIFT_EXCEEDED";
    public static final String TRIGGER_PORT = "CALENDAR_PORT_UNAVAILABLE";

    private static final Logger log = LoggerFactory.getLogger(DriftService.class);
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private static final int MAE_WINDOW_DAYS = 5;
    private static final int SHARE_WINDOW_DAYS = 7;
    private static final int MIN_SHARE_OBSERVED_DAYS = 5;
    private static final double MIN_COVERAGE = 0.90;

    private final PredictionCalendar calendar;
    private final ModelRepository models;
    private final ModelGatePolicy gatePolicy;
    private final PredictionProperties properties;
    private final JdbcTemplate readOnly;

    public DriftService(PredictionCalendar calendar, ModelRepository models,
            ModelGatePolicy gatePolicy, PredictionProperties properties) {
        this.calendar = calendar;
        this.models = models;
        this.gatePolicy = gatePolicy;
        this.properties = properties;
        if (properties.getReadonlyPassword().isBlank()) {
            readOnly = null;
        } else {
            DriverManagerDataSource source = new DriverManagerDataSource();
            source.setUrl(properties.getReadonlyUrl());
            source.setUsername(properties.getReadonlyUsername());
            source.setPassword(properties.getReadonlyPassword());
            readOnly = new JdbcTemplate(source);
        }
    }

    public Map<String, Object> report() {
        return report(LocalDate.now(BUSINESS_ZONE));
    }

    Map<String, Object> report(LocalDate today) {
        Map<String, Object> rolling = rollingMae(today);
        Map<String, Object> share = shareShift(today);
        Map<String, Object> port = portHealth(today);
        List<String> triggered = new ArrayList<>();
        if ("TRIGGERED".equals(rolling.get("status"))) {
            triggered.add(TRIGGER_MAE);
        }
        if ("TRIGGERED".equals(share.get("status"))) {
            triggered.add(TRIGGER_SHARE);
        }
        if (Boolean.TRUE.equals(port.get("exceeded"))) {
            triggered.add(TRIGGER_PORT);
        }
        if (!triggered.isEmpty()) {
            log.warn("drift checks triggered: {}", triggered);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("generated_at", Instant.now().toString());
        body.put("rolling_mae", List.of(rolling));
        body.put("share_shift", List.of(share));
        body.put("port_health", List.of(port));
        body.put("triggered", triggered);
        return body;
    }

    private Map<String, Object> rollingMae(LocalDate today) {
        LocalDate start = today.minusDays(MAE_WINDOW_DAYS);
        double threshold = properties.getDriftMaeThreshold();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("model_version", null);
        result.put("family", "OCCUPANCY");
        result.put("status", "INSUFFICIENT_DATA");
        result.put("assumption_only", false);
        result.put("proxy_metric", true);
        result.put("threshold", threshold);
        result.put("mae", null);
        result.put("days_observed", 0);
        result.put("consecutive_exceeded_days", 0);
        result.put("reason", null);
        List<Map<String, Object>> days = new ArrayList<>();
        double[] dailyMae = new double[MAE_WINDOW_DAYS];
        int[] dailyCount = new int[MAE_WINDOW_DAYS];
        for (int index = 0; index < MAE_WINDOW_DAYS; index++) {
            days.add(day(start.plusDays(index), 0, null, false));
        }
        result.put("days", days);

        ModelRepository.Row model;
        try {
            model = models.active("OCCUPANCY").orElse(null);
        } catch (RuntimeException exception) {
            markUnavailable(result, "MODEL_SOURCE_UNAVAILABLE");
            return result;
        }
        if (model == null) {
            result.put("status", "MODEL_UNAVAILABLE");
            result.put("reason", "NO_ACTIVE_OCCUPANCY_MODEL");
            return result;
        }
        result.put("model_version", model.modelVersion());
        boolean assumptionOnly;
        boolean publishable;
        try {
            assumptionOnly = gatePolicy.assumptionOnly(model);
            publishable = gatePolicy.publishable(model);
        } catch (RuntimeException exception) {
            result.put("status", "MODEL_UNAVAILABLE");
            result.put("reason", "MODEL_GATE_INVALID");
            return result;
        }
        result.put("assumption_only", assumptionOnly);
        if (!publishable) {
            result.put("status", "MODEL_UNAVAILABLE");
            result.put("reason", "ACTIVE_MODEL_NOT_PUBLISHABLE");
            return result;
        }
        if (readOnly == null) {
            result.put("status", "SOURCE_UNAVAILABLE");
            result.put("reason", "READ_ONLY_DATABASE_UNAVAILABLE");
            return result;
        }
        List<Map<String, Object>> rows;
        try {
            rows = readOnly.queryForList("""
                    SELECT p.slot_start, p.p50, a.booking_count, a.cancelled_count,
                           a.no_show_count, c.active_seat_count
                    FROM occupancy_prediction p
                    JOIN v_prediction_zone_capacity c ON c.zone_id = p.zone_id
                    JOIN v_prediction_booking_activity a
                      ON a.zone_id = p.zone_id AND a.slot_start = p.slot_start
                    WHERE p.model_version = ? AND p.duration_minutes = 30
                      AND p.slot_start >= ? AND p.slot_start < ?
                      AND p.p50 IS NOT NULL AND p.coverage >= ?
                    """, model.modelVersion(), Timestamp.valueOf(start.atStartOfDay()),
                    Timestamp.valueOf(today.atStartOfDay()), MIN_COVERAGE);
        } catch (RuntimeException exception) {
            log.warn("drift rolling MAE source unavailable: {}", exception.getMessage());
            result.put("status", "SOURCE_UNAVAILABLE");
            result.put("reason", "READ_ONLY_QUERY_FAILED");
            return result;
        }
        for (Map<String, Object> row : rows) {
            LocalDateTime slot = toLocal(row.get("slot_start"));
            LocalDate date = slot.toLocalDate();
            int index = (int) ChronoUnit.DAYS.between(start, date);
            if (index < 0 || index >= MAE_WINDOW_DAYS) {
                continue;
            }
            double capacity = number(row.get("active_seat_count"), 0.0);
            if (capacity <= 0.0) {
                continue;
            }
            double net = number(row.get("booking_count"), 0.0)
                    - number(row.get("cancelled_count"), 0.0)
                    - number(row.get("no_show_count"), 0.0);
            double actual = clamp(Math.max(0.0, net) / capacity);
            double predicted = clamp(number(row.get("p50"), actual));
            dailyMae[index] += Math.abs(actual - predicted);
            dailyCount[index]++;
        }

        int observed = 0;
        int consecutive = 0;
        double total = 0.0;
        List<Map<String, Object>> builtDays = new ArrayList<>();
        for (int index = 0; index < MAE_WINDOW_DAYS; index++) {
            boolean present = dailyCount[index] > 0;
            Double mae = present ? dailyMae[index] / dailyCount[index] : null;
            boolean exceeded = present && mae > threshold;
            if (present) {
                observed++;
                total += mae;
            }
            builtDays.add(day(start.plusDays(index), dailyCount[index],
                    mae == null ? null : round(mae), exceeded));
        }
        for (int index = MAE_WINDOW_DAYS - 1; index >= 0; index--) {
            if (dailyCount[index] > 0
                    && dailyMae[index] / dailyCount[index] > threshold) {
                consecutive++;
            } else {
                break;
            }
        }
        result.put("days", builtDays);
        result.put("days_observed", observed);
        result.put("consecutive_exceeded_days", consecutive);
        result.put("mae", observed == MAE_WINDOW_DAYS ? round(total / MAE_WINDOW_DAYS) : null);
        if (consecutive >= MAE_WINDOW_DAYS) {
            result.put("status", "TRIGGERED");
        } else if (observed == MAE_WINDOW_DAYS) {
            result.put("status", "OK");
        } else {
            result.put("reason", "INCOMPLETE_DAILY_OBSERVATIONS");
        }
        return result;
    }

    private Map<String, Object> shareShift(LocalDate today) {
        LocalDate recentFrom = today.minusDays(SHARE_WINDOW_DAYS);
        LocalDate baselineFrom = today.minusDays(SHARE_WINDOW_DAYS * 2L);
        double thresholdPp = properties.getDriftShareShiftPp();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("group_type", "zone");
        result.put("status", "INSUFFICIENT_DATA");
        result.put("proxy_metric", true);
        result.put("window_from", recentFrom.toString());
        result.put("window_to", today.toString());
        result.put("baseline_from", baselineFrom.toString());
        result.put("baseline_to", recentFrom.toString());
        result.put("threshold_pp", thresholdPp);
        result.put("max_shift_pp", null);
        result.put("items", List.of());
        result.put("reason", null);
        if (readOnly == null) {
            result.put("status", "SOURCE_UNAVAILABLE");
            result.put("reason", "READ_ONLY_DATABASE_UNAVAILABLE");
            return result;
        }
        List<Map<String, Object>> rows;
        try {
            rows = readOnly.queryForList("""
                    SELECT zone_id, slot_start, booking_count
                    FROM v_prediction_booking_activity
                    WHERE slot_start >= ? AND slot_start < ?
                    """, Timestamp.valueOf(baselineFrom.atStartOfDay()),
                    Timestamp.valueOf(today.atStartOfDay()));
        } catch (RuntimeException exception) {
            log.warn("drift share-shift source unavailable: {}", exception.getMessage());
            result.put("status", "SOURCE_UNAVAILABLE");
            result.put("reason", "READ_ONLY_QUERY_FAILED");
            return result;
        }
        Map<String, Double> recent = new HashMap<>();
        Map<String, Double> baseline = new HashMap<>();
        Set<LocalDate> recentDays = new HashSet<>();
        Set<LocalDate> baselineDays = new HashSet<>();
        double recentTotal = 0.0;
        double baselineTotal = 0.0;
        for (Map<String, Object> row : rows) {
            LocalDate date = toLocal(row.get("slot_start")).toLocalDate();
            String zoneId = String.valueOf(row.get("zone_id"));
            double bookings = number(row.get("booking_count"), 0.0);
            if (bookings <= 0.0) {
                continue;
            }
            if (!date.isBefore(recentFrom)) {
                recentDays.add(date);
                recent.merge(zoneId, bookings, Double::sum);
                recentTotal += bookings;
            } else if (!date.isBefore(baselineFrom)) {
                baselineDays.add(date);
                baseline.merge(zoneId, bookings, Double::sum);
                baselineTotal += bookings;
            }
        }
        if (recentDays.size() < MIN_SHARE_OBSERVED_DAYS
                || baselineDays.size() < MIN_SHARE_OBSERVED_DAYS
                || recentTotal <= 0.0 || baselineTotal <= 0.0) {
            result.put("reason", "INCOMPLETE_WEEKLY_OBSERVATIONS");
            return result;
        }
        Set<String> zones = new HashSet<>(recent.keySet());
        zones.addAll(baseline.keySet());
        List<String> sortedZones = new ArrayList<>(zones);
        sortedZones.sort(String::compareTo);
        List<Map<String, Object>> items = new ArrayList<>();
        double maxShift = 0.0;
        boolean anyExceeded = false;
        for (String zoneId : sortedZones) {
            double recentShare = recent.getOrDefault(zoneId, 0.0) / recentTotal;
            double baselineShare = baseline.getOrDefault(zoneId, 0.0) / baselineTotal;
            double shiftPp = Math.abs(recentShare - baselineShare) * 100.0;
            boolean exceeded = shiftPp > thresholdPp;
            maxShift = Math.max(maxShift, shiftPp);
            anyExceeded |= exceeded;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("zone_id", zoneId);
            item.put("recent_share", round(recentShare));
            item.put("baseline_share", round(baselineShare));
            item.put("shift_pp", round(shiftPp));
            item.put("exceeded", exceeded);
            items.add(item);
        }
        result.put("items", items);
        result.put("max_shift_pp", round(maxShift));
        result.put("status", anyExceeded ? "TRIGGERED" : "OK");
        return result;
    }

    private Map<String, Object> portHealth(LocalDate today) {
        int thresholdDays = Math.max(1, properties.getDriftPortStaleDays());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("port", "kth_term_calendar");
        result.put("status", "UNAVAILABLE");
        result.put("available", false);
        result.put("as_of", null);
        result.put("valid_until", null);
        result.put("age_days", null);
        result.put("threshold_days", thresholdDays);
        result.put("exceeded", false);
        result.put("reason", "CALENDAR_MANIFEST_UNAVAILABLE");
        LocalDate asOf = calendar.asOf();
        LocalDate validUntil = calendar.validUntil();
        if (!calendar.loaded() || asOf == null || validUntil == null) {
            return result;
        }
        result.put("as_of", asOf.toString());
        result.put("valid_until", validUntil.toString());
        long ageDays = ChronoUnit.DAYS.between(asOf, today);
        if (ageDays < 0) {
            result.put("reason", "CALENDAR_AS_OF_IN_FUTURE");
            return result;
        }
        boolean available = !today.isBefore(asOf) && !today.isAfter(validUntil);
        boolean exceeded = ageDays >= thresholdDays;
        result.put("available", available);
        result.put("age_days", ageDays);
        result.put("exceeded", exceeded);
        if (exceeded) {
            result.put("status", "TRIGGERED");
            result.put("reason", available ? "CALENDAR_REFRESH_OVERDUE" : "CALENDAR_EXPIRED");
        } else if (available) {
            result.put("status", "OK");
            result.put("reason", null);
        } else {
            result.put("status", "UNAVAILABLE");
            result.put("reason", "CALENDAR_EXPIRED");
        }
        return result;
    }

    private static Map<String, Object> day(LocalDate date, int observations, Double mae,
            boolean exceeded) {
        Map<String, Object> day = new LinkedHashMap<>();
        day.put("date", date.toString());
        day.put("status", observations > 0 ? "OBSERVED" : "MISSING");
        day.put("observations", observations);
        day.put("mae", mae);
        day.put("exceeded", exceeded);
        return day;
    }

    private static void markUnavailable(Map<String, Object> result, String reason) {
        result.put("status", "SOURCE_UNAVAILABLE");
        result.put("reason", reason);
    }

    private static LocalDateTime toLocal(Object value) {
        if (value instanceof Timestamp timestamp) {
            return timestamp.toLocalDateTime();
        }
        if (value instanceof LocalDateTime local) {
            return local;
        }
        return LocalDateTime.parse(String.valueOf(value).replace(' ', 'T'));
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

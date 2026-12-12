package com.seatwise.prediction;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Batch pre-computation every 15 minutes (PLAN week 3): reads business aggregates
 * through the read-only views, writes only occupancy_prediction with the read-only
 * account. A batch with no zone rows is a no-op.
 */
@Component
public class PredictionBatchService {

    private static final Logger log = LoggerFactory.getLogger(PredictionBatchService.class);
    private static final int SLOT_MINUTES = 30;
    private static final int SLOT_COUNT = 48;
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final PredictionScorer scorer;
    private final JdbcTemplate readOnly;
    private final boolean enabled;

    public PredictionBatchService(PredictionScorer scorer,
            @Value("${seatwise.prediction.enabled:false}") boolean enabled,
            @Value("${seatwise.prediction.readonly-url:jdbc:mysql://localhost:3306/seatwise}")
            String url,
            @Value("${seatwise.prediction.readonly-username:seatwise_ro}") String username,
            @Value("${seatwise.prediction.readonly-password:}") String password) {
        this.scorer = scorer;
        this.enabled = enabled && !password.isBlank();
        if (enabled && password.isBlank()) {
            log.warn("prediction batch disabled: SEATWISE_RO_PASSWORD is empty");
        }
        this.readOnly = this.enabled ? new JdbcTemplate(dataSource(url, username, password)) : null;
    }

    private static DriverManagerDataSource dataSource(String url, String username, String password) {
        DriverManagerDataSource source = new DriverManagerDataSource();
        source.setUrl(url);
        source.setUsername(username);
        source.setPassword(password);
        return source;
    }

    @Scheduled(fixedDelayString = "${seatwise.prediction.interval-ms:900000}",
            initialDelayString = "${seatwise.prediction.initial-delay-ms:20000}")
    public void scheduled() {
        if (enabled) {
            try {
                long started = System.nanoTime();
                int written = runBatch();
                long elapsedMs = (System.nanoTime() - started) / 1_000_000;
                log.info("prediction batch wrote {} rows in {} ms", written, elapsedMs);
            } catch (RuntimeException exception) {
                log.warn("prediction batch failed: {}", exception.getMessage());
            }
        }
    }

    public int runBatch() {
        if (!enabled || readOnly == null || !scorer.available()) {
            return 0;
        }
        List<Map<String, Object>> zones = readOnly.queryForList(
                "SELECT zone_id, active_seat_count FROM v_prediction_zone_capacity");
        if (zones.isEmpty()) {
            return 0;
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC).withSecond(0).withNano(0);
        int minute = (now.getMinute() / SLOT_MINUTES) * SLOT_MINUTES;
        // Predict forward from the next full slot; the current half-hour may already be in progress.
        LocalDateTime firstSlot = now.withMinute(minute).plusMinutes(SLOT_MINUTES);
        LocalDateTime lastSlot = firstSlot.plusMinutes((long) SLOT_MINUTES * SLOT_COUNT);

        Map<String, Double> booked = new HashMap<>();
        for (Map<String, Object> row : readOnly.queryForList("""
                SELECT zone_id, slot_start, booking_count, cancelled_count, no_show_count
                FROM v_prediction_booking_activity
                WHERE slot_start >= ? AND slot_start < ?
                """, Timestamp.valueOf(firstSlot), Timestamp.valueOf(lastSlot))) {
            String key = row.get("zone_id") + "|" + toLocal(row.get("slot_start"));
            booked.put(key, ((Number) row.get("booking_count")).doubleValue()
                    - ((Number) row.get("cancelled_count")).doubleValue()
                    - ((Number) row.get("no_show_count")).doubleValue());
        }

        int written = 0;
        // Replace the whole forward window so stale rows from any model version or
        // feature pipeline cannot mix into the same slot.
        readOnly.update("""
                DELETE FROM occupancy_prediction
                WHERE slot_start >= ?
                """, Timestamp.valueOf(firstSlot));
        for (Map<String, Object> zone : zones) {
            String zoneId = String.valueOf(zone.get("zone_id"));
            double capacity = Math.max(1, ((Number) zone.get("active_seat_count")).doubleValue());
            double lag = 0.2;
            for (int index = 0; index < SLOT_COUNT; index++) {
                LocalDateTime slot = firstSlot.plusMinutes((long) SLOT_MINUTES * index);
                String key = zoneId + "|" + slot;
                if (booked.containsKey(key)) {
                    lag = Math.max(0.0, Math.min(1.0, booked.get(key) / capacity));
                }
                double nowUtil = lag;
                double[] features = features(lag, (lag + nowUtil) / 2, nowUtil, slot);
                double probability = scorer.score(features);
                String band = probability < 0.4 ? "LOW" : probability < 0.7 ? "MEDIUM" : "HIGH";
                // Coverage reflects whether the slot had an aggregate to anchor on;
                // the zone prior is a global fallback, so the rest is conservative.
                double coverage = booked.containsKey(key) ? 0.99 : 0.90;
                readOnly.update("""
                        INSERT INTO occupancy_prediction
                            (zone_id, slot_start, duration_minutes, model_version, feature_as_of,
                             band, probability, coverage, proxy_metric)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1)
                        ON DUPLICATE KEY UPDATE
                            band = VALUES(band), probability = VALUES(probability),
                            coverage = VALUES(coverage), feature_as_of = VALUES(feature_as_of),
                            proxy_metric = 1
                        """, zoneId, Timestamp.valueOf(slot), SLOT_MINUTES, scorer.modelVersion(),
                        Timestamp.valueOf(now), band, probability, coverage);
                written++;
            }
        }
        return written;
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

    private static double[] features(double lag, double rolling, double current,
            LocalDateTime slotUtc) {
        // The D2 model was trained on local-time seasonality; campus slots are
        // displayed in Asia/Shanghai, so build hour/day-of-week in that zone.
        var local = slotUtc.atOffset(ZoneOffset.UTC).atZoneSameInstant(SHANGHAI);
        double hour = local.getHour() + local.getMinute() / 60.0;
        double day = local.getDayOfWeek().getValue() - 1;
        return new double[] {
            lag, rolling, current,
            Math.sin(2 * Math.PI * hour / 24), Math.cos(2 * Math.PI * hour / 24),
            Math.sin(2 * Math.PI * day / 7), Math.cos(2 * Math.PI * day / 7),
            0, 0, 0, 0, 0, 0
        };
    }
}

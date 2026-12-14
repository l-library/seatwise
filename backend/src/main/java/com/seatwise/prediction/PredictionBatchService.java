package com.seatwise.prediction;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Pre-computes D1 occupancy and D2 find-seat rows every 15 minutes. Business reads use the
 * read-only views and writes go only to occupancy_prediction (SRS 7.2.5 / ADR-4).
 */
@Component
public class PredictionBatchService {

    private static final Logger log = LoggerFactory.getLogger(PredictionBatchService.class);
    private static final int SLOT_MINUTES = 30;

    private final PredictionScorer scorer;
    private final PredictionCalendar calendar;
    private final ModelRepository modelRepository;
    private final PredictionProperties properties;
    private final JdbcTemplate readOnly;
    private final TransactionTemplate transactions;
    private final boolean enabled;

    public PredictionBatchService(PredictionScorer scorer, PredictionCalendar calendar,
            ModelRepository modelRepository, PredictionProperties properties) {
        this.scorer = scorer;
        this.calendar = calendar;
        this.modelRepository = modelRepository;
        this.properties = properties;
        this.enabled = properties.isEnabled() && !properties.getReadonlyPassword().isBlank();
        if (!enabled) {
            readOnly = null;
            transactions = null;
            if (properties.isEnabled()) {
                log.warn("prediction batch disabled: SEATWISE_RO_PASSWORD is empty");
            }
            return;
        }
        DriverManagerDataSource source = new DriverManagerDataSource();
        source.setUrl(properties.getReadonlyUrl());
        source.setUsername(properties.getReadonlyUsername());
        source.setPassword(properties.getReadonlyPassword());
        readOnly = new JdbcTemplate(source);
        transactions = new TransactionTemplate(new DataSourceTransactionManager(source));
    }

    @Scheduled(fixedDelayString = "${seatwise.prediction.interval-ms:900000}",
            initialDelayString = "${seatwise.prediction.initial-delay-ms:20000}")
    public void scheduled() {
        if (!enabled) {
            return;
        }
        try {
            long started = System.nanoTime();
            int written = runBatch();
            long elapsedMs = (System.nanoTime() - started) / 1_000_000;
            log.info("prediction batch wrote {} rows in {} ms", written, elapsedMs);
        } catch (RuntimeException exception) {
            log.warn("prediction batch failed: {}", exception.getMessage());
        }
    }

    public int runBatch() {
        if (!enabled || readOnly == null) {
            return 0;
        }
        ModelRepository.Row d1 = modelRepository.active("OCCUPANCY").orElse(null);
        ModelRepository.Row d2 = modelRepository.active("FIND_SEAT").orElse(null);
        if (d1 == null || d2 == null
                || !scorer.available(d1.artifactFile())
                || !scorer.available(d2.artifactFile())) {
            return 0;
        }
        List<Map<String, Object>> zones = readOnly.queryForList(
                "SELECT zone_id, active_seat_count FROM v_prediction_zone_capacity");
        if (zones.isEmpty()) {
            return 0;
        }
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC).withSecond(0).withNano(0);
        LocalDateTime firstSlot = now.withMinute((now.getMinute() / SLOT_MINUTES) * SLOT_MINUTES)
                .plusMinutes(SLOT_MINUTES);
        int slots = Math.max(1, properties.getLookaheadSlots());
        LocalDateTime lastSlot = firstSlot.plusMinutes((long) SLOT_MINUTES * slots);
        LocalDateTime activityFrom = firstSlot.minusMinutes((long) SLOT_MINUTES * 20);
        Map<String, Double> activity = new HashMap<>();
        for (Map<String, Object> row : readOnly.queryForList("""
                SELECT zone_id, slot_start, booking_count, cancelled_count, no_show_count
                FROM v_prediction_booking_activity
                WHERE slot_start >= ? AND slot_start < ?
                """, Timestamp.valueOf(activityFrom), Timestamp.valueOf(lastSlot))) {
            double net = ((Number) row.get("booking_count")).doubleValue()
                    - ((Number) row.get("cancelled_count")).doubleValue()
                    - ((Number) row.get("no_show_count")).doubleValue();
            activity.put(row.get("zone_id") + "|" + toLocal(row.get("slot_start")),
                    Math.max(0.0, net));
        }
        PredictionFeatures features = new PredictionFeatures(calendar, scorer.zoneCategories());
        List<Object[]> rows = new ArrayList<>();
        double nowCoverage = 0.0;
        for (Map<String, Object> zone : zones) {
            String zoneId = String.valueOf(zone.get("zone_id"));
            double capacity = Math.max(1.0, ((Number) zone.get("active_seat_count")).doubleValue());
            for (int index = 0; index < slots; index++) {
                LocalDateTime slot = firstSlot.plusMinutes((long) SLOT_MINUTES * index);
                double current = utilization(activity, zoneId, slot, capacity);
                double trailing = trailingMean(activity, zoneId, slot, capacity);
                float[] vector = features.vector(current, trailing, slot, zoneId);
                double coverage = features.availability(slot);
                nowCoverage = coverage;
                try {
                    double probability = clamp(scorer.findSeatProbability(
                            d2.artifactFile(), vector));
                    double occupancy = clamp(scorer.occupancy(d1.artifactFile(), vector));
                    rows.add(row(zoneId, slot, d2.modelVersion(), band(probability),
                            probability, coverage, now));
                    rows.add(row(zoneId, slot, d1.modelVersion(), occupancyBand(occupancy),
                            occupancy, coverage, now));
                } catch (Exception exception) {
                    log.warn("prediction scoring failed for {} at {}: {}", zoneId, slot,
                            exception.getMessage());
                }
            }
        }
        if (rows.isEmpty()) {
            return 0;
        }
        Integer written = transactions.execute(status -> {
            readOnly.update("""
                    DELETE FROM occupancy_prediction
                    WHERE slot_start >= ? AND slot_start < ?
                      AND model_version IN (?, ?)
                    """, Timestamp.valueOf(firstSlot), Timestamp.valueOf(lastSlot),
                    d1.modelVersion(), d2.modelVersion());
            readOnly.batchUpdate("""
                    INSERT INTO occupancy_prediction
                        (zone_id, slot_start, duration_minutes, model_version, feature_as_of,
                         band, probability, coverage, proxy_metric)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1)
                    ON DUPLICATE KEY UPDATE
                        band = VALUES(band), probability = VALUES(probability),
                        coverage = VALUES(coverage), feature_as_of = VALUES(feature_as_of),
                        proxy_metric = 1
                    """, rows);
            return rows.size();
        });
        if (nowCoverage < 0.90) {
            log.warn("prediction batch coverage is only {}", nowCoverage);
        }
        return written == null ? 0 : written;
    }

    private static Object[] row(String zoneId, LocalDateTime slot, String modelVersion, String band,
            double probability, double coverage, LocalDateTime featureAsOf) {
        return new Object[]{zoneId, Timestamp.valueOf(slot), SLOT_MINUTES, modelVersion,
                Timestamp.valueOf(featureAsOf), band, probability, coverage};
    }

    private static double utilization(Map<String, Double> activity, String zoneId,
            LocalDateTime slot, double capacity) {
        return clamp(activity.getOrDefault(zoneId + "|" + slot, 0.0) / capacity);
    }

    private static double trailingMean(Map<String, Double> activity, String zoneId,
            LocalDateTime slot, double capacity) {
        double total = 0.0;
        int count = 0;
        for (int back = 19; back >= 0; back--) {
            LocalDateTime at = slot.minusMinutes((long) SLOT_MINUTES * back);
            total += utilization(activity, zoneId, at, capacity);
            count++;
        }
        return count == 0 ? 0.0 : total / count;
    }

    private static String band(double probability) {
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

    private static double clamp(double value) {
        return Math.max(0.0, Math.min(1.0, value));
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

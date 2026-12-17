package com.seatwise.prediction;

import com.seatwise.ops.FeatureFlagService;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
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
    private static final int LOOKBACK_SLOTS = 24;
    private static final int HORIZON_SLOTS = 4;

    private final PredictionScorer scorer;
    private final PredictionCalendar calendar;
    private final ModelRepository modelRepository;
    private final ModelGatePolicy gatePolicy;
    private final FeatureFlagService featureFlags;
    private final JdbcTemplate readOnly;
    private final TransactionTemplate transactions;
    private final boolean enabled;

    public PredictionBatchService(PredictionScorer scorer, PredictionCalendar calendar,
            ModelRepository modelRepository, ModelGatePolicy gatePolicy,
            PredictionProperties properties, FeatureFlagService featureFlags) {
        this.scorer = scorer;
        this.calendar = calendar;
        this.modelRepository = modelRepository;
        this.gatePolicy = gatePolicy;
        this.featureFlags = featureFlags;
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
        if (!enabled || readOnly == null || !featureFlags.enabled("prediction")) {
            return 0;
        }
        ModelRepository.Row d1 = modelRepository.active("OCCUPANCY").orElse(null);
        ModelRepository.Row d2 = modelRepository.active("FIND_SEAT").orElse(null);
        if (d1 == null || d2 == null
                || !scorer.available(d1.artifactFile())
                || !scorer.available(d2.artifactFile())
                || !gatePolicy.publishable(d1)
                || !gatePolicy.publishable(d2)) {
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
        LocalDateTime lastSlot = firstSlot.plusMinutes((long) SLOT_MINUTES * HORIZON_SLOTS);
        LocalDateTime activityFrom = firstSlot.minusMinutes((long) SLOT_MINUTES * LOOKBACK_SLOTS);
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
        Map<String, List<Object[]>> rowsByZone = new LinkedHashMap<>();
        double nowCoverage = 1.0;
        for (Map<String, Object> zone : zones) {
            String zoneId = String.valueOf(zone.get("zone_id"));
            double capacity = Math.max(1.0, ((Number) zone.get("active_seat_count")).doubleValue());
            List<Double> history = new ArrayList<>(LOOKBACK_SLOTS);
            int observedHistory = 0;
            for (int back = LOOKBACK_SLOTS; back >= 1; back--) {
                LocalDateTime slot = firstSlot.minusMinutes((long) SLOT_MINUTES * back);
                String key = zoneId + "|" + slot;
                if (activity.containsKey(key)) {
                    observedHistory++;
                }
                history.add(utilization(activity, zoneId, slot, capacity));
            }
            if (observedHistory != LOOKBACK_SLOTS) {
                // A privacy-filtered or missing aggregate is not an observed zero. Without a
                // complete history the model must not refresh a numeric prediction.
                log.warn("prediction history incomplete for {} at {}: {}/{} slots",
                        zoneId, firstSlot, observedHistory, LOOKBACK_SLOTS);
                continue;
            }
            double historyCoverage = observedHistory / (double) LOOKBACK_SLOTS;
            List<Object[]> zoneRows = new ArrayList<>();
            try {
                Map<String, float[]> d1Inputs = features.d1Inputs(
                        history, firstSlot, zoneId, capacity);
                float[] d1Path = scorer.quantiles(d1.artifactFile(), d1Inputs);
                if (d1Path.length != HORIZON_SLOTS * 2) {
                    log.warn("D1 output shape mismatch for {}: {}", zoneId, d1Path.length);
                    continue;
                }
                for (int index = 0; index < HORIZON_SLOTS; index++) {
                    LocalDateTime slot = firstSlot.plusMinutes((long) SLOT_MINUTES * index);
                    double coverage = Math.min(features.availability(slot), historyCoverage);
                    nowCoverage = Math.min(nowCoverage, coverage);
                    double p50 = clamp(d1Path[index * 2]);
                    double p90 = Math.max(p50, clamp(d1Path[index * 2 + 1]));
                    zoneRows.add(d1Row(zoneId, slot, d1.modelVersion(), occupancyBand(p50),
                            p50, p90, coverage, now));
                    Map<String, float[]> d2Inputs = features.d2Inputs(
                            p50, p90, capacity, slot, zoneId, d1Path);
                    double probability = clamp(scorer.findSeatProbability(
                            d2.artifactFile(), d2Inputs));
                    zoneRows.add(d2Row(zoneId, slot, d2.modelVersion(), band(probability),
                            probability, coverage, now));
                }
                rowsByZone.put(zoneId, zoneRows);
            } catch (Exception exception) {
                // Scoring failed for this zone: discard all its rows and keep its previous
                // stored results. Other zones can still publish atomically below.
                log.warn("prediction scoring failed for {} at {}: {}", zoneId, firstSlot,
                        exception.getMessage());
            }
        }
        if (rowsByZone.isEmpty()) {
            return 0;
        }
        Integer written = transactions.execute(status -> {
            int count = 0;
            for (Map.Entry<String, List<Object[]>> entry : rowsByZone.entrySet()) {
                readOnly.update("""
                        DELETE FROM occupancy_prediction
                        WHERE zone_id = ? AND slot_start >= ? AND slot_start < ?
                          AND model_version IN (?, ?)
                        """, entry.getKey(), Timestamp.valueOf(firstSlot),
                        Timestamp.valueOf(lastSlot), d1.modelVersion(), d2.modelVersion());
                readOnly.batchUpdate("""
                        INSERT INTO occupancy_prediction
                            (zone_id, slot_start, duration_minutes, model_version, feature_as_of,
                             band, probability, p50, p90, coverage, proxy_metric)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1)
                        ON DUPLICATE KEY UPDATE
                            band = VALUES(band), probability = VALUES(probability),
                            p50 = VALUES(p50), p90 = VALUES(p90),
                            coverage = VALUES(coverage), feature_as_of = VALUES(feature_as_of),
                            proxy_metric = 1
                        """, entry.getValue());
                count += entry.getValue().size();
            }
            return count;
        });
        if (nowCoverage < 0.90) {
            log.warn("prediction batch coverage is only {}", nowCoverage);
        }
        return written == null ? 0 : written;
    }

    private static Object[] d1Row(String zoneId, LocalDateTime slot, String modelVersion,
            String band, double p50, double p90, double coverage, LocalDateTime featureAsOf) {
        return new Object[]{zoneId, Timestamp.valueOf(slot), SLOT_MINUTES, modelVersion,
                Timestamp.valueOf(featureAsOf), band, null, p50, p90, coverage};
    }

    private static Object[] d2Row(String zoneId, LocalDateTime slot, String modelVersion,
            String band, double probability, double coverage, LocalDateTime featureAsOf) {
        return new Object[]{zoneId, Timestamp.valueOf(slot), SLOT_MINUTES, modelVersion,
                Timestamp.valueOf(featureAsOf), band, probability, null, null, coverage};
    }

    private static double utilization(Map<String, Double> activity, String zoneId,
            LocalDateTime slot, double capacity) {
        return clamp(activity.getOrDefault(zoneId + "|" + slot, 0.0) / capacity);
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

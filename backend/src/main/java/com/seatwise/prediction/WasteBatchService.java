package com.seatwise.prediction;

import com.seatwise.ops.FeatureFlagService;
import java.sql.Timestamp;
import java.time.Duration;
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
 * Runs the B1/B2/D3 chain and writes expected waste to waste_estimate.
 * B1/B2/D3 may be assumption-only mocks; they never update business tables.
 */
@Component
public class WasteBatchService {

    private static final Logger log = LoggerFactory.getLogger(WasteBatchService.class);
    private static final int SLOT_MINUTES = 30;
    private static final int HORIZON_SLOTS = 4;
    private static final float[] ZERO_STAY_HISTORY = new float[8];
    private static final float[] ZERO_STAY_MASK = new float[8];
    private static final float[] ZERO_HISTORY = new float[4];
    private static final float[] ZERO_HISTORY_MASK = new float[4];

    private final PredictionScorer scorer;
    private final PredictionCalendar calendar;
    private final ModelRepository modelRepository;
    private final ModelGatePolicy gatePolicy;
    private final FeatureFlagService featureFlags;
    private final JdbcTemplate readOnly;
    private final TransactionTemplate transactions;
    private final boolean enabled;

    public WasteBatchService(PredictionScorer scorer, PredictionCalendar calendar,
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
            int written = runBatch();
            log.info("waste batch wrote {} rows", written);
        } catch (RuntimeException exception) {
            log.warn("waste batch failed: {}", exception.getMessage());
        }
    }

    public int runBatch() {
        if (!enabled || readOnly == null || !featureFlags.enabled("prediction")) {
            return 0;
        }
        ModelRepository.Row b1 = modelRepository.active("STAY_DURATION").orElse(null);
        ModelRepository.Row b2 = modelRepository.active("NO_SHOW").orElse(null);
        ModelRepository.Row d3 = modelRepository.active("WASTE").orElse(null);
        if (b1 == null || b2 == null || d3 == null
                || !usable(b1) || !usable(b2) || !usable(d3)
                || !scorer.available(b1.artifactFile())
                || !scorer.available(b2.artifactFile())
                || !scorer.available(d3.artifactFile())) {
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
        Map<String, Double> bookedSeats = new HashMap<>();
        for (Map<String, Object> row : readOnly.queryForList("""
                SELECT zone_id, slot_start, booking_count, cancelled_count, no_show_count
                FROM v_prediction_booking_activity
                WHERE slot_start >= ? AND slot_start < ?
                """, Timestamp.valueOf(firstSlot), Timestamp.valueOf(lastSlot))) {
            double net = ((Number) row.get("booking_count")).doubleValue()
                    - ((Number) row.get("cancelled_count")).doubleValue()
                    - ((Number) row.get("no_show_count")).doubleValue();
            bookedSeats.put(row.get("zone_id") + "|" + toLocal(row.get("slot_start")),
                    Math.max(0.0, net));
        }
        PredictionFeatures features = new PredictionFeatures(calendar, scorer.zoneCategories());
        Map<String, List<Object[]>> rowsByZone = new LinkedHashMap<>();
        for (Map<String, Object> zone : zones) {
            String zoneId = String.valueOf(zone.get("zone_id"));
            double capacity = Math.max(1.0,
                    ((Number) zone.get("active_seat_count")).doubleValue());
            List<Object[]> zoneRows = new ArrayList<>();
            try {
                for (int index = 0; index < HORIZON_SLOTS; index++) {
                    LocalDateTime slot = firstSlot.plusMinutes((long) SLOT_MINUTES * index);
                    Map<String, float[]> b1Inputs = features.b1Inputs(slot, zoneId, capacity,
                            ZERO_STAY_HISTORY, ZERO_STAY_MASK);
                    float[] stayQuantiles = scorer.run(b1.artifactFile(), "stay_quantiles",
                            b1Inputs);
                    float[] mean = scorer.run(b1.artifactFile(), "mean_stay_minutes", b1Inputs);
                    if (stayQuantiles.length != 3 || mean.length != 1) {
                        throw new IllegalStateException("B1 output shape mismatch");
                    }
                    float advanceHours = (float) Math.max(0.0,
                            Duration.between(now, slot).toMinutes() / 60.0);
                    Map<String, float[]> b2Inputs = features.b2Inputs(slot, zoneId,
                            advanceHours, SLOT_MINUTES, ZERO_HISTORY, ZERO_HISTORY_MASK);
                    float[] noShow = scorer.run(b2.artifactFile(), "probabilities", b2Inputs);
                    if (noShow.length != 2) {
                        throw new IllegalStateException("B2 output shape mismatch");
                    }
                    double booked = bookedSeats.getOrDefault(zoneId + "|" + slot, 0.0);
                    Map<String, float[]> d3Inputs = features.d3Inputs(stayQuantiles, mean[0],
                            noShow, capacity, booked, SLOT_MINUTES, slot, zoneId,
                            new float[]{0.0f, 0.0f});
                    float[] waste = scorer.run(d3.artifactFile(),
                            "expected_waste_seat_minutes", d3Inputs);
                    if (waste.length != 1) {
                        throw new IllegalStateException("D3 output shape mismatch");
                    }
                    zoneRows.add(new Object[]{
                            zoneId, Timestamp.valueOf(slot), SLOT_MINUTES, d3.modelVersion(),
                            Timestamp.valueOf(now), Math.max(0.0, (double) waste[0]),
                            Math.min(features.availability(slot), 1.0)
                    });
                }
                rowsByZone.put(zoneId, zoneRows);
            } catch (Exception exception) {
                log.warn("waste scoring failed for {} at {}: {}", zoneId, firstSlot,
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
                        DELETE FROM waste_estimate
                        WHERE zone_id = ? AND slot_start >= ? AND slot_start < ?
                          AND duration_minutes = ? AND model_version = ?
                        """, entry.getKey(), Timestamp.valueOf(firstSlot),
                        Timestamp.valueOf(lastSlot), SLOT_MINUTES, d3.modelVersion());
                readOnly.batchUpdate("""
                        INSERT INTO waste_estimate
                            (zone_id, slot_start, duration_minutes, model_version, feature_as_of,
                             expected_waste_seat_minutes, coverage)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        ON DUPLICATE KEY UPDATE
                            expected_waste_seat_minutes = VALUES(expected_waste_seat_minutes),
                            coverage = VALUES(coverage), feature_as_of = VALUES(feature_as_of)
                        """, entry.getValue());
                count += entry.getValue().size();
            }
            return count;
        });
        return written == null ? 0 : written;
    }

    private boolean usable(ModelRepository.Row row) {
        return gatePolicy.publishable(row) || gatePolicy.assumptionOnly(row);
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

package com.seatwise.prediction;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Builds the exact named D1/D2 input heads from the exported feature contract. */
public final class PredictionFeatures {

    private static final int LOOKBACK = 24;
    private static final int HORIZONS = 4;
    private static final int SLOT_MINUTES = 30;

    private final PredictionCalendar calendar;
    private final List<String> zoneCategories;

    public PredictionFeatures(PredictionCalendar calendar, List<String> zoneCategories) {
        this.calendar = calendar;
        this.zoneCategories = zoneCategories;
    }

    public Map<String, float[]> d1Inputs(List<Double> history, LocalDateTime firstSlot,
            String zoneId, double capacity) {
        if (history.size() != LOOKBACK) {
            throw new IllegalArgumentException("D1 requires exactly " + LOOKBACK + " history slots.");
        }
        float[] sequence = new float[LOOKBACK * 10];
        for (int index = 0; index < LOOKBACK; index++) {
            LocalDateTime slot = firstSlot.minusMinutes((long) SLOT_MINUTES * (LOOKBACK - index));
            int offset = index * 10;
            sequence[offset] = history.get(index).floatValue();
            writeTimeFeatures(sequence, offset + 1, slot);
        }
        float[] targetFeatures = new float[HORIZONS * 9];
        for (int horizon = 0; horizon < HORIZONS; horizon++) {
            LocalDateTime slot = firstSlot.plusMinutes((long) SLOT_MINUTES * horizon);
            writeTimeFeatures(targetFeatures, horizon * 9, slot);
        }
        float[] zoneFeatures = new float[7];
        int zoneIndex = zoneCategories.indexOf(zoneId);
        if (zoneIndex >= 0 && zoneIndex < 6) {
            zoneFeatures[zoneIndex] = 1.0f;
        }
        zoneFeatures[6] = (float) Math.max(0.0, capacity / 100.0);
        float[] external = new float[3];
        ZonedDateTime local = PredictionScorer.local(firstSlot);
        double[] values = calendar.features(local.toLocalDate()).orElse(null);
        if (values != null) {
            external[0] = (float) values[0];
            external[1] = (float) values[1];
            external[2] = (float) values[2];
        }
        Map<String, float[]> inputs = new LinkedHashMap<>();
        inputs.put("sequence", sequence);
        inputs.put("target_features", targetFeatures);
        inputs.put("zone_features", zoneFeatures);
        inputs.put("external_context", external);
        return inputs;
    }

    public Map<String, float[]> d2Inputs(double p50, double p90, double capacity,
            LocalDateTime targetSlot, String zoneId, float[] d1Path) {
        if (d1Path.length != HORIZONS * 2) {
            throw new IllegalArgumentException("D2 requires a full 4 x 2 D1 path.");
        }
        float[] d1Quantiles = {
            (float) p50, (float) p90
        };
        float[] seatContext = {
            (float) capacity,
            (float) (capacity * (1.0 - p50)),
            (float) (capacity * (1.0 - p90)),
            (float) (p90 - p50)
        };
        float[] targetFeatures = new float[9];
        writeTimeFeatures(targetFeatures, 0, targetSlot);
        float[] zoneFeatures = new float[6];
        int zoneIndex = zoneCategories.indexOf(zoneId);
        if (zoneIndex >= 0 && zoneIndex < 6) {
            zoneFeatures[zoneIndex] = 1.0f;
        }
        Map<String, float[]> inputs = new LinkedHashMap<>();
        inputs.put("d1_quantiles", d1Quantiles);
        inputs.put("seat_context", seatContext);
        inputs.put("target_features", targetFeatures);
        inputs.put("zone_features", zoneFeatures);
        inputs.put("d1_path", d1Path.clone());
        return inputs;
    }

    public double availability(LocalDateTime slotUtc) {
        ZonedDateTime local = slotUtc.atOffset(ZoneOffset.UTC)
                .atZoneSameInstant(PredictionScorer.shanghai());
        return calendar.available(local.toLocalDate()) ? 1.0 : 0.0;
    }

    private static void writeTimeFeatures(float[] target, int offset, LocalDateTime slotUtc) {
        ZonedDateTime local = PredictionScorer.local(slotUtc);
        target[offset] = (float) Math.sin(2 * Math.PI * local.getHour() / 24.0);
        target[offset + 1] = (float) Math.cos(2 * Math.PI * local.getHour() / 24.0);
        target[offset + 2 + local.getDayOfWeek().getValue() - 1] = 1.0f;
    }
}

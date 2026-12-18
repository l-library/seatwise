package com.seatwise.prediction;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Builds the named B1/B2/B3-7D/D1/D2/D3 input heads from the exported feature contract. */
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

    /**
     * B3-7D takes 28 completed days plus seven known future day-feature rows.
     * The ONNX artifact performs the seven-step rollout and returns ratio quantiles.
     */
    public Map<String, float[]> b3SevenDayInputs(List<Double> history, LocalDate anchorDate) {
        if (history == null || history.size() != 28) {
            throw new IllegalArgumentException("B3-7D requires exactly 28 historical days.");
        }
        if (anchorDate == null) {
            throw new IllegalArgumentException("B3-7D requires an anchor date.");
        }
        float[] sequence = new float[28 * 13];
        for (int index = 0; index < 28; index++) {
            LocalDate date = anchorDate.minusDays(27 - index);
            double[] calendarFeatures = calendar.features(date)
                    .orElseThrow(() -> new IllegalStateException(
                            "calendar unavailable for B3-7D history date " + date));
            int offset = index * 13;
            sequence[offset] = (float) Math.log1p(Math.max(0.0, history.get(index)));
            sequence[offset + 1 + date.getDayOfWeek().getValue() - 1] = 1.0f;
            sequence[offset + 8] = (float) calendarFeatures[0];
            sequence[offset + 9] = (float) calendarFeatures[1];
            sequence[offset + 10] = (float) calendarFeatures[2];
            sequence[offset + 11] = (float) Math.sin(2 * Math.PI * date.getMonthValue() / 12.0);
            sequence[offset + 12] = (float) Math.cos(2 * Math.PI * date.getMonthValue() / 12.0);
        }
        float[] targetFeatures = new float[7 * 14];
        for (int horizon = 0; horizon < 7; horizon++) {
            LocalDate date = anchorDate.plusDays(horizon + 1L);
            double[] calendarFeatures = calendar.features(date)
                    .orElseThrow(() -> new IllegalStateException(
                            "calendar unavailable for B3-7D target date " + date));
            int offset = horizon * 14;
            targetFeatures[offset + date.getDayOfWeek().getValue() - 1] = 1.0f;
            targetFeatures[offset + 7] = (float) calendarFeatures[0];
            targetFeatures[offset + 8] = (float) calendarFeatures[1];
            targetFeatures[offset + 9] = (float) calendarFeatures[2];
            targetFeatures[offset + 10] =
                    (float) Math.sin(2 * Math.PI * date.getMonthValue() / 12.0);
            targetFeatures[offset + 11] =
                    (float) Math.cos(2 * Math.PI * date.getMonthValue() / 12.0);
            targetFeatures[offset + 12] =
                    (float) Math.sin(2 * Math.PI * date.getDayOfYear() / 365.25);
            targetFeatures[offset + 13] =
                    (float) Math.cos(2 * Math.PI * date.getDayOfYear() / 365.25);
        }
        Map<String, float[]> inputs = new LinkedHashMap<>();
        inputs.put("sequence", sequence);
        inputs.put("target_features", targetFeatures);
        inputs.put("timetable_context", new float[7]);
        inputs.put("holiday_context", new float[2]);
        return inputs;
    }

    public Map<String, float[]> b1Inputs(LocalDateTime targetSlot, String zoneId,
            double capacity, float[] stayHistory, float[] stayHistoryMask) {
        if (stayHistory.length != 8 || stayHistoryMask.length != 8) {
            throw new IllegalArgumentException("B1 requires 8 stay-history values and 8 mask flags.");
        }
        float[] targetFeatures = targetFeatures(targetSlot);
        float[] zoneFeatures = new float[7];
        writeZoneFeatures(zoneFeatures, zoneId);
        zoneFeatures[6] = (float) Math.max(0.0, capacity / 100.0);
        Map<String, float[]> inputs = new LinkedHashMap<>();
        inputs.put("target_features", targetFeatures);
        inputs.put("zone_features", zoneFeatures);
        inputs.put("stay_history", stayHistory.clone());
        inputs.put("stay_history_mask", stayHistoryMask.clone());
        inputs.put("external_context", externalContext(targetSlot));
        return inputs;
    }

    public Map<String, float[]> b2Inputs(LocalDateTime targetSlot, String zoneId,
            float advanceHours, float durationMinutes, float[] historyFeatures,
            float[] historyMask) {
        if (historyFeatures.length != 4 || historyMask.length != 4) {
            throw new IllegalArgumentException("B2 requires 4 history values and 4 mask flags.");
        }
        float[] zoneFeatures = new float[6];
        int zoneIndex = zoneCategories.indexOf(zoneId);
        if (zoneIndex >= 0 && zoneIndex < 6) {
            zoneFeatures[zoneIndex] = 1.0f;
        }
        Map<String, float[]> inputs = new LinkedHashMap<>();
        inputs.put("target_features", targetFeatures(targetSlot));
        inputs.put("zone_features", zoneFeatures);
        inputs.put("booking_features", new float[]{advanceHours, durationMinutes});
        inputs.put("history_features", historyFeatures.clone());
        inputs.put("history_mask", historyMask.clone());
        inputs.put("external_context", externalContext(targetSlot));
        return inputs;
    }

    public Map<String, float[]> d3Inputs(float[] stayQuantiles, float meanStayMinutes,
            float[] noShowProbabilities, double capacity, double bookedSeats,
            double bookedMinutes, LocalDateTime targetSlot, String zoneId,
            float[] d1Quantiles) {
        if (stayQuantiles.length != 3 || noShowProbabilities.length != 2
                || d1Quantiles.length != 2) {
            throw new IllegalArgumentException("D3 requires B1/B2 outputs and 2 D1 quantiles.");
        }
        float[] zoneFeatures = new float[6];
        int zoneIndex = zoneCategories.indexOf(zoneId);
        if (zoneIndex >= 0 && zoneIndex < 6) {
            zoneFeatures[zoneIndex] = 1.0f;
        }
        float[] seatContext = {
            (float) Math.max(0.0, capacity),
            (float) Math.max(0.0, bookedSeats),
            (float) Math.max(0.0, bookedMinutes)
        };
        Map<String, float[]> inputs = new LinkedHashMap<>();
        inputs.put("stay_quantiles", stayQuantiles.clone());
        inputs.put("mean_stay_minutes", new float[]{meanStayMinutes});
        inputs.put("no_show_probabilities", noShowProbabilities.clone());
        inputs.put("seat_context", seatContext);
        inputs.put("target_features", targetFeatures(targetSlot));
        inputs.put("zone_features", zoneFeatures);
        inputs.put("d1_quantiles", d1Quantiles.clone());
        inputs.put("external_context", externalContext(targetSlot));
        return inputs;
    }

    public double availability(LocalDateTime slotUtc) {
        ZonedDateTime local = slotUtc.atOffset(ZoneOffset.UTC)
                .atZoneSameInstant(PredictionScorer.shanghai());
        return calendar.available(local.toLocalDate()) ? 1.0 : 0.0;
    }

    private float[] targetFeatures(LocalDateTime targetSlot) {
        float[] target = new float[9];
        writeTimeFeatures(target, 0, targetSlot);
        return target;
    }

    private float[] externalContext(LocalDateTime slotUtc) {
        float[] external = new float[3];
        ZonedDateTime local = PredictionScorer.local(slotUtc);
        double[] values = calendar.features(local.toLocalDate()).orElse(null);
        if (values != null) {
            external[0] = (float) values[0];
            external[1] = (float) values[1];
            external[2] = (float) values[2];
        }
        return external;
    }

    private void writeZoneFeatures(float[] target, String zoneId) {
        int zoneIndex = zoneCategories.indexOf(zoneId);
        if (zoneIndex >= 0 && zoneIndex < 6) {
            target[zoneIndex] = 1.0f;
        }
    }

    private static void writeTimeFeatures(float[] target, int offset, LocalDateTime slotUtc) {
        ZonedDateTime local = PredictionScorer.local(slotUtc);
        target[offset] = (float) Math.sin(2 * Math.PI * local.getHour() / 24.0);
        target[offset + 1] = (float) Math.cos(2 * Math.PI * local.getHour() / 24.0);
        target[offset + 2 + local.getDayOfWeek().getValue() - 1] = 1.0f;
    }
}

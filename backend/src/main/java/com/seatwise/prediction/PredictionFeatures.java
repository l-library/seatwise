package com.seatwise.prediction;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;

/** Builds the exact D1/D2 feature order from the exported contract. */
public final class PredictionFeatures {

    private final PredictionCalendar calendar;
    private final List<String> zoneCategories;

    public PredictionFeatures(PredictionCalendar calendar, List<String> zoneCategories) {
        this.calendar = calendar;
        this.zoneCategories = zoneCategories;
    }

    public float[] vector(double currentUtilization, double trailingMean, LocalDateTime slotUtc,
            String zoneId) {
        ZonedDateTime local = PredictionScorer.local(slotUtc);
        LocalDate date = local.toLocalDate();
        double[] external = calendar.features(date).orElse(new double[]{0.0, 0.0, 0.0});
        int zoneIndex = zoneCategories.indexOf(zoneId);
        float[] features = new float[20];
        features[0] = (float) currentUtilization;
        features[1] = (float) trailingMean;
        features[2] = (float) Math.sin(2 * Math.PI * local.getHour() / 24.0);
        features[3] = (float) Math.cos(2 * Math.PI * local.getHour() / 24.0);
        int weekday = local.getDayOfWeek().getValue() - 1;
        features[4 + weekday] = 1.0f;
        if (zoneIndex >= 0 && zoneIndex < 6) {
            features[11 + zoneIndex] = 1.0f;
        }
        features[17] = (float) external[0];
        features[18] = (float) external[1];
        features[19] = (float) external[2];
        return features;
    }

    public double availability(LocalDateTime slotUtc) {
        ZonedDateTime local = slotUtc.atOffset(ZoneOffset.UTC)
                .atZoneSameInstant(PredictionScorer.shanghai());
        return calendar.available(local.toLocalDate()) ? 1.0 : 0.0;
    }
}

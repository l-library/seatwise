package com.seatwise.prediction;

import com.seatwise.insight.ForecastHistoryService;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/** Local-clock features shared with the offline weekly models. */
final class WeeklyForecastFeatures {

    record Baseline(double mean, double p90, double capacity) {
    }

    record Batch(float[] values, float[] history, List<Baseline> baselines) {
    }

    private WeeklyForecastFeatures() {
    }

    static Batch build(ForecastHistoryService.Snapshot snapshot, String zone, List<String> zones) {
        LocalDate start = snapshot.anchor().minusDays(27);
        double[][] history = new double[28][24];
        for (double[] day : history) {
            Arrays.fill(day, Double.NaN);
        }
        double[] capacities = new double[24];
        int[] counts = new int[24];
        for (ForecastHistoryService.Hour row : snapshot.hours()) {
            int day = Math.toIntExact(row.slotStart().toLocalDate().toEpochDay() - start.toEpochDay());
            int hour = row.slotStart().getHour();
            if (day < 0 || day >= 28 || !Double.isFinite(row.capacity()) || row.capacity() <= 0
                    || !Double.isFinite(row.occupied()) || row.occupied() < 0
                    || Double.isFinite(history[day][hour])) {
                throw new IllegalArgumentException("Invalid weekly history cell");
            }
            history[day][hour] = Math.min(1.0, row.occupied() / row.capacity());
            capacities[hour] += row.capacity();
            counts[hour]++;
        }
        List<Double> all = new ArrayList<>();
        List<Double> recentAll = new ArrayList<>();
        for (int day = 0; day < 28; day++) {
            for (double value : history[day]) {
                if (Double.isFinite(value)) {
                    all.add(value);
                    if (day >= 21) {
                        recentAll.add(value);
                    }
                }
            }
        }
        if (all.size() < Math.ceil(28 * 24 * 0.90) || recentAll.isEmpty()) {
            throw new IllegalArgumentException("Insufficient weekly history coverage");
        }
        float[] features = new float[168 * (18 + zones.size())];
        List<Baseline> baselines = new ArrayList<>();
        int offset = 0;
        for (int ahead = 1; ahead <= 7; ahead++) {
            int weekday = snapshot.anchor().plusDays(ahead).getDayOfWeek().getValue() - 1;
            for (int hour = 0; hour < 24; hour++) {
                List<Double> values = new ArrayList<>();
                List<Double> same = new ArrayList<>();
                List<Double> recent = new ArrayList<>();
                for (int day = 0; day < 28; day++) {
                    double value = history[day][hour];
                    if (!Double.isFinite(value)) {
                        continue;
                    }
                    values.add(value);
                    if (start.plusDays(day).getDayOfWeek().getValue() - 1 == weekday) {
                        same.add(value);
                    }
                    if (day >= 21) {
                        recent.add(value);
                    }
                }
                if (values.size() < 14 || recent.size() < 3) {
                    throw new IllegalArgumentException("Insufficient weekly feature group");
                }
                double support = same.size() / 4.0;
                if (same.isEmpty()) {
                    same.addAll(values);
                }
                double[] row = {
                    mean(values), p90(values), mean(same), p90(same), mean(recent),
                    mean(all), mean(recentAll),
                    Math.sin(2 * Math.PI * hour / 24), Math.cos(2 * Math.PI * hour / 24),
                    Math.sin(2 * Math.PI * weekday / 7), Math.cos(2 * Math.PI * weekday / 7),
                    weekday >= 5 ? 1.0 : 0.0, ahead / 7.0, freeFrequency(same), freeFrequency(values), support,
                    freeFrequency(recentAll), freeFrequency(all)
                };
                for (double value : row) {
                    features[offset++] = (float) value;
                }
                for (String name : zones) {
                    features[offset++] = zone.equals(name) ? 1.0f : 0.0f;
                }
                if (ahead == 1) {
                    baselines.add(new Baseline(mean(values), p90(values), capacities[hour] / counts[hour]));
                }
            }
        }
        float[] historyTensor = new float[28 * 24 * 3];
        int index = 0;
        for (double[] day : history) {
            for (double value : day) {
                boolean observed = Double.isFinite(value);
                historyTensor[index++] = observed ? (float) value : 0.0f;
                historyTensor[index++] = observed ? 1.0f : 0.0f;
                // Online history coverage treats every local hour as expected.
                historyTensor[index++] = 1.0f;
            }
        }
        return new Batch(features, historyTensor, List.copyOf(baselines));
    }

    private static double mean(List<Double> values) {
        return values.stream().mapToDouble(Double::doubleValue).average().orElseThrow();
    }

    private static double p90(List<Double> values) {
        List<Double> sorted = values.stream().sorted(Comparator.naturalOrder()).toList();
        return sorted.get((int) Math.ceil(sorted.size() * 0.90) - 1);
    }

    private static double freeFrequency(List<Double> values) {
        return values.stream().filter(value -> value < 0.80).count() / (double) values.size();
    }
}

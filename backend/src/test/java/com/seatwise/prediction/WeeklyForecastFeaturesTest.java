package com.seatwise.prediction;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.seatwise.insight.ForecastHistoryService;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class WeeklyForecastFeaturesTest {

    @Test
    void matchesPythonFeaturesAcrossHoursWeekdaysAndMissingCells() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        var fixture = mapper.readTree(getClass().getResourceAsStream("/weekly-feature-parity.json"));
        LocalDate start = LocalDate.parse(fixture.path("start").asString());
        List<String> zones = new ArrayList<>();
        fixture.path("zones").forEach(node -> zones.add(node.asString()));
        List<ForecastHistoryService.Hour> hours = new ArrayList<>();
        for (int day = 0; day < 28; day++) {
            for (int hour = 0; hour < 24; hour++) {
                boolean missing = false;
                for (var cell : fixture.path("missing")) {
                    missing |= cell.get(0).asInt() == day && cell.get(1).asInt() == hour;
                }
                if (!missing) {
                    hours.add(new ForecastHistoryService.Hour(start.plusDays(day).atTime(hour, 0),
                            100, (day * 24 + hour) % 101));
                }
            }
        }
        var snapshot = new ForecastHistoryService.Snapshot(start.plusDays(27), hours);
        var batch = WeeklyForecastFeatures.build(snapshot, "Newton", zones);
        assertEquals(28 * 24 * 3, batch.history().length);
        for (int offset = 0; offset < batch.history().length; offset += 3) {
            int cell = offset / 3;
            boolean missing = false;
            for (var fixtureCell : fixture.path("missing")) {
                missing |= fixtureCell.get(0).asInt() * 24 + fixtureCell.get(1).asInt() == cell;
            }
            float[] expected = {missing ? 0.0f : (cell % 101) / 100.0f, missing ? 0.0f : 1.0f, 1.0f};
            float[] actual = {batch.history()[offset], batch.history()[offset + 1], batch.history()[offset + 2]};
            assertArrayEquals(expected, actual, 1e-6f);
        }
        for (String index : List.of("0", "10", "37", "167")) {
            var expectedRow = fixture.path("rows").path(index);
            float[] expected = new float[expectedRow.size()];
            float[] actual = new float[expected.length];
            for (int i = 0; i < expected.length; i++) {
                expected[i] = (float) expectedRow.get(i).asDouble();
                actual[i] = batch.values()[Integer.parseInt(index) * expected.length + i];
            }
            assertArrayEquals(expected, actual, 1e-6f);
        }
    }

    @Test
    void missingHistoryCannotBecomeObservedZero() {
        var snapshot = new ForecastHistoryService.Snapshot(LocalDate.of(2025, 6, 2), List.of());
        assertThrows(IllegalArgumentException.class,
                () -> WeeklyForecastFeatures.build(snapshot, "Newton", List.of("Newton")));
    }

    @Test
    void weeklyFamilyRequiresBothQualityAndCoverageGates() {
        ModelGatePolicy policy = new ModelGatePolicy(new ObjectMapper());
        for (String gates : List.of("{}", "{\"contract\":\"PASS\"}", "{\"g2\":\"PASS\"}",
                "{\"g2\":\"PASS\",\"g3\":\"FAIL\"}")) {
            assertFalse(policy.publishable(new ModelRepository.Row("weekly", "ZONE_FORECAST_7D", "CANDIDATE",
                    LocalDate.of(2024, 12, 9), LocalDate.of(2025, 5, 19), "{}", gates, "weekly.onnx")));
        }
    }
}

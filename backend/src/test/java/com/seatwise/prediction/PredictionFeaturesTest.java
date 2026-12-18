package com.seatwise.prediction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class PredictionFeaturesTest {

    @Test
    void b3SevenDayInputsMatchTrainingWindowAndTargetFeatureOrder() {
        PredictionCalendar calendar = mock(PredictionCalendar.class);
        when(calendar.features(any())).thenReturn(Optional.of(new double[]{1.0, 0.0, 0.5}));
        PredictionFeatures features = new PredictionFeatures(calendar, List.of());
        List<Double> history = IntStream.rangeClosed(1, 28)
                .mapToObj(value -> (double) value).toList();

        Map<String, float[]> inputs = features.b3SevenDayInputs(
                history, LocalDate.of(2025, 6, 1));

        float[] sequence = inputs.get("sequence");
        float[] targetFeatures = inputs.get("target_features");
        assertEquals(28 * 13, sequence.length);
        assertEquals(7 * 14, targetFeatures.length);
        assertEquals(7, inputs.get("timetable_context").length);
        assertEquals(2, inputs.get("holiday_context").length);
        assertEquals((float) Math.log1p(28.0), sequence[27 * 13], 1e-5);
        assertEquals(1.0f, targetFeatures[0], 1e-5);
        assertEquals(1.0f, targetFeatures[7], 1e-5);
        assertEquals(0.0f, targetFeatures[8], 1e-5);
        assertEquals(0.5f, targetFeatures[9], 1e-5);
        assertEquals(1.0f, targetFeatures[14 + 1], 1e-5);
        assertEquals(0.5f, targetFeatures[14 + 9], 1e-5);
    }
}

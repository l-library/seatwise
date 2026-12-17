package com.seatwise.insight;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class InsightServiceTest {

    @Test
    void comparesUtilizationRatherThanUnnormalizedRegionalTotals() {
        InsightRepository repository = mock(InsightRepository.class);
        LocalDate day = LocalDate.of(2026, 12, 1);
        when(repository.summary(day, day.plusDays(1), null)).thenReturn(List.of(
                new InsightRepository.SummaryRow(day, "small", 60, 30, 0, 0, 0, 0),
                new InsightRepository.SummaryRow(day, "large", 120, 60, 0, 0, 0, 0)));
        when(repository.capacities(null)).thenReturn(List.of(
                new InsightRepository.ZoneCapacity("small", 1, 60),
                new InsightRepository.ZoneCapacity("large", 2, 60)));
        Map<String, Object> result = new InsightService(repository).overview(null, day, day.plusDays(1));
        assertEquals(List.of(
                Map.of("key", "effective_utilization", "value", 0.5, "unit", "ratio", "coverage", 1.0),
                Map.of("key", "waste_seat_minutes", "value", 0.0, "unit", "seat_minutes", "coverage", 1.0),
                Map.of("key", "floor_imbalance", "value", 0.0, "unit", "ratio", "coverage", 1.0)),
                result.get("metrics"));
    }

    @Test
    void emptyHistoryDoesNotProduceZeroValuedMetrics() {
        InsightRepository repository = mock(InsightRepository.class);
        LocalDate day = LocalDate.of(2026, 12, 1);
        when(repository.summary(day, day.plusDays(1), null)).thenReturn(List.of());
        when(repository.capacities(null)).thenReturn(List.of(
                new InsightRepository.ZoneCapacity("small", 1, 60)));
        assertEquals(List.of(), new InsightService(repository).overview(null, day, day.plusDays(1))
                .get("metrics"));
    }
}

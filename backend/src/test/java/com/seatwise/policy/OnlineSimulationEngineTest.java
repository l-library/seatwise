package com.seatwise.policy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

class OnlineSimulationEngineTest {

    private static final LocalDate FROM = LocalDate.of(2026, 12, 1);
    private static final LocalDate TO = FROM.plusDays(1);
    private static final OnlineSimulationEngine.ReplayPolicy BASELINE =
            new OnlineSimulationEngine.ReplayPolicy(30, 30, 240, 480);

    @Test
    void replaysAwayIntervalsAndReleasesEarlierWhenTimeoutShrinks() {
        LocalDateTime slot = FROM.atStartOfDay();
        SimulationHistoryRepository history = history(List.of(
                booking(1, "user-a", slot, slot.plusHours(1), "FINISHED", List.of(
                        event("STATE_IN_USE", slot, 1),
                        event("STATE_AWAY", slot.plusMinutes(20), 2),
                        event("STATE_IN_USE", slot.plusMinutes(35), 3),
                        event("STATE_FINISHED", slot.plusMinutes(60), 4)))));
        when(history.capacities()).thenReturn(List.of(capacity("zone-a", 1, 1440)));
        OnlineSimulationEngine.Run run = new OnlineSimulationEngine(history)
                .simulate(FROM, TO, BASELINE,
                        new OnlineSimulationEngine.ReplayPolicy(30, 10, 240, 480)).orElseThrow();

        assertFalse(run.directionOnly());
        assertEquals(1.0, run.coverage());
        assertEquals("booking-replay-v1", run.modelVersion());
        assertEquals(1, run.bookings());
        assertEquals(4, run.events());
        assertEquals(1, run.days());
        assertEquals(List.of("effective_utilization", "waste_seat_minutes",
                "missed_check_in_rate", "rejected_booking_rate"),
                run.results().stream().map(OnlineSimulationEngine.ResultRow::key).toList());
        assertRow(row(run, "effective_utilization"), "ratio", 0.03125, 0.013889, -0.017361);
        assertRow(row(run, "waste_seat_minutes"), "seat_minutes", 1395.0, 1420.0, 25.0);
        assertRow(row(run, "missed_check_in_rate"), "ratio", 0.0, 0.0, 0.0);
        assertRow(row(run, "rejected_booking_rate"), "ratio", 0.0, 0.0, 0.0);
    }

    @Test
    void graceLowerThanObservedCheckInDelayRejectsTheBooking() {
        LocalDateTime slot = FROM.atStartOfDay();
        SimulationHistoryRepository history = history(List.of(
                booking(1, "user-a", slot, slot.plusHours(1), "FINISHED", List.of(
                        event("STATE_IN_USE", slot.plusMinutes(15), 1),
                        event("STATE_FINISHED", slot.plusMinutes(60), 2)))));
        when(history.capacities()).thenReturn(List.of(capacity("zone-a", 1, 1440)));
        OnlineSimulationEngine.Run run = new OnlineSimulationEngine(history)
                .simulate(FROM, TO, BASELINE,
                        new OnlineSimulationEngine.ReplayPolicy(10, 30, 240, 480)).orElseThrow();

        assertRow(row(run, "effective_utilization"), "ratio", 0.03125, 0.0, -0.03125);
        assertRow(row(run, "missed_check_in_rate"), "ratio", 0.0, 1.0, 1.0);
    }

    @Test
    void graceHigherThanBaselineAcceptsLaterCheckInAndCountsUsage() {
        LocalDateTime slot = FROM.atStartOfDay();
        SimulationHistoryRepository history = history(List.of(
                booking(1, "user-a", slot, slot.plusHours(2), "FINISHED", List.of(
                        event("STATE_IN_USE", slot.plusMinutes(40), 1),
                        event("STATE_FINISHED", slot.plusMinutes(120), 2)))));
        when(history.capacities()).thenReturn(List.of(capacity("zone-a", 1, 1440)));
        OnlineSimulationEngine.Run run = new OnlineSimulationEngine(history)
                .simulate(FROM, TO, BASELINE,
                        new OnlineSimulationEngine.ReplayPolicy(45, 30, 240, 480)).orElseThrow();

        assertRow(row(run, "effective_utilization"), "ratio", 0.0, 0.055556, 0.055556);
        assertRow(row(run, "missed_check_in_rate"), "ratio", 1.0, 0.0, -1.0);
    }

    @Test
    void maxSingleLimitRejectsRecordedLongerBookings() {
        LocalDateTime slot = FROM.atStartOfDay();
        SimulationHistoryRepository history = history(List.of(
                booking(1, "user-a", slot, slot.plusHours(1), "FINISHED", List.of(
                        event("STATE_IN_USE", slot, 1),
                        event("STATE_FINISHED", slot.plusMinutes(60), 2)))));
        when(history.capacities()).thenReturn(List.of(capacity("zone-a", 1, 1440)));
        OnlineSimulationEngine.Run run = new OnlineSimulationEngine(history)
                .simulate(FROM, TO, new OnlineSimulationEngine.ReplayPolicy(30, 30, 60, 480),
                        new OnlineSimulationEngine.ReplayPolicy(30, 30, 30, 480)).orElseThrow();

        assertRow(row(run, "effective_utilization"), "ratio", 0.041667, 0.0, -0.041667);
        assertRow(row(run, "rejected_booking_rate"), "ratio", 0.0, 1.0, 1.0);
        assertRow(row(run, "missed_check_in_rate"), "ratio", 0.0, 0.0, 0.0);
    }

    @Test
    void maxDailyLimitUsesAsiaShanghaiBusinessDaysAcrossUtcMidnight() {
        LocalDateTime first = LocalDateTime.of(2026, 12, 1, 15, 30);
        SimulationHistoryRepository history = history(List.of(
                booking(1, "user-a", first, first.plusMinutes(60), "FINISHED", List.of(
                        event("STATE_IN_USE", first, 1),
                        event("STATE_FINISHED", first.plusMinutes(60), 2))),
                booking(2, "user-a", first.plusMinutes(60), first.plusMinutes(90), "FINISHED",
                        List.of(event("STATE_IN_USE", first.plusMinutes(60), 3),
                                event("STATE_FINISHED", first.plusMinutes(90), 4))),
                booking(3, "user-a", first.plusMinutes(90), first.plusMinutes(120), "FINISHED",
                        List.of(event("STATE_IN_USE", first.plusMinutes(90), 5),
                                event("STATE_FINISHED", first.plusMinutes(120), 6)))));
        when(history.capacities()).thenReturn(List.of(capacity("zone-a", 1, 1440)));
        OnlineSimulationEngine.Run run = new OnlineSimulationEngine(history)
                .simulate(FROM, TO, new OnlineSimulationEngine.ReplayPolicy(30, 30, 240, 120),
                        new OnlineSimulationEngine.ReplayPolicy(30, 30, 240, 60)).orElseThrow();

        assertRow(row(run, "rejected_booking_rate"), "ratio", 0.0, 0.333333, 0.333333);
        assertRow(row(run, "effective_utilization"), "ratio", 0.083333, 0.0625, -0.020833);
    }

    @Test
    void noShowRecordsMissedCheckInWithoutInventingOccupiedMinutes() {
        LocalDateTime slot = FROM.atStartOfDay();
        SimulationHistoryRepository history = history(List.of(
                booking(1, "user-a", slot, slot.plusHours(1), "NO_SHOW", List.of(
                        event("STATE_NO_SHOW", slot.plusMinutes(30), 1)))));
        when(history.capacities()).thenReturn(List.of(capacity("zone-a", 1, 1440)));
        OnlineSimulationEngine.Run run = new OnlineSimulationEngine(history)
                .simulate(FROM, TO, BASELINE, BASELINE).orElseThrow();

        assertRow(row(run, "effective_utilization"), "ratio", 0.0, 0.0, 0.0);
        assertRow(row(run, "waste_seat_minutes"), "seat_minutes", 1440.0, 1440.0, 0.0);
        assertRow(row(run, "missed_check_in_rate"), "ratio", 1.0, 1.0, 0.0);
    }

    @Test
    void emptyHistoryReturnsEmptyInsteadOfSyntheticMetrics() {
        SimulationHistoryRepository history = history(List.of());
        assertTrue(new OnlineSimulationEngine(history)
                .simulate(FROM, TO, BASELINE, BASELINE).isEmpty());
    }

    private static SimulationHistoryRepository history(
            List<SimulationHistoryRepository.Booking> bookings) {
        SimulationHistoryRepository history = mock(SimulationHistoryRepository.class);
        when(history.between(FROM, TO)).thenReturn(bookings);
        return history;
    }

    private static SimulationHistoryRepository.Booking booking(long id, String userRef,
            LocalDateTime start, LocalDateTime end, String state,
            List<SimulationHistoryRepository.Event> events) {
        return new SimulationHistoryRepository.Booking(id, userRef, "zone-a", start, end, state,
                state.equals("FINISHED") ? "CHECK_OUT" : "NO_SHOW", start.minusHours(1), events);
    }

    private static SimulationHistoryRepository.Event event(String name, LocalDateTime at, long id) {
        return new SimulationHistoryRepository.Event(name, at, id);
    }

    private static SimulationHistoryRepository.ZoneCapacity capacity(String zoneId, int seats,
            int openMinutes) {
        return new SimulationHistoryRepository.ZoneCapacity(zoneId, seats, openMinutes);
    }

    private static OnlineSimulationEngine.ResultRow row(OnlineSimulationEngine.Run run,
            String key) {
        return run.results().stream().filter(row -> row.key().equals(key)).findFirst().orElseThrow();
    }

    private static void assertRow(OnlineSimulationEngine.ResultRow row, String unit,
            double baseline, double candidate, double delta) {
        assertEquals(unit, row.unit(), row.key());
        assertEquals(baseline, row.baseline(), 1e-9, row.key());
        assertEquals(candidate, row.candidate(), 1e-9, row.key());
        assertEquals(delta, row.delta(), 1e-9, row.key());
    }
}

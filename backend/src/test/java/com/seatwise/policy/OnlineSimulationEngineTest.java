package com.seatwise.policy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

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

    @Test
    void sixRecordedBookingsMatchHandCalculatedSeatMinutes() {
        OnlineSimulationEngine.Run run = replay(handCalculatedDay(), BASELINE);

        assertEquals(6, run.bookings());
        assertEquals(15, run.events());
        assertEquals(1.0, run.coverage());
        assertMinutes(run, 230, 230);
        assertRow(row(run, "missed_check_in_rate"), "ratio", 0.166667, 0.166667, 0.0);
        assertRow(row(run, "rejected_booking_rate"), "ratio", 0.0, 0.0, 0.0);
    }

    @ParameterizedTest(name = "{0}={1}: used={2}, missed={3}, rejected={4}")
    @CsvSource({
        "grace, 5, 185, 0.333333, 0",
        "grace, 10, 185, 0.333333, 0",
        "grace, 15, 185, 0.333333, 0",
        "grace, 16, 230, 0.166667, 0",
        "grace, 30, 230, 0.166667, 0",
        "grace, 60, 230, 0.166667, 0",
        "away, 5, 205, 0.166667, 0",
        "away, 10, 205, 0.166667, 0",
        "away, 15, 205, 0.166667, 0",
        "away, 16, 230, 0.166667, 0",
        "away, 30, 230, 0.166667, 0",
        "away, 31, 240, 0.166667, 0",
        "away, 60, 240, 0.166667, 0",
        "single, 30, 0, 0, 1",
        "single, 60, 170, 0.2, 0.166667",
        "single, 120, 230, 0.166667, 0",
        "single, 240, 230, 0.166667, 0"
    })
    void parameterSensitivityMatchesFixedHistoryWithoutInventingRefill(String parameter,
            int value, int used, double missed, double rejected) {
        OnlineSimulationEngine.ReplayPolicy candidate = switch (parameter) {
            case "grace" -> new OnlineSimulationEngine.ReplayPolicy(value, 30, 240, 480);
            case "away" -> new OnlineSimulationEngine.ReplayPolicy(30, value, 240, 480);
            case "single" -> new OnlineSimulationEngine.ReplayPolicy(30, 30, value, 480);
            default -> throw new IllegalArgumentException(parameter);
        };
        OnlineSimulationEngine.Run run = replay(handCalculatedDay(), candidate);

        assertMinutes(run, 230, used);
        assertEquals(missed, row(run, "missed_check_in_rate").candidate(), 1e-9);
        assertEquals(rejected, row(run, "rejected_booking_rate").candidate(), 1e-9);
    }

    @ParameterizedTest(name = "daily={0}: used={1}, rejected={2}")
    @CsvSource({"60, 60, 0.666667", "120, 30, 0.666667", "180, 90, 0.333333",
        "240, 150, 0", "480, 150, 0"})
    void dailyLimitUsesReservedDurationAndCanChangeWhichLaterBookingsFit(int limit,
            int used, double rejected) {
        LocalDateTime slot = FROM.atStartOfDay();
        List<SimulationHistoryRepository.Booking> bookings = List.of(
                booking(1, "repeat-reader", slot, slot.plusMinutes(120), "FINISHED", List.of(
                        event("STATE_IN_USE", slot, 1),
                        event("STATE_FINISHED", slot.plusMinutes(30), 2))),
                booking(2, "repeat-reader", slot.plusMinutes(120), slot.plusMinutes(180),
                        "FINISHED", List.of(event("STATE_IN_USE", slot.plusMinutes(120), 3),
                                event("STATE_FINISHED", slot.plusMinutes(180), 4))),
                new SimulationHistoryRepository.Booking(3, "repeat-reader", "zone-a", slot.plusMinutes(180),
                        slot.plusMinutes(240), "FINISHED", "CHECK_OUT", slot.plusMinutes(180),
                        List.of(event("STATE_IN_USE", slot.plusMinutes(180), 5),
                                event("STATE_FINISHED", slot.plusMinutes(240), 6))));
        OnlineSimulationEngine.Run run = replay(bookings,
                new OnlineSimulationEngine.ReplayPolicy(30, 30, 240, limit));

        assertMinutes(run, 150, used);
        assertEquals(rejected, row(run, "rejected_booking_rate").candidate(), 1e-9);
        assertRow(row(run, "missed_check_in_rate"), "ratio", 0.0, 0.0, 0.0);
    }

    @ParameterizedTest(name = "20-minute late arrivals={0}/6")
    @CsvSource({"0, 360, 360", "1, 340, 300", "3, 300, 180", "6, 240, 0"})
    void graceTradeoffDependsOnAssumedLateArrivalShare(int late, int baselineUsed,
            int candidateUsed) {
        List<SimulationHistoryRepository.Booking> bookings = new ArrayList<>();
        for (int index = 0; index < 6; index++) {
            LocalDateTime slot = FROM.atStartOfDay().plusHours(index);
            bookings.add(booking(index + 1, "arrival-reader-" + index, slot, slot.plusHours(1),
                    "FINISHED", List.of(
                            event("STATE_IN_USE", slot.plusMinutes(index < late ? 20 : 0), index * 2L),
                            event("STATE_FINISHED", slot.plusHours(1), index * 2L + 1))));
        }
        OnlineSimulationEngine.Run run = replay(bookings,
                new OnlineSimulationEngine.ReplayPolicy(10, 30, 240, 480));

        assertMinutes(run, baselineUsed, candidateUsed);
        assertEquals(late / 6.0, row(run, "missed_check_in_rate").candidate(), 5e-7);
        assertRow(row(run, "rejected_booking_rate"), "ratio", 0.0, 0.0, 0.0);
    }

    @Test
    void settledNoShowStillConsumesReplayDailyQuota() {
        LocalDateTime slot = FROM.atStartOfDay();
        List<SimulationHistoryRepository.Booking> bookings = List.of(
                booking(1, "returning-reader", slot, slot.plusHours(1), "NO_SHOW",
                        List.of(event("STATE_NO_SHOW", slot.plusMinutes(30), 1))),
                new SimulationHistoryRepository.Booking(2, "returning-reader", "zone-a", slot.plusHours(1),
                        slot.plusHours(2), "FINISHED", "CHECK_OUT", slot.plusHours(1), List.of(
                                event("STATE_IN_USE", slot.plusHours(1), 2),
                                event("STATE_FINISHED", slot.plusHours(2), 3))));
        OnlineSimulationEngine.Run run = replay(bookings,
                new OnlineSimulationEngine.ReplayPolicy(30, 30, 240, 60));

        assertMinutes(run, 60, 0);
        assertRow(row(run, "missed_check_in_rate"), "ratio", 0.5, 1.0, 0.5);
        assertRow(row(run, "rejected_booking_rate"), "ratio", 0.0, 0.5, 0.5);
    }

    @Test
    void inputOrderingDoesNotChangeTheIdentityReplayOrMutateRecordedEvents() {
        List<SimulationHistoryRepository.Booking> original = handCalculatedDay();
        List<SimulationHistoryRepository.Booking> reversed = new ArrayList<>();
        for (SimulationHistoryRepository.Booking booking : original) {
            List<SimulationHistoryRepository.Event> events = new ArrayList<>(booking.events());
            Collections.reverse(events);
            reversed.add(new SimulationHistoryRepository.Booking(booking.id(), booking.userRef(),
                    booking.zoneId(), booking.slotStart(), booking.slotEnd(), booking.state(),
                    booking.settleReason(), booking.createdAt(), events));
        }
        Collections.reverse(reversed);
        List<List<SimulationHistoryRepository.Event>> before = reversed.stream()
                .map(booking -> List.copyOf(booking.events())).toList();

        assertEquals(replay(original, BASELINE).results(), replay(reversed, BASELINE).results());
        assertEquals(before, reversed.stream().map(SimulationHistoryRepository.Booking::events).toList());
    }

    @Test
    void coverageCountsBookingDatesEvenWhenAllStateEventsAreMissing() {
        LocalDateTime slot = FROM.atStartOfDay();
        OnlineSimulationEngine.Run run = replay(List.of(
                booking(1, "missing-events-reader", slot, slot.plusHours(1), "FINISHED", List.of())), BASELINE);

        assertEquals(1.0, run.coverage());
        assertEquals(0, run.events());
        assertMinutes(run, 0, 0);
        assertRow(row(run, "missed_check_in_rate"), "ratio", 1.0, 1.0, 0.0);
    }

    @Test
    void missingFinishEventExtrapolatesInUseUntilTheRecordedSlotEnd() {
        LocalDateTime slot = FROM.atStartOfDay();
        OnlineSimulationEngine.Run run = replay(List.of(
                booking(1, "unfinished-reader", slot, slot.plusHours(1), "IN_USE",
                        List.of(event("STATE_IN_USE", slot, 1)))), BASELINE);

        assertMinutes(run, 60, 60);
        assertEquals(1, run.events());
    }

    @Test
    void utcWindowClipsRecordedUsageAtItsExclusiveEnd() {
        LocalDateTime slot = TO.atStartOfDay().minusMinutes(30);
        SimulationHistoryRepository history = history(List.of(
                booking(1, "cross-window-reader", slot, slot.plusHours(1), "FINISHED", List.of(
                        event("STATE_IN_USE", slot, 1),
                        event("STATE_FINISHED", slot.plusHours(1), 2)))));
        when(history.capacities()).thenReturn(List.of(capacity("zone-a", 1, 1439)));
        OnlineSimulationEngine.Run run = new OnlineSimulationEngine(history)
                .simulate(FROM, TO, BASELINE, BASELINE).orElseThrow();

        assertRow(row(run, "effective_utilization"), "ratio", 0.020848, 0.020848, 0.0);
        assertRow(row(run, "waste_seat_minutes"), "seat_minutes", 1409.0, 1409.0, 0.0);
    }

    private static OnlineSimulationEngine.Run replay(List<SimulationHistoryRepository.Booking> bookings,
            OnlineSimulationEngine.ReplayPolicy candidate) {
        SimulationHistoryRepository history = history(bookings);
        when(history.capacities()).thenReturn(List.of(capacity("zone-a", 1, 600)));
        return new OnlineSimulationEngine(history).simulate(FROM, TO, BASELINE, candidate).orElseThrow();
    }

    private static void assertMinutes(OnlineSimulationEngine.Run run, int baseline, int candidate) {
        OnlineSimulationEngine.ResultRow utilization = row(run, "effective_utilization");
        assertEquals(baseline / 600.0, utilization.baseline(), 5e-7);
        assertEquals(candidate / 600.0, utilization.candidate(), 5e-7);
        assertEquals((candidate - baseline) / 600.0, utilization.delta(), 1e-6);
        assertRow(row(run, "waste_seat_minutes"), "seat_minutes", 600 - baseline,
                600 - candidate, baseline - candidate);
    }

    private static List<SimulationHistoryRepository.Booking> handCalculatedDay() {
        LocalDateTime slot = FROM.atStartOfDay();
        return List.of(
                booking(1, "on-time-reader", slot, slot.plusHours(1), "FINISHED", List.of(
                        event("STATE_IN_USE", slot, 1), event("STATE_FINISHED", slot.plusHours(1), 2))),
                booking(2, "late-reader", slot.plusHours(1), slot.plusHours(2), "FINISHED", List.of(
                        event("STATE_IN_USE", slot.plusMinutes(75), 3),
                        event("STATE_FINISHED", slot.plusHours(2), 4))),
                booking(3, "short-away-reader", slot.plusHours(2), slot.plusHours(3), "FINISHED", List.of(
                        event("STATE_IN_USE", slot.plusHours(2), 5),
                        event("STATE_AWAY", slot.plusMinutes(140), 6),
                        event("STATE_IN_USE", slot.plusMinutes(155), 7),
                        event("STATE_FINISHED", slot.plusHours(3), 8))),
                booking(4, "no-show-reader", slot.plusHours(3), slot.plusHours(4), "NO_SHOW", List.of(
                        event("STATE_NO_SHOW", slot.plusMinutes(210), 9))),
                booking(5, "early-release-reader", slot.plusHours(4), slot.plusHours(6), "FINISHED", List.of(
                        event("STATE_IN_USE", slot.plusHours(4), 10),
                        event("STATE_FINISHED", slot.plusHours(5), 11))),
                booking(6, "long-away-reader", slot.plusHours(6), slot.plusHours(7), "FINISHED", List.of(
                        event("STATE_IN_USE", slot.plusHours(6), 12),
                        event("STATE_AWAY", slot.plusMinutes(380), 13),
                        event("STATE_IN_USE", slot.plusMinutes(410), 14),
                        event("STATE_FINISHED", slot.plusHours(7), 15))));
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
        String reason = switch (state) {
            case "FINISHED" -> "CHECK_OUT";
            case "NO_SHOW" -> "NO_SHOW";
            default -> null;
        };
        return new SimulationHistoryRepository.Booking(id, userRef, "zone-a", start, end, state,
                reason, start.minusHours(1), events);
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

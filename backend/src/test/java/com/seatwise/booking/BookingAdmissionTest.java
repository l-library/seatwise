package com.seatwise.booking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:booking-admission;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000"
})
@ActiveProfiles("test")
@Import(BookingAdmissionTest.ClockConfig.class)
class BookingAdmissionTest {

    @Autowired
    private BookingEngineService bookingEngineService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private Clock clock;

    @Autowired
    private SeatCodeVerifier seatCodeVerifier;

    private long seatId;

    @BeforeEach
    void resetDatabase() {
        jdbcTemplate.update("DELETE FROM idempotency");
        jdbcTemplate.update("DELETE FROM booking_event");
        jdbcTemplate.update("DELETE FROM credit_ledger");
        jdbcTemplate.update("DELETE FROM waiting_list_entry");
        jdbcTemplate.update("DELETE FROM booking");
        jdbcTemplate.update("DELETE FROM seat");
        jdbcTemplate.update("DELETE FROM zone");
        jdbcTemplate.update(
                "INSERT INTO zone (id, name, open_from, open_to) VALUES ('east', 'East', '08:00', '22:00')");
        jdbcTemplate.update(
                "INSERT INTO seat (zone_id, label, status) VALUES ('east', 'E-01', 'ACTIVE')");
        seatId = jdbcTemplate.queryForObject("SELECT id FROM seat WHERE label = 'E-01'", Long.class);
        setNow("2026-06-01T02:00:00Z");
    }

    @Test
    void missingSlotStartIsRejectedWithoutWrites() {
        BookingEngineException exception = assertThrows(
                BookingEngineException.class,
                () -> bookingEngineService.create(
                        "user-1", seatId, null, 60, UUID.randomUUID().toString()));

        assertEquals("VALIDATION_FAILED", exception.code());
        assertNoBookingWrites();
    }

    @Test
    void yesterdaySlotIsRejectedAsExpiredAndWritesNothing() {
        setNow("2026-06-01T02:00:00Z");

        BookingEngineException exception = assertThrows(
                BookingEngineException.class,
                () -> bookingEngineService.create(
                        "user-1",
                        seatId,
                        OffsetDateTime.parse("2026-05-31T02:00:00Z"),
                        60,
                        UUID.randomUUID().toString()));

        assertViolation("SLOT_EXPIRED", exception);
        assertNoBookingWrites();
    }

    @Test
    void slotThatAlreadyStartedIsRejectedAsExpiredWithoutWrites() {
        setNow("2026-06-01T02:10:00Z");

        BookingEngineException exception = assertThrows(
                BookingEngineException.class,
                () -> bookingEngineService.create(
                        "user-1",
                        seatId,
                        OffsetDateTime.parse("2026-06-01T02:00:00Z"),
                        60,
                        UUID.randomUUID().toString()));

        assertViolation("SLOT_EXPIRED", exception);
        assertNoBookingWrites();
    }

    @Test
    void slotStartingExactlyAtNowIsAccepted() {
        setNow("2026-06-01T02:00:00Z");

        BookingEngineService.BookingRecord booking = bookingEngineService.create(
                "user-1",
                seatId,
                OffsetDateTime.parse("2026-06-01T02:00:00Z"),
                60,
                UUID.randomUUID().toString());

        assertEquals(LocalDateTime.parse("2026-06-01T02:00:00"), booking.slotStart());
        assertEquals(1, countBookings());
    }

    @Test
    void checkInAtTheDeadlineIsRejectedLikeTheTimeoutWorker() {
        setNow("2026-06-01T02:00:00Z");
        BookingEngineService.BookingRecord booking = bookingEngineService.create(
                "user-1",
                seatId,
                OffsetDateTime.parse("2026-06-01T02:00:00Z"),
                60,
                UUID.randomUUID().toString());
        String seatCode = seatCodeVerifier.issue(
                booking.id(), booking.seatId(), Instant.parse("2026-06-01T03:00:00Z"));

        setNow("2026-06-01T02:15:00Z");
        BookingEngineException exception = assertThrows(
                BookingEngineException.class,
                () -> bookingEngineService.checkIn(
                        booking.id(), "user-1", seatCode, UUID.randomUUID().toString()));

        assertEquals("BOOKING_STATE_CONFLICT", exception.code());
        assertEquals(
                "PENDING_CHECKIN",
                jdbcTemplate.queryForObject(
                        "SELECT state FROM booking WHERE id = ?", String.class, booking.id()));
    }

    @Test
    void fourAmShanghaiSlotIsRejectedAsClosed() {
        setNow("2026-06-01T00:00:00Z");

        BookingEngineException exception = assertThrows(
                BookingEngineException.class,
                () -> bookingEngineService.create(
                        "user-1",
                        seatId,
                        OffsetDateTime.parse("2026-06-01T20:00:00Z"),
                        60,
                        UUID.randomUUID().toString()));

        assertViolation("ZONE_CLOSED", exception);
        assertNoBookingWrites();
    }

    @Test
    void openingAndClosingBoundariesAreInclusive() {
        setNow("2026-05-31T23:50:00Z");

        BookingEngineService.BookingRecord opening = bookingEngineService.create(
                "user-1",
                seatId,
                OffsetDateTime.parse("2026-06-01T08:00:00+08:00"),
                60,
                UUID.randomUUID().toString());
        BookingEngineService.BookingRecord closing = bookingEngineService.create(
                "user-2",
                seatId,
                OffsetDateTime.parse("2026-06-01T13:00:00Z"),
                60,
                UUID.randomUUID().toString());

        assertEquals(LocalDateTime.parse("2026-06-01T00:00:00"), opening.slotStart());
        assertEquals(LocalDateTime.parse("2026-06-01T14:00:00"), closing.slotEnd());

        BookingEngineException exception = assertThrows(
                BookingEngineException.class,
                () -> bookingEngineService.create(
                        "user-3",
                        seatId,
                        OffsetDateTime.parse("2026-06-01T13:30:00Z"),
                        60,
                        UUID.randomUUID().toString()));
        assertViolation("ZONE_CLOSED", exception);
        assertEquals(2, countBookings());
    }

    @Test
    void freshBookingIsNotPenalizedBeforeItsCheckInDeadline() {
        setNow("2026-06-01T01:00:00Z");
        String idempotencyKey = UUID.randomUUID().toString();
        BookingEngineService.BookingRecord booking = bookingEngineService.create(
                "user-1",
                seatId,
                OffsetDateTime.parse("2026-06-01T02:00:00Z"),
                60,
                idempotencyKey);

        assertEquals(0, bookingEngineService.releaseExpiredBookings(200, clock.instant()));
        assertEquals(
                "PENDING_CHECKIN",
                jdbcTemplate.queryForObject(
                        "SELECT state FROM booking WHERE id = ?", String.class, booking.id()));
        assertEquals(0, creditDelta());

        assertEquals(
                1,
                bookingEngineService.releaseExpiredBookings(
                        200, Instant.parse("2026-06-01T02:15:00Z")));
        assertEquals(
                "NO_SHOW",
                jdbcTemplate.queryForObject(
                        "SELECT state FROM booking WHERE id = ?", String.class, booking.id()));
        assertEquals(-5, creditDelta());

        setNow("2026-06-01T02:20:00Z");
        BookingEngineService.BookingRecord replay = bookingEngineService.create(
                "user-1",
                seatId,
                OffsetDateTime.parse("2026-06-01T02:00:00Z"),
                60,
                idempotencyKey);
        assertEquals(booking.id(), replay.id());
        assertEquals(1, countBookings());
    }

    @Test
    void dailyMinutesSplitsOvernightBookingAtShanghaiMidnight() {
        jdbcTemplate.update(
                """
                INSERT INTO booking
                    (user_id, seat_id, slot_start, slot_end, state, policy_version,
                     grace_period_minutes, check_in_deadline)
                VALUES (?, ?, ?, ?, 'FINISHED', 1, 15, ?)
                """,
                "daily-user",
                seatId,
                LocalDateTime.parse("2026-05-31T15:00:00"),
                LocalDateTime.parse("2026-05-31T17:00:00"),
                LocalDateTime.parse("2026-05-31T15:15:00"));

        assertEquals(60, bookingEngineService.dailyMinutes(
                "daily-user", LocalDateTime.parse("2026-05-31T15:00:00")));
        assertEquals(60, bookingEngineService.dailyMinutes(
                "daily-user", LocalDateTime.parse("2026-05-31T16:30:00")));
    }

    @Test
    void suggestedSlotsUseShanghaiBusinessDayAndNeverSuggestPastSlots() {
        setNow("2026-06-01T02:00:00Z");
        jdbcTemplate.update(
                "INSERT INTO seat (zone_id, label, status) VALUES ('east', 'E-02', 'ACTIVE')");
        jdbcTemplate.update(
                "INSERT INTO seat (zone_id, label, status) VALUES ('east', 'E-03', 'ACTIVE')");
        jdbcTemplate.update(
                "INSERT INTO seat (zone_id, label, status) VALUES ('east', 'E-04', 'ACTIVE')");
        List<Long> seats = jdbcTemplate.queryForList("SELECT id FROM seat ORDER BY id", Long.class);
        for (int index = 0; index < seats.size(); index++) {
            jdbcTemplate.update(
                    """
                    INSERT INTO booking
                        (user_id, seat_id, slot_start, slot_end, state, policy_version,
                         grace_period_minutes, check_in_deadline)
                    VALUES (?, ?, ?, ?, 'PENDING_CHECKIN', 1, 15, ?)
                    """,
                    "filler-" + index,
                    seats.get(index),
                    LocalDateTime.parse("2026-06-01T02:00:00"),
                    LocalDateTime.parse("2026-06-01T03:00:00"),
                    LocalDateTime.parse("2026-06-01T02:15:00"));
        }

        BookingEngineException exception = assertThrows(
                BookingEngineException.class,
                () -> bookingEngineService.create(
                        "requester",
                        seatId,
                        OffsetDateTime.parse("2026-06-01T16:00:00+14:00"),
                        60,
                        UUID.randomUUID().toString()));

        assertViolation("QUOTA_FULL", exception);
        @SuppressWarnings("unchecked")
        List<Map<String, String>> suggestions =
                (List<Map<String, String>>) exception.extras().get("suggested_slots");
        assertFalse(suggestions.isEmpty());
        assertEquals("2026-06-01T03:00Z", suggestions.get(0).get("start"));
        for (Map<String, String> suggestion : suggestions) {
            OffsetDateTime start = OffsetDateTime.parse(suggestion.get("start"));
            OffsetDateTime end = OffsetDateTime.parse(suggestion.get("end"));
            assertFalse(start.toInstant().isBefore(clock.instant()));
            assertTrue(start.atZoneSameInstant(ZoneId.of("Asia/Shanghai")).toLocalTime()
                    .compareTo(java.time.LocalTime.parse("08:00")) >= 0);
            assertFalse(end.atZoneSameInstant(ZoneId.of("Asia/Shanghai")).toLocalTime()
                    .isAfter(java.time.LocalTime.parse("22:00")));
        }
    }

    @Test
    void suggestedSlotsSkipCandidatesThatWouldStillBeOverQuota() {
        setNow("2026-06-01T00:30:00Z");
        jdbcTemplate.update(
                "INSERT INTO seat (zone_id, label, status) VALUES ('east', 'E-02', 'ACTIVE')");
        jdbcTemplate.update(
                "INSERT INTO seat (zone_id, label, status) VALUES ('east', 'E-03', 'ACTIVE')");
        jdbcTemplate.update(
                "INSERT INTO seat (zone_id, label, status) VALUES ('east', 'E-04', 'ACTIVE')");
        List<Long> seats = jdbcTemplate.queryForList("SELECT id FROM seat ORDER BY id", Long.class);
        insertPendingBooking("a-1", seats.get(0), "2026-06-01T01:00:00", "2026-06-01T02:00:00");
        insertPendingBooking("a-2", seats.get(0), "2026-06-01T03:00:00", "2026-06-01T04:00:00");
        insertPendingBooking("b-1", seats.get(1), "2026-06-01T01:30:00", "2026-06-01T03:30:00");
        insertPendingBooking("c-1", seats.get(2), "2026-06-01T01:30:00", "2026-06-01T03:30:00");

        BookingEngineException exception = assertThrows(
                BookingEngineException.class,
                () -> bookingEngineService.create(
                        "requester",
                        seatId,
                        OffsetDateTime.parse("2026-06-01T01:00:00Z"),
                        180,
                        UUID.randomUUID().toString()));

        assertViolation("QUOTA_FULL", exception);
        @SuppressWarnings("unchecked")
        List<Map<String, String>> suggestions =
                (List<Map<String, String>>) exception.extras().get("suggested_slots");
        assertFalse(suggestions.isEmpty());
        assertEquals("2026-06-01T02:00Z", suggestions.get(0).get("start"));
    }

    @Test
    void dailyAdmissionCountsHistoricalCrossMidnightBookingOnEachShanghaiDay() {
        setNow("2026-06-01T01:00:00Z");
        insertFinishedBooking(
                "daily-user",
                "2026-05-31T15:00:00",
                "2026-05-31T17:00:00");

        BookingEngineService.BookingRecord booking = bookingEngineService.create(
                "daily-user",
                seatId,
                OffsetDateTime.parse("2026-06-01T02:00:00Z"),
                120,
                UUID.randomUUID().toString());

        assertEquals(LocalDateTime.parse("2026-06-01T04:00:00"), booking.slotEnd());
        assertEquals(2, countBookings());
    }

    @Test
    void dailyAdmissionRejectsWhenHistoricalCrossMidnightBookingFillsTheFollowingShanghaiDay() {
        setNow("2026-06-01T01:00:00Z");
        insertFinishedBooking(
                "daily-user",
                "2026-05-31T15:00:00",
                "2026-05-31T17:00:00");
        insertFinishedBooking(
                "daily-user",
                "2026-06-01T01:00:00",
                "2026-06-01T06:30:00");
        insertFinishedBooking(
                "daily-user",
                "2026-06-01T07:00:00",
                "2026-06-01T08:00:00");

        BookingEngineException exception = assertThrows(
                BookingEngineException.class,
                () -> bookingEngineService.create(
                        "daily-user",
                        seatId,
                        OffsetDateTime.parse("2026-06-01T09:00:00Z"),
                        60,
                        UUID.randomUUID().toString()));

        assertViolation("DAILY_LIMIT_EXCEEDED", exception);
        assertEquals(3, countBookings());
        assertEquals(
                0,
                jdbcTemplate.queryForObject("SELECT COUNT(*) FROM idempotency", Integer.class));
        assertEquals(0, creditDelta());
    }

    private void insertPendingBooking(String userId, long seatId, String slotStart, String slotEnd) {
        jdbcTemplate.update(
                """
                INSERT INTO booking
                    (user_id, seat_id, slot_start, slot_end, state, policy_version,
                     grace_period_minutes, check_in_deadline)
                VALUES (?, ?, ?, ?, 'PENDING_CHECKIN', 1, 15, ?)
                """,
                userId,
                seatId,
                LocalDateTime.parse(slotStart),
                LocalDateTime.parse(slotEnd),
                LocalDateTime.parse(slotStart).plusMinutes(15));
    }

    private void insertFinishedBooking(String userId, String slotStart, String slotEnd) {
        jdbcTemplate.update(
                """
                INSERT INTO booking
                    (user_id, seat_id, slot_start, slot_end, state, policy_version,
                     grace_period_minutes, check_in_deadline)
                VALUES (?, ?, ?, ?, 'FINISHED', 1, 15, ?)
                """,
                userId,
                seatId,
                LocalDateTime.parse(slotStart),
                LocalDateTime.parse(slotEnd),
                LocalDateTime.parse(slotStart).plusMinutes(15));
    }

    private void setNow(String instant) {
        ((MutableClock) clock).setInstant(Instant.parse(instant));
    }

    private static void assertViolation(String expectedCode, BookingEngineException exception) {
        assertEquals("RULE_VIOLATION", exception.code());
        @SuppressWarnings("unchecked")
        List<Map<String, String>> violations =
                (List<Map<String, String>>) exception.extras().get("violations");
        assertEquals(expectedCode, violations.get(0).get("code"));
    }

    private void assertNoBookingWrites() {
        assertEquals(0, countBookings());
        assertEquals(
                0,
                jdbcTemplate.queryForObject("SELECT COUNT(*) FROM idempotency", Integer.class));
        assertEquals(
                0,
                jdbcTemplate.queryForObject("SELECT COUNT(*) FROM credit_ledger", Integer.class));
    }

    private int countBookings() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM booking", Integer.class);
    }

    private int creditDelta() {
        return jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(delta), 0) FROM credit_ledger", Integer.class);
    }

    @TestConfiguration
    static class ClockConfig {

        @Bean
        Clock clock() {
            return new MutableClock(Instant.parse("2026-06-01T02:00:00Z"));
        }
    }

    static final class MutableClock extends Clock {

        private volatile Instant instant;

        MutableClock(Instant instant) {
            this.instant = instant;
        }

        void setInstant(Instant instant) {
            this.instant = instant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}

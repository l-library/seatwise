package com.seatwise.booking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest
@ActiveProfiles("test")
class BookingConcurrencyTest {

    @Autowired
    private BookingEngineService bookingEngineService;

    @Autowired
    private SeatCodeVerifier seatCodeVerifier;

    @Autowired
    private WaitlistService waitlistService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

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
        jdbcTemplate.update(
                "INSERT INTO seat (zone_id, label, status) VALUES ('east', 'E-02', 'ACTIVE')");
        jdbcTemplate.update(
                "INSERT INTO seat (zone_id, label, status) VALUES ('east', 'E-03', 'ACTIVE')");
        jdbcTemplate.update(
                "INSERT INTO seat (zone_id, label, status) VALUES ('east', 'E-04', 'ACTIVE')");
        seatId = jdbcTemplate.queryForObject(
                "SELECT id FROM seat WHERE label = 'E-01'",
                Long.class);
    }

    @Test
    void oneHundredConcurrentUsersCannotBookTheSameLastSeat() throws Exception {
        OffsetDateTime start = alignedStart(2);
        CountDownLatch ready = new CountDownLatch(100);
        CountDownLatch begin = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(100);
        List<Future<Boolean>> attempts = new ArrayList<>();
        try {
            for (int index = 0; index < 100; index++) {
                String user = "user-" + index;
                attempts.add(executor.submit(() -> {
                    ready.countDown();
                    begin.await();
                    try {
                        bookingEngineService.create(user, seatId, start, 60, UUID.randomUUID().toString());
                        return true;
                    } catch (BookingEngineException exception) {
                        if ("SEAT_TAKEN".equals(exception.code())) {
                            return false;
                        }
                        throw exception;
                    }
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            begin.countDown();
            int successes = 0;
            for (Future<Boolean> attempt : attempts) {
                if (attempt.get(30, TimeUnit.SECONDS)) {
                    successes++;
                }
            }
            assertEquals(1, successes);
            assertEquals(1, countBookings());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void retriesWithTheSameIdempotencyKeyReturnTheOriginalBooking() {
        OffsetDateTime start = alignedStart(2);
        String key = UUID.randomUUID().toString();

        BookingEngineService.BookingRecord first =
                bookingEngineService.create("user-1", seatId, start, 60, key);
        BookingEngineService.BookingRecord replay =
                bookingEngineService.create("user-1", seatId, start, 60, key);

        assertEquals(first.id(), replay.id());
        assertEquals(1, countBookings());
    }

    @Test
    void idempotencyKeyCannotBeReusedForAnotherOperation() {
        OffsetDateTime start = alignedStart(2);
        String key = UUID.randomUUID().toString();
        BookingEngineService.BookingRecord booking =
                bookingEngineService.create("user-1", seatId, start, 60, key);
        String seatCode = seatCodeVerifier.issue(
                booking.id(),
                booking.seatId(),
                Instant.now().plusSeconds(300));

        BookingEngineException exception = assertThrows(
                BookingEngineException.class,
                () -> bookingEngineService.checkIn(booking.id(), "user-1", seatCode, key));

        assertEquals("VALIDATION_FAILED", exception.code());
        assertEquals(BookingState.PENDING_CHECKIN, bookingState(booking.id()));
    }

    @Test
    void oneUserCannotCreateConcurrentActiveBookingsForDifferentSeats() throws Exception {
        OffsetDateTime start = alignedStart(2);
        long secondSeatId = jdbcTemplate.queryForObject(
                "SELECT id FROM seat WHERE label = 'E-02'",
                Long.class);
        CountDownLatch begin = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<String> first = executor.submit(() -> tryCreateForUser(seatId, start, begin));
            Future<String> second = executor.submit(() -> tryCreateForUser(secondSeatId, start, begin));
            begin.countDown();

            List<String> results = List.of(
                    first.get(10, TimeUnit.SECONDS),
                    second.get(10, TimeUnit.SECONDS));

            assertEquals(1, results.stream().filter("CREATED"::equals).count());
            assertEquals(1, results.stream().filter("RULE_VIOLATION"::equals).count());
            assertEquals(1, countBookings());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void noShowReleaseCanBeReplayedWithoutDuplicateLedgerEntries() {
        OffsetDateTime start = alignedStart(-2);
        BookingEngineService.BookingRecord booking =
                bookingEngineService.create("user-1", seatId, start, 60, UUID.randomUUID().toString());
        Instant now = start.toInstant().plusSeconds(16 * 60L);

        assertEquals(1, bookingEngineService.releaseExpiredBookings(500, now));
        for (int retry = 0; retry < 100; retry++) {
            assertEquals(0, bookingEngineService.releaseExpiredBookings(200, now));
        }

        assertEquals(BookingState.NO_SHOW, bookingState(booking.id()));
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM credit_ledger", Integer.class));
        assertEquals(-5, jdbcTemplate.queryForObject("SELECT SUM(delta) FROM credit_ledger", Integer.class));
    }

    @Test
    void signedSeatCodeAllowsCheckInAndReplayDoesNotRepeatTheTransition() {
        OffsetDateTime start = alignedStart(2);
        BookingEngineService.BookingRecord booking =
                bookingEngineService.create("user-1", seatId, start, 60, UUID.randomUUID().toString());
        String key = UUID.randomUUID().toString();
        String seatCode = seatCodeVerifier.issue(
                booking.id(),
                booking.seatId(),
                Instant.now().plusSeconds(300));

        BookingEngineService.BookingRecord checkedIn =
                bookingEngineService.checkIn(booking.id(), "user-1", seatCode, key);
        BookingEngineService.BookingRecord replay =
                bookingEngineService.checkIn(booking.id(), "user-1", seatCode, key);

        assertEquals(BookingState.IN_USE, checkedIn.state());
        assertEquals(checkedIn.state(), replay.state());
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM credit_ledger", Integer.class));
    }

    @Test
    void awayTimeoutIsAppliedFromThePolicySnapshot() {
        OffsetDateTime start = alignedStart(2);
        BookingEngineService.BookingRecord booking =
                bookingEngineService.create(
                        "user-1",
                        seatId,
                        start,
                        60,
                        UUID.randomUUID().toString());
        String seatCode = seatCodeVerifier.issue(
                booking.id(),
                booking.seatId(),
                Instant.now().plusSeconds(300));
        bookingEngineService.checkIn(booking.id(), "user-1", seatCode, UUID.randomUUID().toString());
        bookingEngineService.startAway(booking.id(), "user-1", UUID.randomUUID().toString());

        assertEquals(1, bookingEngineService.releaseExpiredBookings(
                200,
                Instant.now().plusSeconds(31 * 60L)));

        assertEquals(BookingState.FINISHED, bookingState(booking.id()));
        assertEquals(-2, jdbcTemplate.queryForObject("SELECT SUM(delta) FROM credit_ledger", Integer.class));
    }

    @Test
    void awayBookingIsReleasedAtSessionEndBeforeAwayTimeout() {
        OffsetDateTime start = alignedStart(2);
        BookingEngineService.BookingRecord booking =
                bookingEngineService.create(
                        "user-1",
                        seatId,
                        start,
                        60,
                        UUID.randomUUID().toString());
        String seatCode = seatCodeVerifier.issue(
                booking.id(),
                booking.seatId(),
                Instant.now().plusSeconds(300));
        bookingEngineService.checkIn(booking.id(), "user-1", seatCode, UUID.randomUUID().toString());
        bookingEngineService.startAway(booking.id(), "user-1", UUID.randomUUID().toString());
        jdbcTemplate.update(
                "UPDATE booking SET slot_end = ? WHERE id = ?",
                LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1),
                booking.id());

        assertEquals(1, bookingEngineService.releaseExpiredBookings(200, Instant.now()));

        assertEquals(BookingState.FINISHED, bookingState(booking.id()));
        assertEquals(
                "SESSION_END",
                jdbcTemplate.queryForObject(
                        "SELECT settle_reason FROM booking WHERE id = ?",
                        String.class,
                        booking.id()));
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM credit_ledger", Integer.class));
    }

    @Test
    void overlappingIntervalsAreRejectedAndReturnAtMostThreeAlternatives() {
        OffsetDateTime start = alignedStart(2);
        bookingEngineService.create("user-1", seatId, start, 120, UUID.randomUUID().toString());

        try {
            bookingEngineService.create(
                    "user-2",
                    seatId,
                    start.plusMinutes(30),
                    60,
                    UUID.randomUUID().toString());
        } catch (BookingEngineException exception) {
            assertEquals("SEAT_TAKEN", exception.code());
            assertTrue(exception.alternatives().size() <= 3);
            return;
        }
        throw new AssertionError("Overlapping seat booking should be rejected");
    }

    @Test
    void releasedSeatOffersToHighestCreditPriorityAndExpiredOffersAdvanceTheQueue() {
        OffsetDateTime start = alignedStart(2);
        BookingEngineService.BookingRecord holder =
                bookingEngineService.create("holder", seatId, start, 60, UUID.randomUUID().toString());
        jdbcTemplate.update(
                """
                INSERT INTO credit_ledger (user_id, reason, delta, idempotency_key)
                VALUES ('lower-priority', 'TEST', -10, 'test-priority-adjustment')
                """);
        WaitlistService.WaitlistEntry lower = waitlistService.join("lower-priority", "east", start, 60);
        WaitlistService.WaitlistEntry higher = waitlistService.join("higher-priority", "east", start, 60);

        bookingEngineService.cancel(holder.id(), "holder", UUID.randomUUID().toString());

        Long firstOffered = jdbcTemplate.queryForObject(
                "SELECT offered_booking_id FROM waiting_list_entry WHERE id = ?",
                Long.class,
                higher.id());
        assertTrue(firstOffered != null);
        assertEquals(
                "WAITING",
                jdbcTemplate.queryForObject(
                        "SELECT status FROM waiting_list_entry WHERE id = ?",
                        String.class,
                        lower.id()));

        WaitlistService.WaitlistEntry firstOffer = jdbcTemplate.queryForObject(
                "SELECT id, zone_id, slot_start, slot_end, user_id, priority, status, "
                        + "offered_booking_id, expires_at FROM waiting_list_entry WHERE id = ?",
                (resultSet, rowNumber) ->
                        new WaitlistService.WaitlistEntry(
                                resultSet.getLong("id"),
                                resultSet.getString("zone_id"),
                                resultSet.getTimestamp("slot_start").toLocalDateTime(),
                                resultSet.getTimestamp("slot_end").toLocalDateTime(),
                                resultSet.getString("user_id"),
                                resultSet.getInt("priority"),
                                resultSet.getString("status"),
                                resultSet.getLong("offered_booking_id"),
                                resultSet.getTimestamp("expires_at").toLocalDateTime()),
                higher.id());
        assertEquals(
                1,
                waitlistService.expireOffers(
                        200,
                        firstOffer.expiresAt().plusSeconds(1)));
        assertEquals(
                "OFFERED",
                jdbcTemplate.queryForObject(
                        "SELECT status FROM waiting_list_entry WHERE id = ?",
                        String.class,
                        lower.id()));
    }

    @Test
    void waitlistCapacityIsEnforcedForEachZoneAndSlot() {
        OffsetDateTime start = alignedStart(2);
        for (int index = 0; index < 20; index++) {
            waitlistService.join("waiter-" + index, "east", start, 60);
        }

        BookingEngineException exception = assertThrows(
                BookingEngineException.class,
                () -> waitlistService.join("waiter-overflow", "east", start, 60));

        assertEquals("WAITLIST_FULL", exception.code());
        assertEquals(
                20,
                jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM waiting_list_entry WHERE status = 'WAITING'",
                        Integer.class));
    }

    private String tryCreateForUser(
            long requestedSeatId,
            OffsetDateTime start,
            CountDownLatch begin) throws InterruptedException {
        begin.await();
        try {
            bookingEngineService.create(
                    "same-user",
                    requestedSeatId,
                    start,
                    60,
                    UUID.randomUUID().toString());
            return "CREATED";
        } catch (BookingEngineException exception) {
            return exception.code();
        }
    }

    private static OffsetDateTime alignedStart(int hoursFromNow) {
        return OffsetDateTime.now(ZoneOffset.UTC)
                .plusHours(hoursFromNow)
                .withMinute(0)
                .withSecond(0)
                .withNano(0);
    }

    private int countBookings() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM booking", Integer.class);
    }

    private BookingState bookingState(long bookingId) {
        return BookingState.valueOf(jdbcTemplate.queryForObject(
                "SELECT state FROM booking WHERE id = ?",
                String.class,
                bookingId));
    }
}

package com.seatwise.booking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
@ActiveProfiles("test")
@Import(WaitlistRejoinTest.ClockConfiguration.class)
class WaitlistRejoinTest {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final MutableClock CLOCK = new MutableClock(Instant.now());

    @DynamicPropertySource
    static void isolatedDatabase(DynamicPropertyRegistry registry) {
        registry.add(
                "spring.datasource.url",
                () -> "jdbc:h2:mem:waitlist-rejoin;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
    }

    @Autowired
    private WaitlistService waitlistService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void resetDatabase() {
        CLOCK.set(Instant.now());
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
    }

    @Test
    void leavingThenRejoiningTheSameSlotCreatesAFreshActiveEntry() {
        OffsetDateTime start = futureStart();
        WaitlistService.WaitlistEntry first = waitlistService.join("rejoin-user", "east", start, 60);
        waitlistService.leave(first.id(), "rejoin-user");

        assertEquals("CANCELLED", statusOf(first.id()));

        WaitlistService.WaitlistEntry second = waitlistService.join("rejoin-user", "east", start, 60);

        assertNotEquals(first.id(), second.id());
        assertEquals("WAITING", second.status());
        assertNull(second.offeredBookingId());
        assertNull(second.expiresAt());
        assertFalse(second.enqueuedAt().isBefore(first.enqueuedAt()));
        assertEquals("CANCELLED", statusOf(first.id()));
        assertEquals(2, countEntries());
    }

    @Test
    void rejoinUsesTheCurrentCreditPriorityAndQueuesBehindAnEarlierWaiter() {
        OffsetDateTime start = futureStart();
        WaitlistService.WaitlistEntry earlier = waitlistService.join("earlier-user", "east", start, 60);
        WaitlistService.WaitlistEntry first = waitlistService.join("rejoin-user", "east", start, 60);
        jdbcTemplate.update(
                """
                INSERT INTO credit_ledger (user_id, reason, delta, idempotency_key)
                VALUES ('rejoin-user', 'TEST', -10, 'test-rejoin-credit-adjustment')
                """);
        waitlistService.leave(first.id(), "rejoin-user");

        WaitlistService.WaitlistEntry rejoined = waitlistService.join("rejoin-user", "east", start, 60);

        assertEquals(1, rejoined.priority());
        assertEquals("east", rejoined.zoneId());
        assertEquals(start.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime(), rejoined.slotStart());
        assertEquals(1, waitlistService.processAvailableWaitlists(20, LocalDateTime.now(ZoneOffset.UTC)));
        assertEquals("OFFERED", statusOf(earlier.id()));
        assertEquals("WAITING", statusOf(rejoined.id()));
        assertEquals("CANCELLED", statusOf(first.id()));
    }

    @Test
    void leavingAnOfferedEntryCancelsTheOfferAndRejoinStartsClean() {
        OffsetDateTime start = futureStart();
        WaitlistService.WaitlistEntry first = waitlistService.join("offered-leave-user", "east", start, 60);
        assertEquals(1, waitlistService.processAvailableWaitlists(20, LocalDateTime.now(ZoneOffset.UTC)));
        assertEquals("OFFERED", statusOf(first.id()));

        waitlistService.leave(first.id(), "offered-leave-user");

        WaitlistService.WaitlistEntry rejoined =
                waitlistService.join("offered-leave-user", "east", start, 60);
        assertEquals("CANCELLED", statusOf(first.id()));
        assertEquals("WAITING", rejoined.status());
        assertNull(rejoined.offeredBookingId());
        assertNull(rejoined.expiresAt());
        assertNotEquals(first.id(), rejoined.id());
    }

    @Test
    void duplicateWaitingJoinIsRejectedWithoutResettingTheActiveEntry() {
        OffsetDateTime start = futureStart();
        WaitlistService.WaitlistEntry first = waitlistService.join("duplicate-user", "east", start, 60);

        BookingEngineException exception = assertThrows(
                BookingEngineException.class,
                () -> waitlistService.join("duplicate-user", "east", start, 60));

        assertEquals("WAITLIST_ALREADY_JOINED", exception.code());
        assertEquals(1, countEntries());
        assertEquals("WAITING", statusOf(first.id()));
    }

    @Test
    void duplicateOfferedJoinIsRejectedWithoutResettingTheOffer() {
        OffsetDateTime start = futureStart();
        WaitlistService.WaitlistEntry offered = waitlistService.join("offered-user", "east", start, 60);
        jdbcTemplate.update(
                "UPDATE waiting_list_entry SET status = 'OFFERED' WHERE id = ?",
                offered.id());

        BookingEngineException exception = assertThrows(
                BookingEngineException.class,
                () -> waitlistService.join("offered-user", "east", start, 60));

        assertEquals("WAITLIST_ALREADY_JOINED", exception.code());
        assertEquals(1, countEntries());
        assertEquals("OFFERED", statusOf(offered.id()));
    }

    @Test
    void concurrentJoinsForTheSameUserLeaveExactlyOneActiveEntry() throws Exception {
        OffsetDateTime start = futureStart();
        CountDownLatch ready = new CountDownLatch(8);
        CountDownLatch begin = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(8);
        try {
            List<Future<Boolean>> attempts = new ArrayList<>();
            for (int index = 0; index < 8; index++) {
                attempts.add(executor.submit(() -> {
                    ready.countDown();
                    begin.await();
                    try {
                        waitlistService.join("concurrent-user", "east", start, 60);
                        return true;
                    } catch (BookingEngineException exception) {
                        if ("WAITLIST_ALREADY_JOINED".equals(exception.code())) {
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
            assertEquals(1, countEntries());
            assertEquals(
                    1,
                    jdbcTemplate.queryForObject(
                            "SELECT COUNT(*) FROM waiting_list_entry WHERE status = 'WAITING'",
                            Integer.class));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void concurrentCapacityCheckNeverExceedsThePolicyLimit() throws Exception {
        OffsetDateTime start = futureStart();
        CountDownLatch ready = new CountDownLatch(21);
        CountDownLatch begin = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(21);
        try {
            List<Future<String>> attempts = new ArrayList<>();
            for (int index = 0; index < 21; index++) {
                String user = "capacity-user-" + index;
                attempts.add(executor.submit(() -> {
                    ready.countDown();
                    begin.await();
                    try {
                        waitlistService.join(user, "east", start, 60);
                        return "JOINED";
                    } catch (BookingEngineException exception) {
                        if ("WAITLIST_FULL".equals(exception.code())) {
                            return "WAITLIST_FULL";
                        }
                        throw exception;
                    }
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            begin.countDown();
            List<String> results = new ArrayList<>();
            for (Future<String> attempt : attempts) {
                results.add(attempt.get(30, TimeUnit.SECONDS));
            }
            assertEquals(20, results.stream().filter("JOINED"::equals).count());
            assertEquals(1, results.stream().filter("WAITLIST_FULL"::equals).count());
            assertEquals(
                    20,
                    jdbcTemplate.queryForObject(
                            "SELECT COUNT(*) FROM waiting_list_entry WHERE status = 'WAITING'",
                            Integer.class));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void expiredAndConfirmedHistoryRowsAreNeitherBlockingNorRevived() {
        OffsetDateTime start = futureStart();
        WaitlistService.WaitlistEntry expired = waitlistService.join("expired-user", "east", start, 60);
        jdbcTemplate.update(
                "UPDATE waiting_list_entry SET status = 'EXPIRED' WHERE id = ?",
                expired.id());
        WaitlistService.WaitlistEntry confirmed = waitlistService.join("confirmed-user", "east", start, 60);
        jdbcTemplate.update(
                "UPDATE waiting_list_entry SET status = 'CONFIRMED' WHERE id = ?",
                confirmed.id());

        WaitlistService.WaitlistEntry expiredRejoin =
                waitlistService.join("expired-user", "east", start, 60);
        WaitlistService.WaitlistEntry confirmedRejoin =
                waitlistService.join("confirmed-user", "east", start, 60);

        assertNotEquals(expired.id(), expiredRejoin.id());
        assertNotEquals(confirmed.id(), confirmedRejoin.id());
        assertEquals("WAITING", expiredRejoin.status());
        assertEquals("WAITING", confirmedRejoin.status());
        assertEquals("EXPIRED", statusOf(expired.id()));
        assertEquals("CONFIRMED", statusOf(confirmed.id()));
        assertEquals(4, countEntries());
    }

    @Test
    void joinRejectsASlotThatStartedYesterday() {
        OffsetDateTime start = shanghaiSlot(LocalDate.now(SHANGHAI).minusDays(1), 9);

        BookingEngineException exception = assertThrows(
                BookingEngineException.class,
                () -> waitlistService.join("yesterday-user", "east", start, 60));

        assertEquals("RULE_VIOLATION", exception.code());
        assertEquals("SLOT_EXPIRED", violationCode(exception));
        assertEquals(0, countEntries());
    }

    @Test
    void joinAcceptsASlotStartingExactlyNow() {
        OffsetDateTime start = futureStart();
        CLOCK.set(start.toInstant());

        WaitlistService.WaitlistEntry entry =
                waitlistService.join("exact-now-user", "east", start, 60);

        assertEquals("WAITING", entry.status());
    }

    @Test
    void joinRejectsASlotThatStartedOneSecondAgo() {
        OffsetDateTime start = futureStart();
        CLOCK.set(start.toInstant().plusSeconds(1));

        BookingEngineException exception = assertThrows(
                BookingEngineException.class,
                () -> waitlistService.join("just-started-user", "east", start, 60));

        assertEquals("RULE_VIOLATION", exception.code());
        assertEquals("SLOT_EXPIRED", violationCode(exception));
        assertEquals(0, countEntries());
    }

    @Test
    void joinEnforcesZoneOpeningHours() {
        LocalDate date = LocalDate.now(SHANGHAI).plusDays(1);

        WaitlistService.WaitlistEntry atOpen =
                waitlistService.join("open-user", "east", shanghaiSlot(date, 8), 60);
        WaitlistService.WaitlistEntry atClose =
                waitlistService.join("close-user", "east", shanghaiSlot(date, 21), 60);
        assertEquals("WAITING", atOpen.status());
        assertEquals("WAITING", atClose.status());

        BookingEngineException beforeOpen = assertThrows(
                BookingEngineException.class,
                () -> waitlistService.join("before-open-user", "east", shanghaiSlot(date, 7), 60));
        BookingEngineException afterClose = assertThrows(
                BookingEngineException.class,
                () -> waitlistService.join(
                        "after-close-user", "east", shanghaiSlot(date, 21).plusMinutes(30), 60));

        assertEquals("ZONE_CLOSED", violationCode(beforeOpen));
        assertEquals("ZONE_CLOSED", violationCode(afterClose));
        assertEquals(2, countEntries());
    }

    @Test
    void rejoinAfterTheSlotHasExpiredIsRejectedAndDoesNotReviveTheCancelledEntry() {
        OffsetDateTime start = futureStart();
        WaitlistService.WaitlistEntry entry =
                waitlistService.join("expired-rejoin-user", "east", start, 60);
        waitlistService.leave(entry.id(), "expired-rejoin-user");
        CLOCK.set(start.toInstant().plusSeconds(1));

        BookingEngineException exception = assertThrows(
                BookingEngineException.class,
                () -> waitlistService.join("expired-rejoin-user", "east", start, 60));

        assertEquals("RULE_VIOLATION", exception.code());
        assertEquals("SLOT_EXPIRED", violationCode(exception));
        assertEquals(1, countEntries());
        assertEquals("CANCELLED", statusOf(entry.id()));
    }

    @Test
    void shanghaiAndUtcOffsetsForTheSameInstantAddressTheSameSlot() {
        OffsetDateTime shanghaiStart = futureStart();
        WaitlistService.WaitlistEntry first =
                waitlistService.join("offset-user", "east", shanghaiStart, 60);
        OffsetDateTime utcStart = shanghaiStart.toInstant().atOffset(ZoneOffset.UTC);

        BookingEngineException exception = assertThrows(
                BookingEngineException.class,
                () -> waitlistService.join("offset-user", "east", utcStart, 60));

        assertEquals("WAITLIST_ALREADY_JOINED", exception.code());
        assertEquals(first.slotStart(), utcStart.toLocalDateTime());
        assertEquals(1, countEntries());
    }

    private static String violationCode(BookingEngineException exception) {
        List<?> violations = (List<?>) exception.extras().get("violations");
        Map<?, ?> violation = (Map<?, ?>) violations.get(0);
        return (String) violation.get("code");
    }

    private String statusOf(long entryId) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM waiting_list_entry WHERE id = ?",
                String.class,
                entryId);
    }

    private int countEntries() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM waiting_list_entry", Integer.class);
    }

    private static OffsetDateTime futureStart() {
        return shanghaiSlot(LocalDate.now(SHANGHAI).plusDays(1), 9);
    }

    private static OffsetDateTime shanghaiSlot(LocalDate date, int hour) {
        return date.atTime(hour, 0).atZone(SHANGHAI).toOffsetDateTime();
    }

    @TestConfiguration
    static class ClockConfiguration {

        @Bean
        Clock clock() {
            return CLOCK;
        }
    }

    private static final class MutableClock extends Clock {

        private final ZoneId zone;
        private volatile Instant current;

        private MutableClock(Instant current, ZoneId zone) {
            this.current = current;
            this.zone = zone;
        }

        private MutableClock(Instant current) {
            this(current, ZoneOffset.UTC);
        }

        private void set(Instant current) {
            this.current = current;
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableClock(current, zone);
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}

package com.seatwise.booking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.seatwise.common.ProblemException;
import com.seatwise.common.PublicIds;
import com.seatwise.credit.CreditRules;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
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
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:booking-concurrency;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(BookingConcurrencyTest.ClockConfig.class)
class BookingConcurrencyTest {

    @Autowired
    private BookingEngineService bookingEngineService;

    @Autowired
    private SeatCodeVerifier seatCodeVerifier;

    @Autowired
    private WaitlistService waitlistService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private Clock clock;

    private long seatId;

    @BeforeEach
    void resetDatabase() {
        jdbcTemplate.update("DELETE FROM booking_rate_limit_bucket");
        jdbcTemplate.update("DELETE FROM idempotency_lock");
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
                clock.instant().plusSeconds(300));

        ProblemException exception = assertThrows(
                ProblemException.class,
                () -> bookingEngineService.checkIn(booking.id(), "user-1", seatCode, key));

        assertEquals("VALIDATION_FAILED", exception.code());
        assertEquals(BookingState.PENDING_CHECKIN, bookingState(booking.id()));
    }

    @Test
    void sameKeyCannotBeReusedForAnotherBusinessWithTheSameOperation() throws Exception {
        OffsetDateTime start = alignedStart(2);
        String key = UUID.randomUUID().toString();
        bookingEngineService.create("business-owner", seatId, start, 60, key);
        long otherSeat = jdbcTemplate.queryForObject(
                "SELECT id FROM seat WHERE label = 'E-02'", Long.class);

        ProblemException exception = assertThrows(
                ProblemException.class,
                () -> bookingEngineService.create("business-owner", otherSeat, start, 60, key));

        assertEquals("VALIDATION_FAILED", exception.code());
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM booking", Integer.class));
    }

    @Test
    void conflictResponseDoesNotConsumeTheIdempotencyKey() throws Exception {
        OffsetDateTime start = alignedStart(2);
        String createKey = UUID.randomUUID().toString();
        String conflictKey = UUID.randomUUID().toString();
        String body = """
                {"seat_id":"st_%d","slot_start":"%s","duration_minutes":60}
                """.formatted(seatId, start);

        String created = mockMvc.perform(MockMvcRequestBuilders.post("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:conflict-user")
                        .header("Idempotency-Key", createKey)
                        .contentType("application/json")
                        .content(body))
                .andExpect(MockMvcResultMatchers.status().isCreated())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        String bookingId = created.replaceAll("^.*?\"id\":\"([^\"]+)\".*$", "$1");

        mockMvc.perform(MockMvcRequestBuilders.post("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:conflict-other")
                        .header("Idempotency-Key", conflictKey)
                        .contentType("application/json")
                        .content(body))
                .andExpect(MockMvcResultMatchers.status().isConflict());

        mockMvc.perform(MockMvcRequestBuilders.post("/api/v1/bookings/" + bookingId + "/cancel")
                        .header("Authorization", "Bearer STUDENT:conflict-user")
                        .header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(MockMvcResultMatchers.status().isOk());

        mockMvc.perform(MockMvcRequestBuilders.post("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:conflict-other")
                        .header("Idempotency-Key", conflictKey)
                        .contentType("application/json")
                        .content(body))
                .andExpect(MockMvcResultMatchers.status().isCreated());
    }

    @Test
    void nonBookingIdempotencyResultDoesNotFailWithAParseError() throws Exception {
        String key = UUID.randomUUID().toString();
        jdbcTemplate.update(
                """
                INSERT INTO idempotency (client_key, business_key, op, version, result_ref)
                VALUES (?, ?, 'ACTIVATE', '1', 'policy:1')
                """,
                key,
                key);

        mockMvc.perform(MockMvcRequestBuilders.post("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:api-user")
                        .header("Idempotency-Key", key)
                        .contentType("application/json")
                        .content("""
                                {"seat_id":"st_%d","slot_start":"%s","duration_minutes":60}
                                """.formatted(seatId, alignedStart(2))))
                .andExpect(MockMvcResultMatchers.status().isBadRequest())
                .andExpect(MockMvcResultMatchers.jsonPath("$.code").value("VALIDATION_FAILED"));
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
        OffsetDateTime start = alignedStart(2);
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
        assertEquals(
                "R_NO_SHOW",
                jdbcTemplate.queryForObject("SELECT rule_code FROM credit_ledger", String.class));
        assertEquals(
                booking.policyVersion(),
                jdbcTemplate.queryForObject("SELECT policy_version FROM credit_ledger", Integer.class));
        assertEquals(
                Long.toString(booking.id()),
                jdbcTemplate.queryForObject("SELECT booking_id FROM credit_ledger", String.class));
        assertTrue(CreditRules.appealable(
                jdbcTemplate.queryForObject("SELECT rule_code FROM credit_ledger", String.class)));
    }

    @Test
    void signedSeatCodeAllowsCheckInAndReplayDoesNotRepeatTheTransition() {
        OffsetDateTime start = alignedStart(0);
        BookingEngineService.BookingRecord booking =
                bookingEngineService.create("user-1", seatId, start, 60, UUID.randomUUID().toString());
        String key = UUID.randomUUID().toString();
        String seatCode = seatCodeVerifier.issue(
                booking.id(),
                booking.seatId(),
                clock.instant().plusSeconds(300));

        BookingEngineService.BookingRecord checkedIn =
                bookingEngineService.checkIn(booking.id(), "user-1", seatCode, key);
        BookingEngineService.BookingRecord replay =
                bookingEngineService.checkIn(booking.id(), "user-1", seatCode, key);
        BookingEngineService.BookingRecord alias = bookingEngineService.checkIn(
                booking.id(), "user-1", seatCode, UUID.randomUUID().toString());

        assertEquals(BookingState.IN_USE, checkedIn.state());
        assertEquals(checkedIn.state(), replay.state());
        assertEquals(checkedIn.state(), alias.state());
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM booking_event WHERE event = 'STATE_IN_USE'", Integer.class));
        assertEquals(0, bookingEngineService.releaseExpiredBookings(
                200, booking.checkInDeadline().toInstant(ZoneOffset.UTC).plusSeconds(1)));
        assertEquals(BookingState.IN_USE, bookingState(booking.id()),
                "a successful check-in survives the original no-show deadline");
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM credit_ledger", Integer.class));

        String releaseKey = UUID.randomUUID().toString();
        bookingEngineService.release(booking.id(), "user-1", releaseKey);
        bookingEngineService.release(booking.id(), "user-1", releaseKey);
        bookingEngineService.release(booking.id(), "user-1", UUID.randomUUID().toString());
        assertEquals(BookingState.FINISHED, bookingState(booking.id()));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM booking_event WHERE event = 'STATE_FINISHED'", Integer.class));
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM credit_ledger", Integer.class));
        assertEquals(1, jdbcTemplate.queryForObject("SELECT SUM(delta) FROM credit_ledger", Integer.class));
    }

    @Test
    void awayTimeoutIsAppliedFromThePolicySnapshot() {
        OffsetDateTime start = alignedStart(0);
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
                clock.instant().plusSeconds(300));
        bookingEngineService.checkIn(booking.id(), "user-1", seatCode, UUID.randomUUID().toString());
        bookingEngineService.startAway(booking.id(), "user-1", UUID.randomUUID().toString());

        Instant timeout = clock.instant().plusSeconds(30 * 60L);
        assertEquals(0, bookingEngineService.releaseExpiredBookings(200, timeout.minusSeconds(1)));
        assertEquals(BookingState.AWAY, bookingState(booking.id()));
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM credit_ledger", Integer.class));
        assertEquals(1, bookingEngineService.releaseExpiredBookings(200, timeout));
        assertEquals(0, bookingEngineService.releaseExpiredBookings(200, timeout.plusSeconds(1)));

        assertEquals(BookingState.FINISHED, bookingState(booking.id()));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM booking_event WHERE event = 'STATE_FINISHED'", Integer.class));
        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM credit_ledger", Integer.class));
        assertEquals(-2, jdbcTemplate.queryForObject("SELECT SUM(delta) FROM credit_ledger", Integer.class));
    }

    @Test
    void awayBookingIsReleasedAtSessionEndBeforeAwayTimeout() {
        OffsetDateTime start = alignedStart(0);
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
                clock.instant().plusSeconds(300));
        bookingEngineService.checkIn(booking.id(), "user-1", seatCode, UUID.randomUUID().toString());
        bookingEngineService.startAway(booking.id(), "user-1", UUID.randomUUID().toString());
        jdbcTemplate.update(
                "UPDATE booking SET slot_end = ? WHERE id = ?",
                LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).minusSeconds(1),
                booking.id());

        assertEquals(1, bookingEngineService.releaseExpiredBookings(200, clock.instant()));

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
    void fullZoneQuotaReturnsSuggestedSlots() throws Exception {
        OffsetDateTime start = alignedStart(2);
        List<Long> seatIds = jdbcTemplate.query(
                "SELECT id FROM seat ORDER BY label",
                (resultSet, rowNumber) -> resultSet.getLong(1));
        for (int index = 0; index < seatIds.size(); index++) {
            bookingEngineService.create(
                    "quota-user-" + index,
                    seatIds.get(index),
                    start,
                    60,
                    UUID.randomUUID().toString());
        }

        BookingEngineException exception = assertThrows(
                BookingEngineException.class,
                () -> bookingEngineService.create(
                        "quota-user-extra",
                        seatIds.get(0),
                        start,
                        60,
                        UUID.randomUUID().toString()));

        assertEquals("RULE_VIOLATION", exception.code());
        assertTrue(exception.extras().containsKey("suggested_slots"));
        assertTrue(exception.extras().containsKey("violations"));

        mockMvc.perform(MockMvcRequestBuilders.post("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:quota-api-user")
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"seat_id":"st_%d","slot_start":"%s","duration_minutes":60}
                                """.formatted(seatIds.get(0), start)))
                .andExpect(MockMvcResultMatchers.status().isConflict())
                .andExpect(MockMvcResultMatchers.content()
                        .contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(MockMvcResultMatchers.jsonPath("$.violations[0].code").value("QUOTA_FULL"))
                .andExpect(MockMvcResultMatchers.jsonPath("$.suggested_slots").isArray());
    }

    @Test
    void concurrentQuotaBookingsAcrossSeatsCannotExceedZoneCapacity() throws Exception {
        OffsetDateTime start = alignedStart(2);
        List<Long> seatIds = jdbcTemplate.query(
                "SELECT id FROM seat ORDER BY label",
                (resultSet, rowNumber) -> resultSet.getLong(1));
        CountDownLatch ready = new CountDownLatch(20);
        CountDownLatch begin = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(20);
        List<Future<Boolean>> attempts = new ArrayList<>();
        try {
            for (int index = 0; index < 20; index++) {
                long requestedSeat = seatIds.get(index % seatIds.size());
                String user = "quota-concurrent-" + index;
                attempts.add(executor.submit(() -> {
                    ready.countDown();
                    begin.await();
                    try {
                        bookingEngineService.create(
                                user,
                                requestedSeat,
                                start,
                                60,
                                UUID.randomUUID().toString());
                        return true;
                    } catch (BookingEngineException exception) {
                        if ("RULE_VIOLATION".equals(exception.code())
                                || "SEAT_TAKEN".equals(exception.code())) {
                            return false;
                        }
                        throw exception;
                    }
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            begin.countDown();
            long successes = 0;
            for (Future<Boolean> attempt : attempts) {
                if (attempt.get(30, TimeUnit.SECONDS)) {
                    successes++;
                }
            }
            assertEquals(4, successes);
            assertEquals(
                    4,
                    jdbcTemplate.queryForObject(
                            "SELECT COUNT(*) FROM booking "
                                    + "WHERE state IN ('PENDING_CHECKIN', 'IN_USE', 'AWAY')",
                            Integer.class));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void replayReturnsTheFirstHttpStatusAndBodyAfterStateChanges() throws Exception {
        OffsetDateTime start = alignedStart(2);
        String createKey = UUID.randomUUID().toString();
        String cancelKey = UUID.randomUUID().toString();
        String createRequest = """
                {"seat_id":"st_%d","slot_start":"%s","duration_minutes":60}
                """.formatted(seatId, start);

        MvcResult created = mockMvc.perform(MockMvcRequestBuilders.post("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:replay-user")
                        .header("Idempotency-Key", createKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createRequest))
                .andExpect(MockMvcResultMatchers.status().isCreated())
                .andExpect(MockMvcResultMatchers.jsonPath("$.state").value("PENDING_CHECKIN"))
                .andReturn();
        String createBody = created.getResponse().getContentAsString(StandardCharsets.UTF_8);
        String bookingId = createBody.replaceAll("^.*?\"id\":\"([^\"]+)\".*$", "$1");

        String aliasKey = UUID.randomUUID().toString();
        MvcResult aliased = mockMvc.perform(MockMvcRequestBuilders.post("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:replay-user")
                        .header("Idempotency-Key", aliasKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createRequest))
                .andExpect(MockMvcResultMatchers.status().isCreated())
                .andExpect(MockMvcResultMatchers.header().string("Idempotent-Replay", "true"))
                .andReturn();
        assertEquals(createBody, aliased.getResponse().getContentAsString(StandardCharsets.UTF_8));
        mockMvc.perform(MockMvcRequestBuilders.post("/api/v1/bookings/" + bookingId + "/cancel")
                        .header("Authorization", "Bearer STUDENT:replay-user")
                        .header("Idempotency-Key", aliasKey))
                .andExpect(MockMvcResultMatchers.status().isBadRequest());

        MvcResult cancelled = mockMvc.perform(MockMvcRequestBuilders.post(
                                "/api/v1/bookings/" + bookingId + "/cancel")
                        .header("Authorization", "Bearer STUDENT:replay-user")
                        .header("Idempotency-Key", cancelKey))
                .andExpect(MockMvcResultMatchers.status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.state").value("CANCELLED"))
                .andReturn();
        String cancelBody = cancelled.getResponse().getContentAsString(StandardCharsets.UTF_8);

        MvcResult createReplay = mockMvc.perform(MockMvcRequestBuilders.post("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:replay-user")
                        .header("Idempotency-Key", createKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createRequest))
                .andExpect(MockMvcResultMatchers.status().isCreated())
                .andExpect(MockMvcResultMatchers.header().string("Idempotent-Replay", "true"))
                .andReturn();
        assertEquals(createBody, createReplay.getResponse().getContentAsString(StandardCharsets.UTF_8));

        MvcResult cancelReplay = mockMvc.perform(MockMvcRequestBuilders.post(
                                "/api/v1/bookings/" + bookingId + "/cancel")
                        .header("Authorization", "Bearer STUDENT:replay-user")
                        .header("Idempotency-Key", cancelKey))
                .andExpect(MockMvcResultMatchers.status().isOk())
                .andExpect(MockMvcResultMatchers.header().string("Idempotent-Replay", "true"))
                .andReturn();
        assertEquals(cancelBody, cancelReplay.getResponse().getContentAsString(StandardCharsets.UTF_8));

        mockMvc.perform(MockMvcRequestBuilders.post("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:other-replay-user")
                        .header("Idempotency-Key", createKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createRequest))
                .andExpect(MockMvcResultMatchers.status().isForbidden());
    }

    @Test
    void differentClientKeysForTheSameTransitionReplayTheFirstResult() throws Exception {
        OffsetDateTime start = alignedStart(2);
        String createKey = UUID.randomUUID().toString();
        String createBody = """
                {"seat_id":"st_%d","slot_start":"%s","duration_minutes":60}
                """.formatted(seatId, start);
        String created = mockMvc.perform(MockMvcRequestBuilders.post("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:transition-alias-user")
                        .header("Idempotency-Key", createKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(MockMvcResultMatchers.status().isCreated())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        String bookingId = created.replaceAll("^.*?\"id\":\"([^\"]+)\".*$", "$1");

        MvcResult firstCancel = mockMvc.perform(MockMvcRequestBuilders.post(
                                "/api/v1/bookings/" + bookingId + "/cancel")
                        .header("Authorization", "Bearer STUDENT:transition-alias-user")
                        .header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(MockMvcResultMatchers.status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.state").value("CANCELLED"))
                .andReturn();
        String firstBody = firstCancel.getResponse().getContentAsString(StandardCharsets.UTF_8);

        MvcResult aliased = mockMvc.perform(MockMvcRequestBuilders.post(
                                "/api/v1/bookings/" + bookingId + "/cancel")
                        .header("Authorization", "Bearer STUDENT:transition-alias-user")
                        .header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(MockMvcResultMatchers.status().isOk())
                .andExpect(MockMvcResultMatchers.header().string("Idempotent-Replay", "true"))
                .andReturn();
        assertEquals(firstBody, aliased.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    @Test
    void checkInReplayKeepsTheFirstHttpBodyAfterRelease() throws Exception {
        OffsetDateTime start = alignedStart(0);
        BookingEngineService.BookingRecord booking = bookingEngineService.create(
                "checkin-replay-user", seatId, start, 60, UUID.randomUUID().toString());
        String publicId = PublicIds.booking(booking.id());
        String checkInKey = UUID.randomUUID().toString();
        String seatCode = seatCodeVerifier.issue(
                booking.id(), booking.seatId(), clock.instant().plusSeconds(300));
        String body = """
                {"seat_code":"%s"}
                """.formatted(seatCode);

        MvcResult checkedIn = mockMvc.perform(MockMvcRequestBuilders.post(
                                "/api/v1/bookings/" + publicId + "/check-in")
                        .header("Authorization", "Bearer STUDENT:checkin-replay-user")
                        .header("Idempotency-Key", checkInKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(MockMvcResultMatchers.status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.state").value("IN_USE"))
                .andReturn();
        String checkInBody = checkedIn.getResponse().getContentAsString(StandardCharsets.UTF_8);

        mockMvc.perform(MockMvcRequestBuilders.post("/api/v1/bookings/" + publicId + "/release")
                        .header("Authorization", "Bearer STUDENT:checkin-replay-user")
                        .header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(MockMvcResultMatchers.status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.state").value("FINISHED"));

        MvcResult replayed = mockMvc.perform(MockMvcRequestBuilders.post(
                                "/api/v1/bookings/" + publicId + "/check-in")
                        .header("Authorization", "Bearer STUDENT:checkin-replay-user")
                        .header("Idempotency-Key", checkInKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(MockMvcResultMatchers.status().isOk())
                .andExpect(MockMvcResultMatchers.header().string("Idempotent-Replay", "true"))
                .andExpect(MockMvcResultMatchers.jsonPath("$.state").value("IN_USE"))
                .andReturn();
        assertEquals(checkInBody, replayed.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    @Test
    void bookingAndWaitlistControllersExposeUserScopedEndpoints() throws Exception {
        OffsetDateTime start = alignedStart(2);

        mockMvc.perform(MockMvcRequestBuilders.post("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:api-user")
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType("application/json")
                        .content("""
                                {"seat_id":"st_%d","slot_start":"%s","duration_minutes":60}
                                """.formatted(seatId, start)))
                .andExpect(MockMvcResultMatchers.status().isCreated())
                .andExpect(MockMvcResultMatchers.jsonPath("$.id").value(org.hamcrest.Matchers.startsWith("bkg_")))
                .andExpect(MockMvcResultMatchers.jsonPath("$.actions.can_cancel").value(true));

        mockMvc.perform(MockMvcRequestBuilders.get("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:api-user"))
                .andExpect(MockMvcResultMatchers.status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.total").value(1));
        mockMvc.perform(MockMvcRequestBuilders.get("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:other-user"))
                .andExpect(MockMvcResultMatchers.status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.total").value(0));
        mockMvc.perform(MockMvcRequestBuilders.get("/api/v1/zones")
                        .header("Authorization", "Bearer STUDENT:api-user"))
                .andExpect(MockMvcResultMatchers.status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.items[0].seat_total").value(4));
        mockMvc.perform(MockMvcRequestBuilders.get("/api/v1/zones/east/seats")
                        .header("Authorization", "Bearer STUDENT:api-user")
                        .param("slot_start", start.toString())
                        .param("duration_minutes", "60"))
                .andExpect(MockMvcResultMatchers.status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.quota").value(1.0))
                .andExpect(MockMvcResultMatchers.jsonPath("$.seats[0].status").value("BOOKED"))
                .andExpect(MockMvcResultMatchers.jsonPath("$.seats[1].status").value("AVAILABLE"));

        mockMvc.perform(MockMvcRequestBuilders.post("/api/v1/waitlist")
                        .header("Authorization", "Bearer STUDENT:waitlist-api-user")
                        .contentType("application/json")
                        .content("""
                                {"zone_id":"east","slot_start":"%s","duration_minutes":60}
                                """.formatted(start)))
                .andExpect(MockMvcResultMatchers.status().isCreated())
                .andExpect(MockMvcResultMatchers.jsonPath("$.id").value(org.hamcrest.Matchers.startsWith("wl_")))
                .andExpect(MockMvcResultMatchers.jsonPath("$.status").value("WAITING"));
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
                        + "offered_booking_id, expires_at, enqueued_at FROM waiting_list_entry WHERE id = ?",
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
                                resultSet.getTimestamp("expires_at").toLocalDateTime(),
                                resultSet.getTimestamp("enqueued_at").toLocalDateTime()),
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
    void waitlistWorkerReconcilesOpenSeatsAfterMissedReleaseEvents() {
        OffsetDateTime start = alignedStart(2);
        WaitlistService.WaitlistEntry entry = waitlistService.join("recovery-user", "east", start, 60);

        assertEquals(1, waitlistService.processAvailableWaitlists(
                20,
                LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)));
        assertEquals(
                "OFFERED",
                jdbcTemplate.queryForObject(
                        "SELECT status FROM waiting_list_entry WHERE id = ?",
                        String.class,
                        entry.id()));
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

    private OffsetDateTime alignedStart(int hoursFromNow) {
        return OffsetDateTime.ofInstant(
                clock.instant().plusSeconds(hoursFromNow * 3600L), ZoneOffset.UTC);
    }

    @TestConfiguration
    static class ClockConfig {

        @Bean
        Clock clock() {
            Instant tomorrowAtShanghaiNine = LocalDate.now(ZoneOffset.UTC)
                    .plusDays(1)
                    .atTime(1, 0)
                    .toInstant(ZoneOffset.UTC);
            return Clock.fixed(tomorrowAtShanghaiNine, ZoneOffset.UTC);
        }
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

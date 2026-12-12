package com.seatwise.booking;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.seatwise.common.PublicIds;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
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

/**
 * A booking may run several away/return cycles. Each cycle must perform a real state transition:
 * the idempotency business key cannot merge the second cycle with the first, or the second away
 * silently replays the first result while the row stays IN_USE.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:booking-away-cycle;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(BookingAwayCycleTest.ClockConfig.class)
class BookingAwayCycleTest {

    private static final String USER = "away-cycle-user";
    private static final String SECOND_AWAY_INSTANT = "2026-06-01T02:02:00Z";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private SeatCodeVerifier seatCodeVerifier;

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
        seatId = jdbcTemplate.queryForObject("SELECT id FROM seat WHERE label = 'E-01'", Long.class);
        setNow("2026-06-01T02:00:00Z");
    }

    @Test
    void secondAwayCycleTransitionsWhileOriginalKeysStillReplayFirstResponses() throws Exception {
        String createKey = UUID.randomUUID().toString();
        String checkInKey = UUID.randomUUID().toString();
        String firstAwayKey = UUID.randomUUID().toString();
        String firstReturnKey = UUID.randomUUID().toString();
        String secondAwayKey = UUID.randomUUID().toString();
        String secondReturnKey = UUID.randomUUID().toString();

        mockMvc.perform(post("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:" + USER)
                        .header("Idempotency-Key", createKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"seat_id":"%s","slot_start":"2026-06-01T02:00:00Z","duration_minutes":120}
                                """.formatted(PublicIds.seat(seatId))))
                .andExpect(status().isCreated());
        long bookingId = jdbcTemplate.queryForObject(
                "SELECT id FROM booking WHERE user_id = ?", Long.class, USER);
        String booking = PublicIds.booking(bookingId);

        String seatCode = seatCodeVerifier.issue(bookingId, seatId, clock.instant().plusSeconds(900));
        mockMvc.perform(post("/api/v1/bookings/" + booking + "/check-in")
                        .header("Authorization", "Bearer STUDENT:" + USER)
                        .header("Idempotency-Key", checkInKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"seat_code":"%s"}
                                """.formatted(seatCode)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("IN_USE"));

        int returnEventsAfterCheckIn = countEvents(bookingId, "STATE_IN_USE");

        MvcResult firstAway = mockMvc.perform(post("/api/v1/bookings/" + booking + "/away")
                        .header("Authorization", "Bearer STUDENT:" + USER)
                        .header("Idempotency-Key", firstAwayKey)
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("AWAY"))
                .andReturn();
        String firstAwayBody = firstAway.getResponse().getContentAsString();

        MvcResult firstReturn = mockMvc.perform(post("/api/v1/bookings/" + booking + "/return")
                        .header("Authorization", "Bearer STUDENT:" + USER)
                        .header("Idempotency-Key", firstReturnKey)
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("IN_USE"))
                .andReturn();
        String firstReturnBody = firstReturn.getResponse().getContentAsString();

        setNow(SECOND_AWAY_INSTANT);
        MvcResult secondAway = mockMvc.perform(post("/api/v1/bookings/" + booking + "/away")
                        .header("Authorization", "Bearer STUDENT:" + USER)
                        .header("Idempotency-Key", secondAwayKey)
                        .contentType(MediaType.APPLICATION_JSON))
                .andReturn();
        String stateAfterSecondAway = bookingState(bookingId);
        LocalDateTime awayStartedAfterSecondAway = awayStartedAt(bookingId);

        MvcResult secondReturn = mockMvc.perform(post("/api/v1/bookings/" + booking + "/return")
                        .header("Authorization", "Bearer STUDENT:" + USER)
                        .header("Idempotency-Key", secondReturnKey)
                        .contentType(MediaType.APPLICATION_JSON))
                .andReturn();

        int awayEventsBeforeReplay = countEvents(bookingId, "STATE_AWAY");
        int returnEventsBeforeReplay = countEvents(bookingId, "STATE_IN_USE") - returnEventsAfterCheckIn;

        MvcResult firstAwayReplay = mockMvc.perform(post("/api/v1/bookings/" + booking + "/away")
                        .header("Authorization", "Bearer STUDENT:" + USER)
                        .header("Idempotency-Key", firstAwayKey)
                        .contentType(MediaType.APPLICATION_JSON))
                .andReturn();
        MvcResult firstReturnReplay = mockMvc.perform(post("/api/v1/bookings/" + booking + "/return")
                        .header("Authorization", "Bearer STUDENT:" + USER)
                        .header("Idempotency-Key", firstReturnKey)
                        .contentType(MediaType.APPLICATION_JSON))
                .andReturn();

        assertAll(
                () -> assertEquals(200, secondAway.getResponse().getStatus(),
                        "second AWAY response status"),
                () -> assertNull(secondAway.getResponse().getHeader("Idempotent-Replay"),
                        "second AWAY must be a new transition, not a replay of the first AWAY"),
                () -> assertEquals(200, secondReturn.getResponse().getStatus(),
                        "second RETURN response status"),
                () -> assertNull(secondReturn.getResponse().getHeader("Idempotent-Replay"),
                        "second RETURN must be a new transition, not a replay of the first RETURN"),
                () -> assertEquals("AWAY", stateAfterSecondAway,
                        "live booking state immediately after the second AWAY"),
                () -> assertEquals(LocalDateTime.of(2026, 6, 1, 2, 2),
                        awayStartedAfterSecondAway,
                        "live away_started_at after the second AWAY"),
                () -> assertEquals(2, awayEventsBeforeReplay,
                        "booking_event STATE_AWAY count for two away cycles"),
                () -> assertEquals(2, returnEventsBeforeReplay,
                        "booking_event STATE_IN_USE count after check-in for two returns"),
                () -> assertEquals("true", firstAwayReplay.getResponse().getHeader("Idempotent-Replay"),
                        "original AWAY key still replays"),
                () -> assertEquals(firstAwayBody, firstAwayReplay.getResponse().getContentAsString(),
                        "original AWAY key replays the first immutable response body"),
                () -> assertEquals("true", firstReturnReplay.getResponse().getHeader("Idempotent-Replay"),
                        "original RETURN key still replays"),
                () -> assertEquals(firstReturnBody, firstReturnReplay.getResponse().getContentAsString(),
                        "original RETURN key replays the first immutable response body"),
                () -> assertEquals(awayEventsBeforeReplay, countEvents(bookingId, "STATE_AWAY"),
                        "replaying original keys appends no AWAY event"),
                () -> assertEquals(returnEventsBeforeReplay,
                        countEvents(bookingId, "STATE_IN_USE") - returnEventsAfterCheckIn,
                        "replaying original keys appends no RETURN event"));
    }

    @Test
    void differentClientKeyReplaysWithinCycleAndTheNextCycleTransitions() throws Exception {
        long bookingId = createAndCheckIn(USER);
        String firstAwayKey = UUID.randomUUID().toString();
        MvcResult firstAway = performAction(bookingId, "away", USER, firstAwayKey);
        assertEquals(200, firstAway.getResponse().getStatus());
        assertNull(firstAway.getResponse().getHeader("Idempotent-Replay"));
        String firstAwayBody = firstAway.getResponse().getContentAsString();
        long firstAwayEventId = latestEventId(bookingId, "STATE_AWAY");

        MvcResult sameCycleRetry = performAction(bookingId, "away", USER, UUID.randomUUID().toString());
        assertEquals("true", sameCycleRetry.getResponse().getHeader("Idempotent-Replay"),
                "a new client key in the same cycle must replay the canonical result");
        assertEquals(firstAwayBody, sameCycleRetry.getResponse().getContentAsString());
        assertEquals(1, countEvents(bookingId, "STATE_AWAY"),
                "the same cycle must append exactly one AWAY event");

        MvcResult firstReturn = performAction(bookingId, "return", USER, UUID.randomUUID().toString());
        assertEquals(200, firstReturn.getResponse().getStatus());
        assertNull(firstReturn.getResponse().getHeader("Idempotent-Replay"));
        assertEquals("1:" + firstAwayEventId, idempotencyVersionByOperation("RETURN"),
                "RETURN is versioned by the preceding AWAY event of its own cycle");

        setNow(SECOND_AWAY_INSTANT);
        MvcResult secondAway = performAction(bookingId, "away", USER, UUID.randomUUID().toString());
        assertEquals(200, secondAway.getResponse().getStatus());
        assertNull(secondAway.getResponse().getHeader("Idempotent-Replay"));
        assertEquals("AWAY", bookingState(bookingId));
        assertEquals(LocalDateTime.of(2026, 6, 1, 2, 2), awayStartedAt(bookingId));
        assertEquals(2, countEvents(bookingId, "STATE_AWAY"));
        String version = idempotencyVersionByOperation("AWAY");
        assertTrue(version.startsWith("1:") && version.length() <= 32,
                "AWAY idempotency version is policyVersion:precedingEventId and fits VARCHAR(32)");
    }

    @Test
    void terminalBookingRejectsNewAwayAndReturnKeysButReplaysTheOriginalReturnKey() throws Exception {
        long bookingId = createAndCheckIn(USER);
        String returnKey = UUID.randomUUID().toString();
        performAction(bookingId, "away", USER, UUID.randomUUID().toString());
        MvcResult firstReturn = performAction(bookingId, "return", USER, returnKey);
        String firstReturnBody = firstReturn.getResponse().getContentAsString();
        performAction(bookingId, "release", USER, UUID.randomUUID().toString());
        assertEquals("FINISHED", bookingState(bookingId));
        int stateEvents = countEvents(bookingId, "STATE_AWAY") + countEvents(bookingId, "STATE_IN_USE");

        MvcResult away = performAction(bookingId, "away", USER, UUID.randomUUID().toString());
        assertEquals(409, away.getResponse().getStatus(),
                "a terminal booking must not replay an old AWAY snapshot");
        assertEquals("BOOKING_STATE_CONFLICT", problemCode(away));
        MvcResult returned = performAction(bookingId, "return", USER, UUID.randomUUID().toString());
        assertEquals(409, returned.getResponse().getStatus(),
                "a terminal booking must not replay an old RETURN snapshot");
        assertEquals("BOOKING_STATE_CONFLICT", problemCode(returned));

        MvcResult replay = performAction(bookingId, "return", USER, returnKey);
        assertEquals("true", replay.getResponse().getHeader("Idempotent-Replay"));
        assertEquals(firstReturnBody, replay.getResponse().getContentAsString(),
                "the original client key still replays its first immutable snapshot");
        assertEquals("FINISHED", bookingState(bookingId));
        assertEquals(stateEvents,
                countEvents(bookingId, "STATE_AWAY") + countEvents(bookingId, "STATE_IN_USE"));
    }

    @Test
    void checkedInBookingCannotReturnBeforeAnyAway() throws Exception {
        long bookingId = createAndCheckIn(USER);
        String key = UUID.randomUUID().toString();

        MvcResult result = performAction(bookingId, "return", USER, key);

        assertEquals(409, result.getResponse().getStatus());
        assertEquals("BOOKING_STATE_CONFLICT", problemCode(result));
        assertEquals("IN_USE", bookingState(bookingId));
        assertNull(awayStartedAt(bookingId));
        assertEquals(0, countEvents(bookingId, "STATE_AWAY"));
        assertEquals(0, idempotencyRows(key));
    }

    @Test
    void awayWithoutCurrentInUseEventRejectsInsteadOfGuessingAnAnchor() throws Exception {
        long bookingId = createAndCheckIn(USER);
        jdbcTemplate.update(
                "DELETE FROM booking_event WHERE booking_id = ? AND event = 'STATE_IN_USE'", bookingId);
        String key = UUID.randomUUID().toString();

        MvcResult result = performAction(bookingId, "away", USER, key);

        assertEquals(409, result.getResponse().getStatus());
        assertEquals("BOOKING_STATE_CONFLICT", problemCode(result));
        assertEquals("IN_USE", bookingState(bookingId));
        assertEquals(0, countEvents(bookingId, "STATE_AWAY"));
        assertEquals(0, idempotencyRows(key));
    }

    @Test
    void anotherUserCannotTransitionOrLearnWhetherAnAnchorExists() throws Exception {
        long bookingId = createAndCheckIn(USER);
        String key = UUID.randomUUID().toString();

        MvcResult result = performAction(bookingId, "away", "other-user", key);

        assertEquals(403, result.getResponse().getStatus());
        assertEquals("FORBIDDEN", problemCode(result));
        assertEquals("IN_USE", bookingState(bookingId));
        assertEquals(0, countEvents(bookingId, "STATE_AWAY"));
        assertEquals(0, idempotencyRows(key));
    }

    @Test
    void checkInAndSettlementKeepTheirPolicyVersionIdempotencyTuple() throws Exception {
        String releaseKey = UUID.randomUUID().toString();
        long bookingId = createAndCheckIn(USER);
        performAction(bookingId, "away", USER, UUID.randomUUID().toString());
        performAction(bookingId, "return", USER, UUID.randomUUID().toString());

        MvcResult release = performAction(bookingId, "release", USER, releaseKey);

        assertEquals(200, release.getResponse().getStatus());
        assertEquals("1", idempotencyVersionByOperation("CHECK_IN"),
                "CHECK_IN idempotency tuple stays policyVersion");
        assertEquals("1", idempotencyVersionByOperation("CHECK_OUT"),
                "settlement idempotency tuple stays policyVersion");
        MvcResult replay = performAction(bookingId, "release", USER, releaseKey);
        assertEquals("true", replay.getResponse().getHeader("Idempotent-Replay"));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM credit_ledger WHERE booking_id = ?", Integer.class,
                Long.toString(bookingId)));
        assertEquals(1, countEvents(bookingId, "STATE_FINISHED"),
                "replaying a settlement key must not append a second settlement event");
    }

    private long createAndCheckIn(String user) throws Exception {
        String createKey = UUID.randomUUID().toString();
        String checkInKey = UUID.randomUUID().toString();
        mockMvc.perform(post("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:" + user)
                        .header("Idempotency-Key", createKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"seat_id":"%s","slot_start":"2026-06-01T02:00:00Z","duration_minutes":120}
                                """.formatted(PublicIds.seat(seatId))))
                .andExpect(status().isCreated());
        long bookingId = jdbcTemplate.queryForObject(
                "SELECT id FROM booking WHERE user_id = ?", Long.class, user);
        String seatCode = seatCodeVerifier.issue(bookingId, seatId, clock.instant().plusSeconds(900));
        mockMvc.perform(post("/api/v1/bookings/" + PublicIds.booking(bookingId) + "/check-in")
                        .header("Authorization", "Bearer STUDENT:" + user)
                        .header("Idempotency-Key", checkInKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"seat_code":"%s"}
                                """.formatted(seatCode)))
                .andExpect(status().isOk());
        return bookingId;
    }

    private MvcResult performAction(long bookingId, String action, String user, String key)
            throws Exception {
        return mockMvc.perform(post("/api/v1/bookings/" + PublicIds.booking(bookingId) + "/" + action)
                        .header("Authorization", "Bearer STUDENT:" + user)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON))
                .andReturn();
    }

    private String problemCode(MvcResult result) throws Exception {
        return com.jayway.jsonpath.JsonPath.read(
                result.getResponse().getContentAsString(), "$.code");
    }

    private long latestEventId(long bookingId, String event) {
        return jdbcTemplate.queryForObject(
                "SELECT MAX(id) FROM booking_event WHERE booking_id = ? AND event = ?",
                Long.class,
                bookingId,
                event);
    }

    private String idempotencyVersionByOperation(String operation) {
        return jdbcTemplate.queryForObject(
                "SELECT version FROM idempotency WHERE op = ? ORDER BY id DESC LIMIT 1",
                String.class,
                operation);
    }

    private int idempotencyRows(String clientKey) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM idempotency WHERE client_key = ?", Integer.class, clientKey);
    }

    private void setNow(String instant) {
        ((MutableClock) clock).setInstant(Instant.parse(instant));
    }

    private String bookingState(long bookingId) {
        return jdbcTemplate.queryForObject("SELECT state FROM booking WHERE id = ?", String.class, bookingId);
    }

    private LocalDateTime awayStartedAt(long bookingId) {
        return jdbcTemplate.queryForObject(
                "SELECT away_started_at FROM booking WHERE id = ?", LocalDateTime.class, bookingId);
    }

    private int countEvents(long bookingId, String event) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM booking_event WHERE booking_id = ? AND event = ?",
                Integer.class,
                bookingId,
                event);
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

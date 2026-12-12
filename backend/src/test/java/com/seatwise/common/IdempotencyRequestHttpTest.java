package com.seatwise.booking;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.seatwise.common.PublicIds;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Black-box HTTP checks that an Idempotency-Key identifies one request (actor + operation +
 * resource + body meaning), not the booking's current state. The first request of a key owns the
 * replay snapshot; a reused key with a different actor, resource or body must be rejected without
 * repeating side effects.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:idempotency-request-http;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(IdempotencyRequestHttpTest.ClockConfig.class)
class IdempotencyRequestHttpTest {

    private static final Instant NOW = Instant.parse("2026-06-01T03:00:00Z");
    private static final OffsetDateTime SLOT_START = OffsetDateTime.parse("2026-06-01T03:00:00Z");
    private static final String OWNER = "STUDENT:student-owner";
    private static final String OTHER_STUDENT = "STUDENT:student-other";
    private static final String ADMIN = "ADMIN:admin-1";
    private static final String OTHER_ADMIN = "ADMIN:admin-2";
    private static final String REASON = "设备维修";
    private static final String POLICY_PARAMS = """
            {"grace_period_minutes":15,"away_timeout_minutes":30,\
            "max_booking_minutes":{"single":240,"daily":480},"credit_threshold":60,\
            "oversell_ratio_max":0.05,"waitlist_capacity_per_slot":20,\
            "waitlist_confirm_timeout_minutes":10,\
            "credit_priority_tiers":[{"min_score":95,"advance_booking_hours":72},\
            {"min_score":85,"advance_booking_hours":48}],"peak_rotation_interval_minutes":120,\
            "credit_rule_deltas":{"R_NO_SHOW":-5,"R_AWAY_TIMEOUT":-2,"R_CHECK_OUT":1,\
            "R_SESSION_END":0,"R_USER_CANCEL":0}}""";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private BookingEngineService bookingEngineService;

    @Autowired
    private SeatCodeVerifier seatCodeVerifier;

    @Autowired
    private JdbcTemplate jdbc;

    private long seatId;
    private long otherSeatId;

    @BeforeEach
    void resetDatabase() {
        // H2 in MySQL mode has no UTC_TIMESTAMP(), which PolicyRepository.activate() uses; the
        // alias keeps policy activation on its real code path instead of failing with a 500.
        jdbc.execute("CREATE ALIAS IF NOT EXISTS UTC_TIMESTAMP FOR \"java.time.Instant.now\"");
        jdbc.update("DELETE FROM audit");
        jdbc.update("DELETE FROM booking_rate_limit_bucket");
        jdbc.update("DELETE FROM idempotency_lock");
        jdbc.update("DELETE FROM idempotency");
        jdbc.update("DELETE FROM booking_event");
        jdbc.update("DELETE FROM credit_ledger");
        jdbc.update("DELETE FROM waiting_list_entry");
        jdbc.update("DELETE FROM booking");
        jdbc.update("DELETE FROM seat");
        jdbc.update("DELETE FROM zone");
        jdbc.update("DELETE FROM policy_version");
        jdbc.update("INSERT INTO zone (id, name, open_from, open_to) VALUES ('east', 'East', '08:00', '22:00')");
        jdbc.update("INSERT INTO seat (zone_id, label, status) VALUES ('east', 'E-01', 'ACTIVE')");
        jdbc.update("INSERT INTO seat (zone_id, label, status) VALUES ('east', 'E-02', 'ACTIVE')");
        seatId = jdbc.queryForObject("SELECT id FROM seat WHERE label = 'E-01'", Long.class);
        otherSeatId = jdbc.queryForObject("SELECT id FROM seat WHERE label = 'E-02'", Long.class);
        jdbc.update("""
                INSERT INTO policy_version (version, params, status, operator, reason)
                VALUES (1, ?, 'ACTIVE', 'system', '基线')
                """, POLICY_PARAMS);
    }

    @Test
    void currentStateIsNotPartOfTheRequestIdentity() throws Exception {
        String key = UUID.randomUUID().toString();
        MvcResult first = create(OWNER, key, bookingBody(seatId, "2026-06-01T03:00:00Z", 60))
                .andExpect(status().isCreated())
                .andReturn();
        long bookingId = jdbc.queryForObject("SELECT id FROM booking", Long.class);

        cancel(OWNER, bookingId, UUID.randomUUID().toString()).andExpect(status().isOk());
        assertEquals("CANCELLED", bookingState(bookingId));

        MvcResult replay = create(OWNER, key, bookingBody(seatId, "2026-06-01T03:00:00Z", 60))
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replay", "true"))
                .andExpect(jsonPath("$.state").value("PENDING_CHECKIN"))
                .andReturn();
        assertEquals(body(first), body(replay));
        assertEquals(1, count("booking"));
    }

    @ParameterizedTest(name = "a changed {0} is rejected")
    @ValueSource(strings = {"duration", "seat", "slot start"})
    void createRejectsTheSameKeyWithADifferentRequest(String changedField) throws Exception {
        String key = UUID.randomUUID().toString();
        create(OWNER, key, bookingBody(seatId, "2026-06-01T03:00:00Z", 60))
                .andExpect(status().isCreated());

        String changedBody = switch (changedField) {
            case "duration" -> bookingBody(seatId, "2026-06-01T03:00:00Z", 90);
            case "seat" -> bookingBody(otherSeatId, "2026-06-01T03:00:00Z", 60);
            default -> bookingBody(seatId, "2026-06-01T03:30:00Z", 60);
        };

        create(OWNER, key, changedBody)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(header().doesNotExist("Idempotent-Replay"));

        assertEquals(1, count("booking"));
        assertEquals(1, count("booking_event"));
    }

    @Test
    void createReplaysAcrossEquivalentOffsetSpellings() throws Exception {
        String key = UUID.randomUUID().toString();
        MvcResult first = create(OWNER, key, bookingBody(seatId, "2026-06-01T11:00:00+08:00", 60))
                .andExpect(status().isCreated())
                .andReturn();

        MvcResult replay = create(OWNER, key, bookingBody(seatId, "2026-06-01T03:00:00Z", 60))
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replay", "true"))
                .andReturn();

        assertEquals(body(first), body(replay));
        assertEquals(1, count("booking"));
        assertEquals(1, count("booking_event"));
    }

    @Test
    void createReplaysWhenOnlyJsonWhitespaceAndUnknownFieldsDiffer() throws Exception {
        String key = UUID.randomUUID().toString();
        MvcResult first = create(OWNER, key, bookingBody(seatId, "2026-06-01T03:00:00Z", 60))
                .andExpect(status().isCreated())
                .andReturn();

        String reformatted = """
                {
                  "unknown_field" : "ignored",
                  "slot_start" : "2026-06-01T03:00:00Z",
                  "seat_id" : "st_%d",
                  "duration_minutes" : 60
                }
                """.formatted(seatId);
        MvcResult replay = create(OWNER, key, reformatted)
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replay", "true"))
                .andReturn();

        assertEquals(body(first), body(replay));
        assertEquals(1, count("booking"));
    }

    @Test
    void rejectedRequestDoesNotBurnTheKeyAndCancelIsNotRateLimited() throws Exception {
        String key = UUID.randomUUID().toString();
        assertEquals(0L, rateHits());

        create(OWNER, key, bookingBody(seatId, "2026-06-01T03:00:00Z", 45))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        assertEquals(0, idempotencyRows(key));
        assertEquals(0, count("booking"));
        assertEquals(2L, rateHits());

        create(OWNER, key, bookingBody(seatId, "2026-06-01T03:00:00Z", 60))
                .andExpect(status().isCreated())
                .andExpect(header().doesNotExist("Idempotent-Replay"));
        assertEquals(1, idempotencyRows(key));
        assertEquals(1, count("booking"));
        assertEquals(4L, rateHits());

        long bookingId = jdbc.queryForObject("SELECT id FROM booking", Long.class);
        cancel(OWNER, bookingId, UUID.randomUUID().toString()).andExpect(status().isOk());
        assertEquals(4L, rateHits());
    }

    @Test
    void checkInRejectsTheSameKeyWithADifferentSeatCode() throws Exception {
        long bookingId = bookFor("student-owner", seatId, SLOT_START, 60);
        String path = "/api/v1/bookings/" + PublicIds.booking(bookingId) + "/check-in";
        String key = UUID.randomUUID().toString();
        String seatCode = seatCodeVerifier.issue(bookingId, seatId, NOW.plusSeconds(3600));
        MvcResult first = send(OWNER, path, key, seatCodeBody(seatCode))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("IN_USE"))
                .andReturn();

        String otherSeatCode = seatCodeVerifier.issue(bookingId, seatId, NOW.plusSeconds(7200));
        send(OWNER, path, key, seatCodeBody(otherSeatCode))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(header().doesNotExist("Idempotent-Replay"));

        assertEquals("IN_USE", bookingState(bookingId));
        assertEquals(2, count("booking_event"));
        assertEquals(1, idempotencyRows(key));

        MvcResult replay = send(OWNER, path, key, seatCodeBody(seatCode))
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replay", "true"))
                .andReturn();
        assertEquals(body(first), body(replay));
        assertEquals(2, count("booking_event"));
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Transition.class)
    void transitionRejectsAnotherStudentReplayingTheSameKey(Transition transition) throws Exception {
        long bookingId = bookFor("student-owner", seatId, SLOT_START, 60);
        if (transition != Transition.USER_CANCEL) {
            checkInOwner(bookingId);
        }
        if (transition == Transition.RETURN) {
            send(OWNER, transitionPath(bookingId, Transition.AWAY), UUID.randomUUID().toString(), null)
                    .andExpect(status().isOk());
        }
        String path = transitionPath(bookingId, transition);
        String key = UUID.randomUUID().toString();
        send(OWNER, path, key, null)
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Idempotent-Replay"));

        String stateAfterFirst = bookingState(bookingId);
        int eventsAfterFirst = count("booking_event");
        int idempotencyAfterFirst = count("idempotency");
        int auditsAfterFirst = count("audit");

        send(OTHER_STUDENT, path, key, null)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"))
                .andExpect(header().doesNotExist("Idempotent-Replay"))
                .andExpect(content().string(not(containsString("student-owner"))))
                .andExpect(content().string(not(containsString("E-01"))));

        assertEquals(stateAfterFirst, bookingState(bookingId));
        assertEquals(eventsAfterFirst, count("booking_event"));
        assertEquals(idempotencyAfterFirst, count("idempotency"));
        assertEquals(auditsAfterFirst, count("audit"));
    }

    @Test
    void reusingAKeyForAnotherBookingIsRejected() throws Exception {
        long first = bookFor("student-owner", seatId, SLOT_START, 60);
        String key = UUID.randomUUID().toString();
        cancel(OWNER, first, key).andExpect(status().isOk());

        long second = bookFor("student-owner", seatId, SLOT_START.plusHours(2), 60);
        cancel(OWNER, second, key)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(header().doesNotExist("Idempotent-Replay"));

        assertEquals("CANCELLED", bookingState(first));
        assertEquals("PENDING_CHECKIN", bookingState(second));
    }

    @Test
    void differentClientKeyReplaysTheFirstSnapshotThenRejectsAChangedBody() throws Exception {
        String firstKey = UUID.randomUUID().toString();
        MvcResult first = create(OWNER, firstKey, bookingBody(seatId, "2026-06-01T03:00:00Z", 60))
                .andExpect(status().isCreated())
                .andReturn();
        long bookingId = jdbc.queryForObject("SELECT id FROM booking", Long.class);

        String secondKey = UUID.randomUUID().toString();
        MvcResult replayed = create(OWNER, secondKey, bookingBody(seatId, "2026-06-01T03:00:00Z", 90))
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replay", "true"))
                .andReturn();
        assertEquals(body(first), body(replayed));
        assertEquals(1, count("booking"));
        assertEquals(bookingId, jdbc.queryForObject("SELECT id FROM booking", Long.class));

        create(OWNER, secondKey, bookingBody(otherSeatId, "2026-06-01T03:00:00Z", 90))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(header().doesNotExist("Idempotent-Replay"));

        assertEquals(1, count("booking"));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM booking WHERE seat_id = ?", Integer.class, otherSeatId));
    }

    @Test
    void forceReleaseRejectsAnotherAdminReplayingTheSameKey() throws Exception {
        long bookingId = bookFor("student-owner", seatId, SLOT_START, 60);
        String key = UUID.randomUUID().toString();
        forceRelease(ADMIN, bookingId, key, REASON)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("FINISHED"));
        assertEquals(1, count("audit"));

        forceRelease(OTHER_ADMIN, bookingId, key, REASON)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"))
                .andExpect(header().doesNotExist("Idempotent-Replay"));

        assertEquals("FINISHED", bookingState(bookingId));
        assertEquals(1, countSettlements(bookingId));
        assertEquals(1, count("audit"));
    }

    @Test
    void forceReleaseRejectsAChangedReasonForTheSameAdmin() throws Exception {
        long bookingId = bookFor("student-owner", seatId, SLOT_START, 60);
        String key = UUID.randomUUID().toString();
        forceRelease(ADMIN, bookingId, key, REASON)
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Idempotent-Replay"));

        forceRelease(ADMIN, bookingId, key, "其他原因")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(header().doesNotExist("Idempotent-Replay"));

        assertEquals("FINISHED", bookingState(bookingId));
        assertEquals(1, countSettlements(bookingId));
        assertEquals(1, count("audit"));
    }

    @Test
    void waitlistConfirmRejectsAnotherActorReplayingTheSameKey() throws Exception {
        long bookingId = bookFor("student-owner", seatId, SLOT_START, 60);
        long entryId = offerWaitlistEntry("student-owner", bookingId);
        String path = "/api/v1/waitlist/" + PublicIds.waitlist(entryId) + "/confirm";
        String key = UUID.randomUUID().toString();
        MvcResult first = send(OWNER, path, key, null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(PublicIds.booking(bookingId)))
                .andReturn();
        assertEquals("CONFIRMED", waitlistStatus(entryId));
        int idempotencyAfterFirst = count("idempotency");

        send(OTHER_STUDENT, path, key, null)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"))
                .andExpect(header().doesNotExist("Idempotent-Replay"))
                .andExpect(content().string(not(containsString("student-owner"))));
        assertEquals(idempotencyAfterFirst, count("idempotency"));

        MvcResult replay = send(OWNER, path, key, null)
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replay", "true"))
                .andReturn();
        assertEquals(body(first), body(replay));
    }

    @Test
    void waitlistConfirmRejectsAChangedEntryForTheSameOwner() throws Exception {
        long bookingId = bookFor("student-owner", seatId, SLOT_START, 60);
        long firstEntry = offerWaitlistEntry("student-owner", bookingId);
        String key = UUID.randomUUID().toString();
        send(OWNER, "/api/v1/waitlist/" + PublicIds.waitlist(firstEntry) + "/confirm", key, null)
                .andExpect(status().isOk());

        long secondEntry = offerWaitlistEntry("student-owner", bookingId);
        send(OWNER, "/api/v1/waitlist/" + PublicIds.waitlist(secondEntry) + "/confirm", key, null)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(header().doesNotExist("Idempotent-Replay"));

        assertEquals("CONFIRMED", waitlistStatus(firstEntry));
        assertEquals("OFFERED", waitlistStatus(secondEntry));
    }

    @Test
    void policyActivateRejectsAnotherAdminReplayingTheSameKey() throws Exception {
        insertDraftPolicy(2);
        String key = UUID.randomUUID().toString();
        activatePolicy(ADMIN, 2, key, REASON)
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Idempotent-Replay"));
        assertEquals("ACTIVE", policyStatus(2));
        assertEquals("RETIRED", policyStatus(1));
        assertEquals(1, count("audit"));

        activatePolicy(OTHER_ADMIN, 2, key, REASON)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"))
                .andExpect(header().doesNotExist("Idempotent-Replay"));

        assertEquals("ACTIVE", policyStatus(2));
        assertEquals("RETIRED", policyStatus(1));
        assertEquals(1, count("audit"));
    }

    @Test
    void policyActivateRejectsAChangedReasonForTheSameAdmin() throws Exception {
        insertDraftPolicy(2);
        String key = UUID.randomUUID().toString();
        activatePolicy(ADMIN, 2, key, "启用 2")
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Idempotent-Replay"));

        activatePolicy(ADMIN, 2, key, "另一个原因")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(header().doesNotExist("Idempotent-Replay"));

        assertEquals("ACTIVE", policyStatus(2));
        assertEquals(1, count("audit"));
    }

    @Test
    void policyActivateRejectsTheSameKeyForAnotherVersion() throws Exception {
        insertDraftPolicy(2);
        String key = UUID.randomUUID().toString();
        activatePolicy(ADMIN, 2, key, REASON)
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Idempotent-Replay"));

        activatePolicy(ADMIN, 1, key, REASON)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(header().doesNotExist("Idempotent-Replay"));

        assertEquals("ACTIVE", policyStatus(2));
        assertEquals("RETIRED", policyStatus(1));
        assertEquals(1, count("audit"));
    }

    private enum Transition {
        AWAY("/away"),
        RETURN("/return"),
        CHECK_OUT("/release"),
        USER_CANCEL("/cancel");

        private final String suffix;

        Transition(String suffix) {
            this.suffix = suffix;
        }
    }

    private static String transitionPath(long bookingId, Transition transition) {
        return "/api/v1/bookings/" + PublicIds.booking(bookingId) + transition.suffix;
    }

    private ResultActions create(String actor, String key, String json) throws Exception {
        return send(actor, "/api/v1/bookings", key, json);
    }

    private ResultActions cancel(String actor, long bookingId, String key) throws Exception {
        return send(actor, transitionPath(bookingId, Transition.USER_CANCEL), key, null);
    }

    private ResultActions forceRelease(String actor, long bookingId, String key, String reason)
            throws Exception {
        return send(actor, "/api/v1/admin/bookings/" + PublicIds.booking(bookingId) + "/force-release",
                key, "{\"reason\":\"" + reason + "\",\"confirm\":true}");
    }

    private ResultActions activatePolicy(String actor, int version, String key, String reason)
            throws Exception {
        return send(actor, "/api/v1/policies/" + version + "/activate", key,
                "{\"reason\":\"" + reason + "\",\"confirm\":true}");
    }

    private ResultActions send(String actor, String path, String key, String json) throws Exception {
        MockHttpServletRequestBuilder builder = post(path)
                .header("Authorization", "Bearer " + actor)
                .header("Idempotency-Key", key);
        if (json != null) {
            builder = builder.contentType(MediaType.APPLICATION_JSON).content(json);
        }
        return mockMvc.perform(builder);
    }

    private void checkInOwner(long bookingId) throws Exception {
        String seatCode = seatCodeVerifier.issue(bookingId, seatId, NOW.plusSeconds(3600));
        send(OWNER, "/api/v1/bookings/" + PublicIds.booking(bookingId) + "/check-in",
                UUID.randomUUID().toString(), seatCodeBody(seatCode))
                .andExpect(status().isOk());
    }

    private long bookFor(String userId, long seat, OffsetDateTime start, int minutes) {
        return bookingEngineService.create(
                userId, seat, start, minutes, UUID.randomUUID().toString()).id();
    }

    private long offerWaitlistEntry(String userId, long bookingId) {
        jdbc.update("""
                INSERT INTO waiting_list_entry (zone_id, slot_start, slot_end, user_id, priority,
                        status, offered_booking_id, expires_at)
                VALUES ('east', ?, ?, ?, 0, 'OFFERED', ?, ?)
                """,
                Timestamp.valueOf(LocalDateTime.ofInstant(SLOT_START.toInstant(), ZoneOffset.UTC)),
                Timestamp.valueOf(LocalDateTime.ofInstant(SLOT_START.plusHours(1).toInstant(), ZoneOffset.UTC)),
                userId,
                bookingId,
                Timestamp.valueOf(LocalDateTime.of(2099, 1, 1, 0, 0)));
        return jdbc.queryForObject("SELECT MAX(id) FROM waiting_list_entry", Long.class);
    }

    private void insertDraftPolicy(int version) {
        jdbc.update("""
                INSERT INTO policy_version (version, params, status, operator, reason)
                VALUES (?, ?, 'DRAFT', 'system', 'draft')
                """, version, POLICY_PARAMS);
    }

    private static String bookingBody(long seat, String slotStart, int durationMinutes) {
        return "{\"seat_id\":\"%s\",\"slot_start\":\"%s\",\"duration_minutes\":%d}"
                .formatted(PublicIds.seat(seat), slotStart, durationMinutes);
    }

    private static String seatCodeBody(String seatCode) {
        return "{\"seat_code\":\"" + seatCode + "\"}";
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private String bookingState(long bookingId) {
        return jdbc.queryForObject("SELECT state FROM booking WHERE id = ?", String.class, bookingId);
    }

    private String waitlistStatus(long entryId) {
        return jdbc.queryForObject(
                "SELECT status FROM waiting_list_entry WHERE id = ?", String.class, entryId);
    }

    private String policyStatus(int version) {
        return jdbc.queryForObject(
                "SELECT status FROM policy_version WHERE version = ?", String.class, version);
    }

    private int idempotencyRows(String clientKey) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM idempotency WHERE client_key = ?", Integer.class, clientKey);
    }

    private long rateHits() {
        Long hits = jdbc.queryForObject(
                "SELECT COALESCE(SUM(hits), 0) FROM booking_rate_limit_bucket", Long.class);
        return hits == null ? 0L : hits;
    }

    private int countSettlements(long bookingId) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM booking_event WHERE booking_id = ? AND event = 'SETTLED_FORCED_RELEASE'",
                Integer.class, bookingId);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    @TestConfiguration
    static class ClockConfig {

        @Bean
        @Primary
        Clock clock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }
}

package com.seatwise.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:legacy-idempotency;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class LegacyIdempotencyHttpTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private long seatId;
    private OffsetDateTime start;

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
        start = LocalDate.now(ZoneOffset.UTC).plusDays(1).atTime(1, 0).atOffset(ZoneOffset.UTC);
    }

    @Test
    void legacyBookingReplayReturns409WithoutReplayHeaderOrNewEffects() throws Exception {
        long bookingId = insertBooking("legacy-user");
        String key = UUID.randomUUID().toString();
        insertLegacyRow(key, "legacy-user:" + seatId + ":" + local(start), "CREATE", "1",
                Long.toString(bookingId));
        int events = count("booking_event");
        int ledger = count("credit_ledger");

        mockMvc.perform(post("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:legacy-user")
                        .header("Idempotency-Key", key)
                        .contentType("application/json")
                        .content("""
                                {"seat_id":"st_%d","slot_start":"%s","duration_minutes":60}
                                """.formatted(seatId, start)))
                .andExpect(status().isConflict())
                .andExpect(header().doesNotExist("Idempotent-Replay"))
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_RESULT_UNAVAILABLE"))
                .andExpect(jsonPath("$.title").value("首次响应结果不可用"));

        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM booking", Integer.class));
        assertEquals(events, count("booking_event"));
        assertEquals(ledger, count("credit_ledger"));
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM idempotency_lock", Integer.class));
        assertEquals(true, jdbcTemplate.queryForObject(
                "SELECT legacy_response FROM idempotency WHERE client_key = ?", Boolean.class, key));
    }

    @Test
    void legacyBookingReplayWithMissingResultRefReturns409WithoutSideEffects() throws Exception {
        long bookingId = insertBooking("legacy-user");
        String key = UUID.randomUUID().toString();
        insertLegacyRow(key, "legacy-user:" + seatId + ":" + local(start), "CREATE", "1", null);
        int events = count("booking_event");
        int ledger = count("credit_ledger");

        mockMvc.perform(post("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:legacy-user")
                        .header("Idempotency-Key", key)
                        .contentType("application/json")
                        .content("""
                                {"seat_id":"st_%d","slot_start":"%s","duration_minutes":60}
                                """.formatted(seatId, start)))
                .andExpect(status().isConflict())
                .andExpect(header().doesNotExist("Idempotent-Replay"))
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_RESULT_UNAVAILABLE"));

        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM booking", Integer.class));
        assertEquals(events, count("booking_event"));
        assertEquals(ledger, count("credit_ledger"));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM idempotency WHERE client_key = ?", Integer.class, key));
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM idempotency_lock", Integer.class));
    }

    @Test
    void legacyWaitlistReplayReturns409WithoutConfirmingTheOffer() throws Exception {
        long bookingId = insertBooking("waitlist-user");
        jdbcTemplate.update("""
                INSERT INTO waiting_list_entry
                    (zone_id, slot_start, slot_end, user_id, status, offered_booking_id, expires_at)
                VALUES ('east', ?, ?, 'waitlist-user', 'OFFERED', ?, ?)
                """, local(start), local(start.plusMinutes(60)), bookingId,
                LocalDateTime.now(ZoneOffset.UTC).plusMinutes(10));
        long entryId = jdbcTemplate.queryForObject(
                "SELECT MAX(id) FROM waiting_list_entry", Long.class);
        String key = UUID.randomUUID().toString();
        insertLegacyRow(key, Long.toString(entryId), "CONFIRM", "1", Long.toString(bookingId));

        mockMvc.perform(post("/api/v1/waitlist/wl_" + entryId + "/confirm")
                        .header("Authorization", "Bearer STUDENT:waitlist-user")
                        .header("Idempotency-Key", key))
                .andExpect(status().isConflict())
                .andExpect(header().doesNotExist("Idempotent-Replay"))
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_RESULT_UNAVAILABLE"));

        assertEquals("OFFERED", jdbcTemplate.queryForObject(
                "SELECT status FROM waiting_list_entry WHERE id = ?", String.class, entryId));
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM idempotency_lock", Integer.class));
    }

    @Test
    void legacyPolicyActivationReplayReturns409WithoutSideEffects() throws Exception {
        String key = UUID.randomUUID().toString();
        insertLegacyRow(key, key, "ACTIVATE", "1", "policy:1");
        int audit = count("audit");

        mockMvc.perform(post("/api/v1/policies/1/activate")
                        .header("Authorization", "Bearer ADMIN:admin")
                        .header("Idempotency-Key", key)
                        .contentType("application/json")
                        .content("{\"reason\":\"retry\",\"confirm\":true}"))
                .andExpect(status().isConflict())
                .andExpect(header().doesNotExist("Idempotent-Replay"))
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_RESULT_UNAVAILABLE"));

        assertEquals("ACTIVE", jdbcTemplate.queryForObject(
                "SELECT status FROM policy_version WHERE version = 1", String.class));
        assertEquals(audit, count("audit"));
        assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM idempotency_lock", Integer.class));
    }

    @Test
    void newNonLegacyMissingSnapshotIsInternalWithoutPrivateDetails() throws Exception {
        long bookingId = insertBooking("broken-user");
        String key = UUID.randomUUID().toString();
        jdbcTemplate.update("""
                INSERT INTO idempotency
                    (client_key, business_key, op, version, result_ref, legacy_response)
                VALUES (?, ?, 'CREATE', '1', ?, FALSE)
                """, key, "broken-user:" + seatId + ":" + local(start), Long.toString(bookingId));

        mockMvc.perform(post("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:broken-user")
                        .header("Idempotency-Key", key)
                        .contentType("application/json")
                        .content("""
                                {"seat_id":"st_%d","slot_start":"%s","duration_minutes":60}
                                """.formatted(seatId, start)))
                .andExpect(status().isInternalServerError())
                .andExpect(header().doesNotExist("Idempotent-Replay"))
                .andExpect(jsonPath("$.code").value("INTERNAL"))
                .andExpect(jsonPath("$.detail").value("服务器内部错误"));
    }

    @Test
    void sameKeyFromAnotherActorIsForbiddenWithoutReplay() throws Exception {
        String key = UUID.randomUUID().toString();
        activate(key, "ADMIN:admin", "reason-one");

        mockMvc.perform(post("/api/v1/policies/1/activate")
                        .header("Authorization", "Bearer ADMIN:other-admin")
                        .header("Idempotency-Key", key)
                        .contentType("application/json")
                        .content("{\"reason\":\"reason-one\",\"confirm\":true}"))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist("Idempotent-Replay"))
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    void sameActorWithDifferentSemanticBodyIsRejectedWithoutNewEffects() throws Exception {
        String key = UUID.randomUUID().toString();
        activate(key, "ADMIN:admin", "reason-one");
        int audit = count("audit");

        mockMvc.perform(post("/api/v1/policies/1/activate")
                        .header("Authorization", "Bearer ADMIN:admin")
                        .header("Idempotency-Key", key)
                        .contentType("application/json")
                        .content("{\"reason\":\"reason-two\",\"confirm\":true}"))
                .andExpect(status().isBadRequest())
                .andExpect(header().doesNotExist("Idempotent-Replay"))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors[0].field").value("Idempotency-Key"));

        assertEquals(1, count("idempotency"));
        assertEquals(audit, count("audit"));
    }

    @Test
    void normalFirstResponseIsStillStoredAndReplayed() throws Exception {
        String key = UUID.randomUUID().toString();
        String body = """
                {"seat_id":"st_%d","slot_start":"%s","duration_minutes":60}
                """.formatted(seatId, start);

        mockMvc.perform(post("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:normal-user")
                        .header("Idempotency-Key", key)
                        .contentType("application/json")
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(header().doesNotExist("Idempotent-Replay"));

        mockMvc.perform(post("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:normal-user")
                        .header("Idempotency-Key", key)
                        .contentType("application/json")
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replay", "true"));

        assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM booking", Integer.class));
        assertEquals(false, jdbcTemplate.queryForObject(
                "SELECT legacy_response FROM idempotency WHERE client_key = ?", Boolean.class, key));
    }

    private void activate(String key, String actor, String reason) throws Exception {
        mockMvc.perform(post("/api/v1/policies/1/activate")
                        .header("Authorization", "Bearer " + actor)
                        .header("Idempotency-Key", key)
                        .contentType("application/json")
                        .content("{\"reason\":\"" + reason + "\",\"confirm\":true}"))
                .andExpect(status().isOk());
    }

    private long insertBooking(String user) {
        jdbcTemplate.update("""
                INSERT INTO booking
                    (user_id, seat_id, slot_start, slot_end, state, policy_version,
                     grace_period_minutes, check_in_deadline)
                VALUES (?, ?, ?, ?, 'PENDING_CHECKIN', 1, 15, ?)
                """, user, seatId, local(start), local(start.plusMinutes(60)),
                local(start.plusMinutes(15)));
        return jdbcTemplate.queryForObject("SELECT MAX(id) FROM booking", Long.class);
    }

    private void insertLegacyRow(String key, String businessKey, String op, String version, String resultRef) {
        jdbcTemplate.update("""
                INSERT INTO idempotency
                    (client_key, business_key, op, version, result_ref, legacy_response)
                VALUES (?, ?, ?, ?, ?, TRUE)
                """, key, businessKey, op, version, resultRef);
    }

    private int count(String table) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private static LocalDateTime local(OffsetDateTime value) {
        return LocalDateTime.ofInstant(value.toInstant(), ZoneOffset.UTC);
    }
}

package com.seatwise.booking;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.seatwise.common.PublicIds;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:force-release-http;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(ForceReleaseHttpTest.ClockConfig.class)
class ForceReleaseHttpTest {

    private static final Instant NOW = Instant.parse("2026-06-01T02:00:00Z");
    private static final OffsetDateTime SLOT_START = OffsetDateTime.parse("2026-06-01T03:00:00Z");
    private static final String REASON = "设备维修";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private BookingEngineService bookingEngineService;

    @Autowired
    private JdbcTemplate jdbc;

    private long seatId;

    @BeforeEach
    void resetDatabase() {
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
        jdbc.update("INSERT INTO zone (id, name, open_from, open_to) VALUES ('east', 'East', '08:00', '22:00')");
        jdbc.update("INSERT INTO seat (zone_id, label, status) VALUES ('east', 'E-01', 'ACTIVE')");
        seatId = jdbc.queryForObject("SELECT id FROM seat WHERE label = 'E-01'", Long.class);
    }

    @Test
    void adminReleasesAnotherUsersLiveBookingAndReplaysTheFirstResponse() throws Exception {
        BookingEngineService.BookingRecord booking = createBooking("student-owner");
        String firstKey = UUID.randomUUID().toString();

        MvcResult first = forceRelease("ADMIN", "admin-1", booking.id(), firstKey, true)
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Idempotent-Replay"))
                .andExpect(jsonPath("$.id").value(PublicIds.booking(booking.id())))
                .andExpect(jsonPath("$.state").value("FINISHED"))
                .andExpect(jsonPath("$.settle_reason").value("FORCED_RELEASE"))
                .andExpect(jsonPath("$.release_reason").value(REASON))
                .andReturn();
        String firstBody = first.getResponse().getContentAsString(StandardCharsets.UTF_8);

        assertEquals("FINISHED", bookingState(booking.id()));
        assertEquals(1, countSettlements(booking.id()));
        assertEquals(1, count("audit"));
        assertEquals(0, count("credit_ledger"));

        MvcResult sameKey = forceRelease("ADMIN", "admin-1", booking.id(), firstKey, true)
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replay", "true"))
                .andReturn();
        assertEquals(firstBody, sameKey.getResponse().getContentAsString(StandardCharsets.UTF_8));

        MvcResult differentKey = forceRelease(
                "ADMIN", "admin-1", booking.id(), UUID.randomUUID().toString(), true)
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replay", "true"))
                .andReturn();
        assertEquals(firstBody, differentKey.getResponse().getContentAsString(StandardCharsets.UTF_8));

        assertEquals(1, countSettlements(booking.id()));
        assertEquals(1, count("audit"));
        assertEquals(0, count("credit_ledger"));

        mockMvc.perform(get("/api/v1/bookings/" + PublicIds.booking(booking.id()))
                        .header("Authorization", "Bearer STUDENT:student-owner"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.release_reason").value(REASON));
        mockMvc.perform(get("/api/v1/bookings")
                        .header("Authorization", "Bearer STUDENT:student-owner"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].release_reason").value(REASON));
    }

    @Test
    void nonForcedSettlementKeepsReleaseReasonNull() throws Exception {
        BookingEngineService.BookingRecord booking = createBooking("student-owner");

        mockMvc.perform(post("/api/v1/bookings/" + PublicIds.booking(booking.id()) + "/cancel")
                        .header("Authorization", "Bearer STUDENT:student-owner")
                        .header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("CANCELLED"))
                .andExpect(jsonPath("$.release_reason").value(org.hamcrest.Matchers.nullValue()));

        assertNull(jdbc.queryForObject(
                "SELECT release_reason FROM booking WHERE id = ?", String.class, booking.id()));
    }

    @Test
    void releaseReasonLongerThan500IsRejectedWithoutSideEffects() throws Exception {
        BookingEngineService.BookingRecord booking = createBooking("student-owner");

        mockMvc.perform(post("/api/v1/admin/bookings/" + PublicIds.booking(booking.id()) + "/force-release")
                        .header("Authorization", "Bearer ADMIN:admin-1")
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"" + "x".repeat(501) + "\",\"confirm\":true}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.detail").value("强制释放理由不能超过500个字符"));

        assertEquals("PENDING_CHECKIN", bookingState(booking.id()));
        assertEquals(0, countSettlements(booking.id()));
        assertEquals(0, count("audit"));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM idempotency WHERE op = 'FORCED_RELEASE'", Integer.class));
    }

    @Test
    void auditRecordsTheAdminActorAndReason() throws Exception {
        BookingEngineService.BookingRecord booking = createBooking("student-owner");

        forceRelease("ADMIN", "admin-1", booking.id(), UUID.randomUUID().toString(), true)
                .andExpect(status().isOk());

        Map<String, Object> audit = jdbc.queryForMap(
                "SELECT actor, action, target_type, target_id, reason FROM audit");
        assertEquals("admin-1", audit.get("actor"));
        assertEquals("FORCE_RELEASE_BOOKING", audit.get("action"));
        assertEquals("BOOKING", audit.get("target_type"));
        assertEquals(Long.toString(booking.id()), audit.get("target_id"));
        assertEquals(REASON, audit.get("reason"));
        assertEquals(
                "{\"previous_state\":\"PENDING_CHECKIN\"}",
                jdbc.queryForObject("SELECT payload FROM audit", String.class));
    }

    @Test
    void studentsAndOperatorsAreForbiddenWithoutExposingBookingData() throws Exception {
        BookingEngineService.BookingRecord booking = createBooking("student-owner");

        for (String[] actor : new String[][] {
                {"STUDENT", "student-owner"},
                {"STUDENT", "student-other"},
                {"OPERATOR", "operator-1"}}) {
            forceRelease(actor[0], actor[1], booking.id(), UUID.randomUUID().toString(), true)
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("FORBIDDEN"))
                    .andExpect(jsonPath("$.id").doesNotExist())
                    .andExpect(jsonPath("$.user_id").doesNotExist())
                    .andExpect(jsonPath("$.state").doesNotExist())
                    .andExpect(content().string(not(containsString("student-owner"))))
                    .andExpect(content().string(not(containsString("E-01"))));
        }

        assertEquals("PENDING_CHECKIN", bookingState(booking.id()));
        assertEquals(0, count("audit"));
        assertEquals(0, count("credit_ledger"));
        assertEquals(1, count("booking_event"));
    }

    @Test
    void confirmationAndReasonAreStillRequiredBeforeAnyRelease() throws Exception {
        BookingEngineService.BookingRecord booking = createBooking("student-owner");

        mockMvc.perform(post("/api/v1/admin/bookings/" + PublicIds.booking(booking.id()) + "/force-release")
                        .header("Authorization", "Bearer ADMIN:admin-1")
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"confirm\":true}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        mockMvc.perform(post("/api/v1/admin/bookings/" + PublicIds.booking(booking.id()) + "/force-release")
                        .header("Authorization", "Bearer ADMIN:admin-1")
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"" + REASON + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CONFIRMATION_REQUIRED"));

        assertEquals("PENDING_CHECKIN", bookingState(booking.id()));
        assertEquals(0, countSettlements(booking.id()));
        assertEquals(0, count("audit"));

        forceRelease("ADMIN", "admin-1", booking.id(), UUID.randomUUID().toString(), true)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("FINISHED"));

        assertEquals("FINISHED", bookingState(booking.id()));
        assertEquals(1, countSettlements(booking.id()));
        assertEquals(1, count("audit"));
    }

    private BookingEngineService.BookingRecord createBooking(String userId) {
        return bookingEngineService.create(
                userId, seatId, SLOT_START, 60, UUID.randomUUID().toString());
    }

    private ResultActions forceRelease(
            String role,
            String actor,
            long bookingId,
            String idempotencyKey,
            boolean confirm) throws Exception {
        return mockMvc.perform(post("/api/v1/admin/bookings/" + PublicIds.booking(bookingId) + "/force-release")
                .header("Authorization", "Bearer " + role + ":" + actor)
                .header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"" + REASON + "\",\"confirm\":" + confirm + "}"));
    }

    private String bookingState(long bookingId) {
        return jdbc.queryForObject(
                "SELECT state FROM booking WHERE id = ?", String.class, bookingId);
    }

    private int countSettlements(long bookingId) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM booking_event WHERE booking_id = ? AND event = 'SETTLED_FORCED_RELEASE'",
                Integer.class,
                bookingId);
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

package com.seatwise.booking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.seatwise.auth.PasswordHasher;
import com.seatwise.common.PublicIds;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:device-check-in-http;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(CheckInHttpTest.ClockConfig.class)
class DeviceCheckInHttpTest {

    private static final LocalDateTime SLOT_START = LocalDateTime.parse("2026-06-01T03:00:00");
    private static final String DEVICE_SECRET = "device-secret-1";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private Clock clock;

    @Autowired
    private SeatCodeVerifier seatCodeVerifier;

    private long eastSeat1;
    private long eastSeat2;
    private long westSeat1;
    private long eastBooking;
    private long westBooking;

    @BeforeEach
    void resetDatabase() {
        jdbc.update("DELETE FROM booking_rate_limit_bucket");
        jdbc.update("DELETE FROM idempotency_lock");
        jdbc.update("DELETE FROM idempotency");
        jdbc.update("DELETE FROM booking_event");
        jdbc.update("DELETE FROM credit_ledger");
        jdbc.update("DELETE FROM waiting_list_entry");
        jdbc.update("DELETE FROM booking");
        jdbc.update("DELETE FROM device_session");
        jdbc.update("DELETE FROM device");
        jdbc.update("DELETE FROM audit");
        jdbc.update("DELETE FROM seat");
        jdbc.update("DELETE FROM zone");
        jdbc.update("INSERT INTO zone (id, name, open_from, open_to) VALUES ('east', 'East', '08:00', '22:00')");
        jdbc.update("INSERT INTO zone (id, name, open_from, open_to) VALUES ('west', 'West', '08:00', '22:00')");
        jdbc.update("INSERT INTO seat (zone_id, label, status) VALUES ('east', 'E-01', 'ACTIVE')");
        jdbc.update("INSERT INTO seat (zone_id, label, status) VALUES ('east', 'E-02', 'ACTIVE')");
        jdbc.update("INSERT INTO seat (zone_id, label, status) VALUES ('west', 'W-01', 'ACTIVE')");
        eastSeat1 = jdbc.queryForObject("SELECT id FROM seat WHERE label = 'E-01'", Long.class);
        eastSeat2 = jdbc.queryForObject("SELECT id FROM seat WHERE label = 'E-02'", Long.class);
        westSeat1 = jdbc.queryForObject("SELECT id FROM seat WHERE label = 'W-01'", Long.class);
        jdbc.update("""
                INSERT INTO device (id, device_code, zone_id, secret_hash, enabled)
                VALUES ('dev_east', 'terminal-east', 'east', ?, 1)
                """, PasswordHasher.hash(DEVICE_SECRET));
        jdbc.update("""
                INSERT INTO device (id, device_code, zone_id, secret_hash, enabled)
                VALUES ('dev_west', 'terminal-west', 'west', ?, 1)
                """, PasswordHasher.hash(DEVICE_SECRET));
        eastBooking = insertBooking("student-owner", eastSeat1);
        westBooking = insertBooking("student-west", westSeat1);
        setNow("2026-06-01T03:00:00Z");
    }

    @Test
    void qrCheckInSucceedsAndSameTokenServesMultipleStudentsInZone() throws Exception {
        String qrToken = issueQr("terminal-east", "10.20.0.1");
        long secondEastBooking = insertBooking("student-two", eastSeat2);

        mockMvc.perform(checkIn("student-owner", eastBooking, qrBody(qrToken), key()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("IN_USE"))
                .andExpect(jsonPath("$.zone.id").value("east"))
                .andExpect(header().doesNotExist("Idempotent-Replay"));
        mockMvc.perform(checkIn("student-two", secondEastBooking, qrBody(qrToken), key()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("IN_USE"));

        assertEquals("IN_USE", bookingState(eastBooking));
        assertEquals("IN_USE", bookingState(secondEastBooking));
        assertEquals("PENDING_CHECKIN", bookingState(westBooking));
        assertEquals(2, count("booking_event"));
    }

    @Test
    void expiredQrTokenIsRejectedWithoutSideEffects() throws Exception {
        String qrToken = issueQr("terminal-east", "10.20.0.2");
        setNow("2026-06-01T03:01:01Z");

        mockMvc.perform(checkIn("student-owner", eastBooking, qrBody(qrToken), key()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("QR_TOKEN_EXPIRED"))
                .andExpect(jsonPath("$.detail").value("签到二维码已过期，请重新扫码"));

        assertEquals("PENDING_CHECKIN", bookingState(eastBooking));
        assertEquals(0, count("booking_event"));
        assertEquals(0, count("idempotency"));
    }

    @Test
    void invalidOrWrongTypeQrTokensAreRejected() throws Exception {
        String seatCode = seatCodeVerifier.issue(
                eastBooking, eastSeat1, java.time.Instant.parse("2026-06-01T03:30:00Z"));
        String[] invalidTokens = {
                "not-a-token",
                seatCode,
                "SWQR2.eyJ6b25lIjoiZWFzdCJ9.invalidSignature",
                "SWQR1.eyJ6b25lIjoiZWFzdCJ9.invalidSignature"
        };
        for (String token : invalidTokens) {
            mockMvc.perform(checkIn("student-owner", eastBooking, qrBody(token), key()))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("QR_TOKEN_INVALID"));
        }
        assertEquals("PENDING_CHECKIN", bookingState(eastBooking));
        assertEquals(0, count("booking_event"));
    }

    @Test
    void qrTokenFromAnotherZoneIsRejected() throws Exception {
        String westQr = issueQr("terminal-west", "10.20.0.3");

        mockMvc.perform(checkIn("student-owner", eastBooking, qrBody(westQr), key()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("QR_TOKEN_ZONE_MISMATCH"))
                .andExpect(jsonPath("$.detail").value("签到二维码不属于该预约区域"));

        assertEquals("PENDING_CHECKIN", bookingState(eastBooking));
        assertEquals(0, count("booking_event"));
    }

    @Test
    void bothOrNeitherCredentialIsRejected() throws Exception {
        String qrToken = issueQr("terminal-east", "10.20.0.4");
        String seatCode = seatCodeVerifier.issue(
                eastBooking, eastSeat1, java.time.Instant.parse("2026-06-01T03:30:00Z"));

        mockMvc.perform(checkIn("student-owner", eastBooking,
                        "{\"seat_code\":\"" + seatCode + "\",\"qr_token\":\"" + qrToken + "\"}", key()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.detail")
                        .value("seat_code and qr_token cannot both be provided"));
        mockMvc.perform(checkIn("student-owner", eastBooking, "{}", key()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.detail").value("seat_code or qr_token is required"));
        mockMvc.perform(checkIn("student-owner", eastBooking,
                        "{\"seat_code\":\" \",\"qr_token\":\"\"}", key()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        assertEquals("PENDING_CHECKIN", bookingState(eastBooking));
        assertEquals(0, count("booking_event"));
    }

    @Test
    void ownerMismatchIsForbiddenEvenWithValidQr() throws Exception {
        String qrToken = issueQr("terminal-east", "10.20.0.5");

        mockMvc.perform(checkIn("student-intruder", eastBooking, qrBody(qrToken), key()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"))
                .andExpect(jsonPath("$.detail").value("Booking belongs to another user"));

        assertEquals("PENDING_CHECKIN", bookingState(eastBooking));
        assertEquals(0, count("booking_event"));
    }

    @Test
    void idempotentReplayWithSameKeyReturnsFirstResult() throws Exception {
        String qrToken = issueQr("terminal-east", "10.20.0.6");
        String key = key();

        MvcResult first = mockMvc.perform(checkIn("student-owner", eastBooking, qrBody(qrToken), key))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Idempotent-Replay"))
                .andReturn();
        MvcResult replay = mockMvc.perform(checkIn("student-owner", eastBooking, qrBody(qrToken), key))
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replay", "true"))
                .andReturn();

        assertEquals(
                first.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8),
                replay.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("IN_USE", bookingState(eastBooking));
        assertEquals(1, count("booking_event"));
        assertEquals(1, count("idempotency"));
    }

    @Test
    void qrCheckInKeepsTimeWindowChecks() throws Exception {
        setNow("2026-06-01T02:59:30Z");
        String earlyQr = issueQr("terminal-east", "10.20.0.7");
        mockMvc.perform(checkIn("student-owner", eastBooking, qrBody(earlyQr), key()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CHECK_IN_TOO_EARLY"));

        setNow("2026-06-01T03:15:00Z");
        String lateQr = issueQr("terminal-east", "10.20.0.8");
        mockMvc.perform(checkIn("student-owner", eastBooking, qrBody(lateQr), key()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BOOKING_STATE_CONFLICT"))
                .andExpect(jsonPath("$.detail").value("Check-in deadline has passed"));

        assertEquals("PENDING_CHECKIN", bookingState(eastBooking));
        assertEquals(0, count("booking_event"));
    }

    @Test
    void deviceTokenAloneCannotCheckInAsStudent() throws Exception {
        String deviceToken = deviceLoginToken("terminal-east", "10.20.0.9");
        String qrToken = issueQrWithToken(deviceToken);

        mockMvc.perform(post("/api/v1/bookings/" + PublicIds.booking(eastBooking) + "/check-in")
                        .header("X-Device-Token", deviceToken)
                        .header("Idempotency-Key", key())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(qrBody(qrToken)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));

        assertEquals("PENDING_CHECKIN", bookingState(eastBooking));
        assertEquals(0, count("booking_event"));
    }

    private String issueQr(String deviceCode, String remoteAddress) throws Exception {
        return issueQrWithToken(deviceLoginToken(deviceCode, remoteAddress));
    }

    private String deviceLoginToken(String deviceCode, String remoteAddress) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/device/auth/login")
                        .with(request -> { request.setRemoteAddr(remoteAddress); return request; })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"device_code\":\"" + deviceCode
                                + "\",\"secret\":\"" + DEVICE_SECRET + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.device_token");
    }

    private String issueQrWithToken(String deviceToken) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/device/qr-token")
                        .header("X-Device-Token", deviceToken))
                .andExpect(status().isOk())
                .andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.qr_token");
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder checkIn(
            String userId, long bookingId, String body, String idempotencyKey) {
        return post("/api/v1/bookings/" + PublicIds.booking(bookingId) + "/check-in")
                .header("Authorization", "Bearer STUDENT:" + userId)
                .header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
    }

    private static String qrBody(String qrToken) {
        return "{\"qr_token\":\"" + qrToken + "\"}";
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private long insertBooking(String userId, long seatId) {
        jdbc.update("""
                INSERT INTO booking
                    (user_id, seat_id, slot_start, slot_end, state, policy_version,
                     grace_period_minutes, check_in_deadline)
                VALUES (?, ?, ?, ?, 'PENDING_CHECKIN', 1, 15, ?)
                """, userId, seatId, SLOT_START, SLOT_START.plusHours(1),
                SLOT_START.plusMinutes(15));
        return jdbc.queryForObject("SELECT MAX(id) FROM booking", Long.class);
    }

    private String bookingState(long bookingId) {
        return jdbc.queryForObject(
                "SELECT state FROM booking WHERE id = ?", String.class, bookingId);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private void setNow(String instant) {
        ((CheckInHttpTest.MutableClock) clock).setInstant(java.time.Instant.parse(instant));
    }
}

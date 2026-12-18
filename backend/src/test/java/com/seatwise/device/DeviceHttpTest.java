package com.seatwise.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.seatwise.auth.PasswordHasher;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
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

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:device-http;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(DeviceHttpTest.ClockConfig.class)
class DeviceHttpTest {

    private static final String SECRET = "device-secret-1";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private Clock clock;

    @Autowired
    private DeviceQrTokenService qrTokenService;

    @BeforeEach
    void resetDatabase() {
        jdbc.update("DELETE FROM device_session");
        jdbc.update("DELETE FROM device");
        jdbc.update("DELETE FROM audit");
        jdbc.update("DELETE FROM auth_session");
        jdbc.update("DELETE FROM auth_user");
        jdbc.update("DELETE FROM booking_rate_limit_bucket");
        jdbc.update("DELETE FROM booking");
        jdbc.update("DELETE FROM seat");
        jdbc.update("DELETE FROM zone");
        jdbc.update("INSERT INTO zone (id, name, open_from, open_to) VALUES ('east', 'East', '08:00', '22:00')");
        jdbc.update("INSERT INTO zone (id, name, open_from, open_to) VALUES ('west', 'West', '08:00', '22:00')");
        jdbc.update("""
                INSERT INTO device (id, device_code, zone_id, secret_hash, enabled)
                VALUES ('dev_east', 'terminal-east', 'east', ?, 1)
                """, PasswordHasher.hash(SECRET));
        jdbc.update("""
                INSERT INTO device (id, device_code, zone_id, secret_hash, enabled)
                VALUES ('dev_west', 'terminal-west', 'west', ?, 1)
                """, PasswordHasher.hash(SECRET));
        jdbc.update("""
                INSERT INTO device (id, device_code, zone_id, secret_hash, enabled)
                VALUES ('dev_disabled', 'terminal-off', 'east', ?, 0)
                """, PasswordHasher.hash(SECRET));
        setNow("2026-06-01T03:00:00Z");
    }

    @Test
    void deviceLoginStoresOnlyTokenHashAndIsolatesTokenSpaces() throws Exception {
        MvcResult login = login("terminal-east", SECRET, "10.1.0.1", 200);
        String token = JsonPath.read(login.getResponse().getContentAsString(), "$.device_token");
        assertTrue(token.length() >= 40);
        String storedHash = jdbc.queryForObject(
                "SELECT token_hash FROM device_session WHERE device_id = 'dev_east'", String.class);
        assertEquals(DeviceService.tokenHash(token), storedHash);
        assertNotEquals(token, storedHash);

        mockMvc.perform(post("/api/v1/device/qr-token").header("X-Device-Token", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.qr_token").value(org.hamcrest.Matchers.startsWith("SWQR1.")))
                .andExpect(jsonPath("$.zone.id").value("east"))
                .andExpect(jsonPath("$.zone.name").value("East"))
                .andExpect(jsonPath("$.ttl_seconds").value(60));

        mockMvc.perform(get("/api/v1/auth/me").header("X-Device-Token", token))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        mockMvc.perform(get("/api/v1/zones").header("X-Device-Token", token))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        mockMvc.perform(post("/api/v1/device/qr-token")
                        .header("Authorization", "Bearer STUDENT:student-1"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        mockMvc.perform(post("/api/v1/device/qr-token").header("X-Device-Token", "STUDENT:student-1"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        mockMvc.perform(post("/api/v1/device/auth/login")
                        .header("Authorization", "Bearer STUDENT:student-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody("terminal-east", SECRET)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));

        mockMvc.perform(post("/api/v1/device/auth/logout").header("X-Device-Token", token))
                .andExpect(status().isNoContent());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM device_session WHERE device_id = 'dev_east'", Integer.class));
        mockMvc.perform(post("/api/v1/device/qr-token").header("X-Device-Token", token))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit WHERE action = 'DEVICE_LOGIN_SUCCESS' AND target_id = 'dev_east'",
                Integer.class));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit WHERE action = 'DEVICE_LOGOUT' AND target_id = 'dev_east'",
                Integer.class));
    }

    @Test
    void disablingADeviceInvalidatesItsExistingToken() throws Exception {
        String token = JsonPath.read(
                login("terminal-east", SECRET, "10.1.1.1", 200).getResponse().getContentAsString(),
                "$.device_token");
        jdbc.update("UPDATE device SET enabled = 0 WHERE id = 'dev_east'");

        mockMvc.perform(post("/api/v1/device/qr-token").header("X-Device-Token", token))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
    }

    @Test
    void wrongUnknownAndDisabledCredentialsReturnTheSameGenericError() throws Exception {
        mockMvc.perform(post("/api/v1/device/auth/login")
                        .with(request -> { request.setRemoteAddr("10.2.0.1"); return request; })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody("terminal-missing", "wrong-secret")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"))
                .andExpect(jsonPath("$.detail").value("设备代码或密钥错误"));
        mockMvc.perform(post("/api/v1/device/auth/login")
                        .with(request -> { request.setRemoteAddr("10.2.0.2"); return request; })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody("terminal-east", "wrong-secret")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"))
                .andExpect(jsonPath("$.detail").value("设备代码或密钥错误"));
        mockMvc.perform(post("/api/v1/device/auth/login")
                        .with(request -> { request.setRemoteAddr("10.2.0.3"); return request; })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody("terminal-off", SECRET)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"))
                .andExpect(jsonPath("$.detail").value("设备代码或密钥错误"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM device_session", Integer.class));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit WHERE action = 'DEVICE_LOGIN_FAILED' AND target_id = 'dev_disabled'",
                Integer.class));
    }

    @Test
    void fifthFailureLocksDeviceUntilLockPasses() throws Exception {
        for (int attempt = 1; attempt <= 4; attempt++) {
            login("terminal-east", "wrong-secret", "10.3.0." + attempt, 401);
        }
        login("terminal-east", "wrong-secret", "10.3.0.5", 423);
        login("terminal-east", "wrong-secret", "10.3.0.6", 423);
        login("terminal-east", SECRET, "10.3.0.7", 423);

        setNow("2026-06-01T03:15:00Z");
        login("terminal-east", SECRET, "10.3.0.8", 200);
    }

    @Test
    void deviceLoginIsRateLimitedPerIp() throws Exception {
        for (int attempt = 1; attempt <= 5; attempt++) {
            login("terminal-missing", "wrong-secret", "10.4.0.1", 401);
        }
        mockMvc.perform(post("/api/v1/device/auth/login")
                        .with(request -> { request.setRemoteAddr("10.4.0.1"); return request; })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody("terminal-east", SECRET)))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));
    }

    @Test
    void qrTokenIsBoundToAssignedZoneWithFreshNonceAndRateLimited() throws Exception {
        MvcResult login = login("terminal-east", SECRET, "10.5.0.1", 200);
        String token = JsonPath.read(login.getResponse().getContentAsString(), "$.device_token");

        MvcResult first = mockMvc.perform(post("/api/v1/device/qr-token?zone_id=west")
                        .header("X-Device-Token", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.zone.id").value("east"))
                .andExpect(jsonPath("$.issued_at").value("2026-06-01T03:00Z"))
                .andExpect(jsonPath("$.expires_at").value("2026-06-01T03:01Z"))
                .andReturn();
        MvcResult second = mockMvc.perform(post("/api/v1/device/qr-token")
                        .header("X-Device-Token", token))
                .andExpect(status().isOk())
                .andReturn();
        String firstToken = JsonPath.read(first.getResponse().getContentAsString(), "$.qr_token");
        String secondToken = JsonPath.read(second.getResponse().getContentAsString(), "$.qr_token");
        assertNotEquals(firstToken, secondToken);
        assertEquals(DeviceQrTokenService.Verification.VALID,
                qrTokenService.verify(firstToken, "east", Instant.parse("2026-06-01T03:00:30Z")));
        assertEquals(DeviceQrTokenService.Verification.ZONE_MISMATCH,
                qrTokenService.verify(firstToken, "west", Instant.parse("2026-06-01T03:00:30Z")));
        assertEquals(DeviceQrTokenService.Verification.EXPIRED,
                qrTokenService.verify(firstToken, "east", Instant.parse("2026-06-01T03:01:00Z")));

        for (int index = 2; index <= 29; index++) {
            mockMvc.perform(post("/api/v1/device/qr-token").header("X-Device-Token", token))
                    .andExpect(status().isOk());
        }
        mockMvc.perform(post("/api/v1/device/qr-token").header("X-Device-Token", token))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"));
    }

    private MvcResult login(String code, String secret, String remoteAddress, int expectedStatus)
            throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/device/auth/login")
                        .with(request -> { request.setRemoteAddr(remoteAddress); return request; })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginBody(code, secret)))
                .andExpect(status().is(expectedStatus))
                .andReturn();
        if (expectedStatus == 423) {
            assertEquals("ACCOUNT_LOCKED", JsonPath.read(
                    result.getResponse().getContentAsString(), "$.code"));
        }
        return result;
    }

    private static String loginBody(String code, String secret) {
        return "{\"device_code\":\"" + code + "\",\"secret\":\"" + secret + "\"}";
    }

    private void setNow(String instant) {
        ((MutableClock) clock).setInstant(Instant.parse(instant));
    }

    @TestConfiguration
    static class ClockConfig {

        @Bean
        @Primary
        Clock clock() {
            return new MutableClock(Instant.parse("2026-06-01T03:00:00Z"));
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

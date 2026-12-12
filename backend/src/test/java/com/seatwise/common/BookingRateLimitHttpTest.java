package com.seatwise.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Instant;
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
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:booking-rate-limit;MODE=MySQL;DB_CLOSE_DELAY=-1"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(BookingRateLimitHttpTest.FixedClockConfig.class)
class BookingRateLimitHttpTest {

    private static final Instant NOW = Instant.parse("2026-01-05T10:00:17Z");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void resetBuckets() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS booking_rate_limit_bucket (
                    bucket_key CHAR(64) NOT NULL,
                    window_start BIGINT NOT NULL,
                    hits INT UNSIGNED NOT NULL,
                    expires_at BIGINT NOT NULL,
                    PRIMARY KEY (bucket_key, window_start)
                )
                """);
        jdbc.update("DELETE FROM booking_rate_limit_bucket");
        jdbc.update("DELETE FROM booking_event");
        jdbc.update("DELETE FROM credit_ledger");
        jdbc.update("DELETE FROM idempotency");
        jdbc.update("DELETE FROM booking");
    }

    @Test
    void createAndCheckInShareOneCounterAndRejectTheEleventhBeforeAnyWrite() throws Exception {
        for (int attempt = 0; attempt < 5; attempt++) {
            postBookings("rate-user", "10.1.0.1", null).andExpect(status().isBadRequest());
        }
        for (int attempt = 0; attempt < 5; attempt++) {
            postCheckIn("rate-user", "10.1.0.1").andExpect(status().isBadRequest());
        }

        postBookings("rate-user", "10.1.0.1", null)
                .andExpect(status().isTooManyRequests())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                .andExpect(jsonPath("$.trace_id").isString())
                .andExpect(jsonPath("$.retry_after_seconds").value(43))
                .andExpect(header().string("Retry-After", "43"));

        assertEquals(0, count("booking"));
        assertEquals(0, count("booking_event"));
        assertEquals(0, count("credit_ledger"));
        assertEquals(0, count("idempotency"));
    }

    @Test
    void differentUsersOnTheSameIpShareTheIpBucket() throws Exception {
        for (int user = 0; user < 10; user++) {
            postBookings("ip-user-" + user, "10.3.0.1", null).andExpect(status().isBadRequest());
        }

        postBookings("ip-user-10", "10.3.0.1", null).andExpect(status().isTooManyRequests());
    }

    @Test
    void sameUserFromDifferentIpsSharesTheUserBucket() throws Exception {
        for (int ip = 0; ip < 10; ip++) {
            postBookings("roaming-user", "10.4.0." + ip, null).andExpect(status().isBadRequest());
        }

        postBookings("roaming-user", "10.4.0.10", null).andExpect(status().isTooManyRequests());
    }

    @Test
    void forwardedForHeaderCannotChangeTheSourceAddress() throws Exception {
        for (int attempt = 0; attempt < 10; attempt++) {
            postBookings("xff-user", "10.5.0.1", "203.0.113." + attempt)
                    .andExpect(status().isBadRequest());
        }

        postBookings("xff-user", "10.5.0.1", "203.0.113.99")
                .andExpect(status().isTooManyRequests());
    }

    @Test
    void authenticatedRoleErrorsStillConsumeBothBuckets() throws Exception {
        for (int attempt = 0; attempt < 10; attempt++) {
            postBookingsAsRole("ADMIN", "role-user-" + attempt, "10.7.0.1",
                    null, "{\"seat_id\":\"seat-1\",\"slot_start\":\"2026-01-06T10:00:00Z\","
                            + "\"duration_minutes\":60}")
                    .andExpect(status().isForbidden());
        }

        postBookingsAsRole("ADMIN", "role-user-10", "10.7.0.1",
                null, "{\"seat_id\":\"seat-1\",\"slot_start\":\"2026-01-06T10:00:00Z\","
                        + "\"duration_minutes\":60}")
                .andExpect(status().isTooManyRequests());
    }

    @Test
    void unauthenticatedRequestsKeepTheir401UntilTheIpBucketIsFull() throws Exception {
        for (int attempt = 1; attempt <= 10; attempt++) {
            mockMvc.perform(post("/api/v1/bookings")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}")
                            .with(remoteAddress("10.8.0.1")))
                    .andExpect(status().isUnauthorized());
        }

        mockMvc.perform(post("/api/v1/bookings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}")
                        .with(remoteAddress("10.8.0.1")))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                .andExpect(jsonPath("$.retry_after_seconds").value(43))
                .andExpect(header().string("Retry-After", "43"));

        assertEquals(1, count("booking_rate_limit_bucket"));
        assertEquals(11, jdbc.queryForObject(
                "SELECT SUM(hits) FROM booking_rate_limit_bucket", Integer.class));

        postBookings("other-user", "10.8.0.2", null).andExpect(status().isBadRequest());
        assertEquals(0, count("booking"));
    }

    @Test
    void readEndpointsDoNotConsumeTheBookingLimit() throws Exception {
        for (int attempt = 0; attempt < 10; attempt++) {
            mockMvc.perform(get("/api/v1/bookings")
                            .header("Authorization", "Bearer STUDENT:reader"))
                    .andExpect(status().isOk());
        }

        postBookings("reader", "10.6.0.1", null).andExpect(status().isBadRequest());
    }

    private ResultActions postBookings(String user, String remoteAddress, String forwardedFor) throws Exception {
        return postBookingsAsRole("STUDENT", user, remoteAddress, forwardedFor, "{}");
    }

    private ResultActions postBookingsAsRole(
            String role,
            String user,
            String remoteAddress,
            String forwardedFor,
            String body) throws Exception {
        MockHttpServletRequestBuilder request = post("/api/v1/bookings")
                .header("Authorization", "Bearer " + role + ":" + user)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
                .with(remoteAddress(remoteAddress));
        if (forwardedFor != null) {
            request.header("X-Forwarded-For", forwardedFor);
        }
        return mockMvc.perform(request);
    }

    private ResultActions postCheckIn(String user, String remoteAddress) throws Exception {
        return mockMvc.perform(post("/api/v1/bookings/bkg_1/check-in")
                .header("Authorization", "Bearer STUDENT:" + user)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}")
                .with(remoteAddress(remoteAddress)));
    }

    private static org.springframework.test.web.servlet.request.RequestPostProcessor remoteAddress(
            String address) {
        return request -> {
            request.setRemoteAddr(address);
            return request;
        };
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    @TestConfiguration
    static class FixedClockConfig {

        @Bean
        @Primary
        RateLimitService fixedClockRateLimitService(
                JdbcTemplate jdbc,
                PlatformTransactionManager transactionManager) {
            return new RateLimitService(jdbc, transactionManager, Clock.fixed(NOW, ZoneOffset.UTC));
        }
    }
}

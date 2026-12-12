package com.seatwise.booking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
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
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:check-in-http;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000"
})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(CheckInHttpTest.ClockConfig.class)
class CheckInHttpTest {

    private static final LocalDateTime SLOT_START = LocalDateTime.parse("2026-06-01T03:00:00");
    private static final String SEAT_CODE_EXPIRY = "2026-06-01T03:30:00Z";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private Clock clock;

    @Autowired
    private SeatCodeVerifier seatCodeVerifier;

    private long seatId;
    private long bookingId;
    private String seatCode;

    @BeforeEach
    void resetDatabase() {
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
        jdbc.update("""
                INSERT INTO booking
                    (user_id, seat_id, slot_start, slot_end, state, policy_version,
                     grace_period_minutes, check_in_deadline)
                VALUES ('student-owner', ?, ?, ?, 'PENDING_CHECKIN', 1, 15, ?)
                """, seatId, SLOT_START, SLOT_START.plusHours(1), SLOT_START.plusMinutes(15));
        bookingId = jdbc.queryForObject("SELECT MAX(id) FROM booking", Long.class);
        seatCode = seatCodeVerifier.issue(
                bookingId, seatId, Instant.parse(SEAT_CODE_EXPIRY));
        setNow("2026-06-01T02:59:59Z");
    }

    @Test
    void oneSecondBeforeSlotStartIsRejectedWithoutSideEffects() throws Exception {
        mockMvc.perform(checkIn(UUID.randomUUID().toString()))
                .andExpect(status().isConflict())
                .andExpect(header().doesNotExist("Idempotent-Replay"))
                .andExpect(jsonPath("$.code").value("CHECK_IN_TOO_EARLY"))
                .andExpect(jsonPath("$.detail").value("尚未到签到时间"));

        assertEquals("PENDING_CHECKIN", bookingState());
        assertEquals(0, count("booking_event"));
        assertEquals(0, count("credit_ledger"));
        assertEquals(0, count("idempotency"));
    }

    @Test
    void checkInExactlyAtSlotStartIsAccepted() throws Exception {
        setNow("2026-06-01T03:00:00Z");

        mockMvc.perform(checkIn(UUID.randomUUID().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("IN_USE"))
                .andExpect(jsonPath("$.release_reason").value(org.hamcrest.Matchers.nullValue()));

        assertEquals("IN_USE", bookingState());
        assertEquals(1, count("booking_event"));
    }

    @Test
    void checkInBeforeDeadlineIsAccepted() throws Exception {
        setNow("2026-06-01T03:10:00Z");

        mockMvc.perform(checkIn(UUID.randomUUID().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("IN_USE"));
    }

    @Test
    void checkInAfterDeadlineKeepsTheExistingConflict() throws Exception {
        setNow("2026-06-01T03:15:00Z");

        mockMvc.perform(checkIn(UUID.randomUUID().toString()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BOOKING_STATE_CONFLICT"))
                .andExpect(jsonPath("$.detail").value("Check-in deadline has passed"));

        assertEquals("PENDING_CHECKIN", bookingState());
        assertEquals(0, count("booking_event"));
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder checkIn(
            String idempotencyKey) {
        return post("/api/v1/bookings/" + PublicIds.booking(bookingId) + "/check-in")
                .header("Authorization", "Bearer STUDENT:student-owner")
                .header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"seat_code\":\"" + seatCode + "\"}");
    }

    private String bookingState() {
        return jdbc.queryForObject(
                "SELECT state FROM booking WHERE id = ?", String.class, bookingId);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private void setNow(String instant) {
        ((MutableClock) clock).setInstant(Instant.parse(instant));
    }

    @TestConfiguration
    static class ClockConfig {

        @Bean
        @Primary
        Clock clock() {
            return new MutableClock(Instant.parse("2026-06-01T02:59:59Z"));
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

package com.seatwise.booking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.seatwise.policy.PolicyService;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * 历史政策快照缺少 away_timeout_minutes 时，读取默认 30 分钟（SRS R13），
 * 结算按预约冻结的 policy_version 计分，且不得回写历史版本的 params。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:historical-policy;MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000"
})
@ActiveProfiles("test")
class HistoricalPolicyDefaultsTest {

    private static final int HISTORICAL_VERSION = 7;
    private static final LocalDateTime SLOT_START = LocalDateTime.parse("2030-01-15T10:00:00");
    private static final LocalDateTime SLOT_END = SLOT_START.plusHours(2);
    private static final LocalDateTime CHECK_IN_DEADLINE = SLOT_START.plusMinutes(10);

    /** 与 V6 基线一致：没有 away_timeout_minutes，且分值刻意不同于当前生效版本。 */
    private static final String HISTORICAL_PARAMS = """
            {"grace_period_minutes":10,"max_booking_minutes":{"single":120,"daily":360},\
            "credit_threshold":75,"oversell_ratio_max":0.05,"waitlist_capacity_per_slot":10,\
            "waitlist_confirm_timeout_minutes":10,"credit_priority_tiers":\
            [{"min_score":95,"advance_booking_hours":72}],"peak_rotation_interval_minutes":120,\
            "credit_rule_deltas":{"R_NO_SHOW":-9,"R_AWAY_TIMEOUT":-3,"R_CHECK_OUT":1,\
            "R_SESSION_END":0,"R_USER_CANCEL":0}}""";

    /** 当前生效版本故意用 60 分钟，证明 worker 不会拿当前政策覆盖历史快照。 */
    private static final String CURRENT_PARAMS = HISTORICAL_PARAMS.replace(
            "\"grace_period_minutes\":10,",
            "\"grace_period_minutes\":10,\"away_timeout_minutes\":60,");

    @Autowired
    private BookingEngineService bookingEngineService;

    @Autowired
    private PolicyService policyService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private long seatId;

    @BeforeEach
    void resetDatabase() {
        jdbcTemplate.update("DELETE FROM idempotency");
        jdbcTemplate.update("DELETE FROM booking_event");
        jdbcTemplate.update("DELETE FROM credit_ledger");
        jdbcTemplate.update("DELETE FROM waiting_list_entry");
        jdbcTemplate.update("DELETE FROM booking");
        jdbcTemplate.update("DELETE FROM policy_version WHERE version <> 1");
        jdbcTemplate.update("DELETE FROM seat");
        jdbcTemplate.update("DELETE FROM zone");
        jdbcTemplate.update(
                "INSERT INTO zone (id, name, open_from, open_to) VALUES ('east', 'East', '08:00', '22:00')");
        jdbcTemplate.update(
                "INSERT INTO seat (zone_id, label, status) VALUES ('east', 'E-01', 'ACTIVE')");
        jdbcTemplate.update("UPDATE policy_version SET params = ? WHERE version = 1", CURRENT_PARAMS);
        jdbcTemplate.update("""
                INSERT INTO policy_version (version, params, status, effective_at, operator, reason)
                VALUES (?, ?, 'RETIRED', ?, 'system', '历史快照')
                """, HISTORICAL_VERSION, HISTORICAL_PARAMS, SLOT_START.minusDays(1));
        seatId = jdbcTemplate.queryForObject(
                "SELECT id FROM seat WHERE label = 'E-01'",
                Long.class);
    }

    @Test
    void historicalPolicyWithoutAwayTimeoutReadsDefaultOf30WithoutRewritingPayload() {
        assertEquals(60, policyService.bookingPolicy(1).awayTimeoutMinutes());
        assertEquals(30, policyService.bookingPolicy(HISTORICAL_VERSION).awayTimeoutMinutes());

        assertHistoricalPayloadUnchanged();
    }

    @Test
    void pendingCheckInBeforeDeadlineIsNotSettledOrPenalized() {
        long bookingId = insertBooking("pending-user", "PENDING_CHECKIN", CHECK_IN_DEADLINE, null);

        int released = bookingEngineService.releaseExpiredBookings(
                200,
                instant(CHECK_IN_DEADLINE.minusSeconds(1)));

        assertEquals(0, released);
        assertEquals("PENDING_CHECKIN", bookingState(bookingId));
        assertEquals(0, ledgerCount());
        assertHistoricalPayloadUnchanged();
    }

    @Test
    void noShowSettlementUsesHistoricalPolicySnapshot() {
        long bookingId = insertBooking("no-show-user", "PENDING_CHECKIN", CHECK_IN_DEADLINE, null);

        int released = bookingEngineService.releaseExpiredBookings(200, instant(CHECK_IN_DEADLINE));

        assertEquals(1, released);
        assertEquals("NO_SHOW", bookingState(bookingId));
        assertEquals("NO_SHOW", bookingSettleReason(bookingId));
        assertEquals(-9, ledgerDelta());
        assertEquals("R_NO_SHOW", ledgerRuleCode());
        assertEquals(HISTORICAL_VERSION, ledgerPolicyVersion());
        assertHistoricalPayloadUnchanged();
    }

    @Test
    void awayAt29Minutes59SecondsDoesNotTimeout() {
        long bookingId = insertBooking("away-before-timeout", "AWAY", CHECK_IN_DEADLINE, SLOT_START);

        int released = bookingEngineService.releaseExpiredBookings(
                200,
                instant(SLOT_START.plusMinutes(29).plusSeconds(59)));

        assertEquals(0, released);
        assertEquals("AWAY", bookingState(bookingId));
        assertNull(bookingSettleReason(bookingId));
        assertEquals(0, ledgerCount());
        assertHistoricalPayloadUnchanged();
    }

    @Test
    void awayAt30MinutesTimesOutUsingDefault30AndHistoricalDelta() {
        long bookingId = insertBooking("away-at-timeout", "AWAY", CHECK_IN_DEADLINE, SLOT_START);

        int released = bookingEngineService.releaseExpiredBookings(
                200,
                instant(SLOT_START.plusMinutes(30)));

        assertEquals(1, released);
        assertEquals("FINISHED", bookingState(bookingId));
        assertEquals("AWAY_TIMEOUT", bookingSettleReason(bookingId));
        assertEquals(-3, ledgerDelta());
        assertEquals("R_AWAY_TIMEOUT", ledgerRuleCode());
        assertEquals(HISTORICAL_VERSION, ledgerPolicyVersion());
        assertHistoricalPayloadUnchanged();
    }

    private long insertBooking(
            String userId,
            String state,
            LocalDateTime checkInDeadline,
            LocalDateTime awayStartedAt) {
        jdbcTemplate.update("""
                INSERT INTO booking
                    (user_id, seat_id, slot_start, slot_end, state, policy_version,
                     grace_period_minutes, check_in_deadline, away_started_at)
                VALUES (?, ?, ?, ?, ?, ?, 10, ?, ?)
                """,
                userId,
                seatId,
                SLOT_START,
                SLOT_END,
                state,
                HISTORICAL_VERSION,
                checkInDeadline,
                awayStartedAt);
        return jdbcTemplate.queryForObject(
                "SELECT id FROM booking WHERE user_id = ?",
                Long.class,
                userId);
    }

    private static Instant instant(LocalDateTime timestamp) {
        return timestamp.toInstant(ZoneOffset.UTC);
    }

    private String bookingState(long bookingId) {
        return jdbcTemplate.queryForObject(
                "SELECT state FROM booking WHERE id = ?",
                String.class,
                bookingId);
    }

    private String bookingSettleReason(long bookingId) {
        return jdbcTemplate.queryForObject(
                "SELECT settle_reason FROM booking WHERE id = ?",
                String.class,
                bookingId);
    }

    private int ledgerCount() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM credit_ledger", Integer.class);
    }

    private int ledgerDelta() {
        return jdbcTemplate.queryForObject("SELECT SUM(delta) FROM credit_ledger", Integer.class);
    }

    private String ledgerRuleCode() {
        return jdbcTemplate.queryForObject("SELECT rule_code FROM credit_ledger", String.class);
    }

    private int ledgerPolicyVersion() {
        return jdbcTemplate.queryForObject(
                "SELECT policy_version FROM credit_ledger",
                Integer.class);
    }

    private void assertHistoricalPayloadUnchanged() {
        assertEquals(HISTORICAL_PARAMS, jdbcTemplate.queryForObject(
                "SELECT params FROM policy_version WHERE version = ?",
                String.class,
                HISTORICAL_VERSION));
    }
}

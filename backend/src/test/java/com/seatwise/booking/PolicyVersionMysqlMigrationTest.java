package com.seatwise.booking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.seatwise.policy.PolicyService;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * 全新 MySQL 从 V6 升到 V8：历史政策 JSON 必须逐字节不变，缺 away_timeout_minutes 时按 30 分钟读取，
 * 旧预约回填政策快照后 PENDING/AWAY 结算沿用该快照。
 */
@SpringBootTest
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
class PolicyVersionMysqlMigrationTest {

    private static final int POLICY_VERSION = 1;
    private static final LocalDateTime LEGACY_SLOT_START = LocalDateTime.parse("2030-01-10T10:00:00");
    private static final LocalDateTime SLOT_START = LocalDateTime.parse("2030-01-15T10:00:00");
    private static final LocalDateTime SLOT_END = SLOT_START.plusHours(2);
    private static final LocalDateTime CHECK_IN_DEADLINE = SLOT_START.plusMinutes(15);

    @Container
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
            .withDatabaseName("seatwise")
            .withUsername("seatwise_migrator")
            .withPassword("seatwise_migrator")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("mysql-test-init.sql"),
                    "/docker-entrypoint-initdb.d/01-seatwise-test-users.sql");

    @Autowired
    private BookingEngineService bookingEngineService;

    @Autowired
    private PolicyService policyService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private static String paramsTextBeforeV8;
    private static String paramsBinaryBeforeV8;
    private static String paramsTextAfterV8;
    private static String paramsBinaryAfterV8;
    private static int awayTimeoutKeyCount;
    private static int legacyPolicyVersion;
    private static int legacyGracePeriodMinutes;
    private static LocalDateTime legacyCheckInDeadline;
    private static long seatId;

    @DynamicPropertySource
    static void mysqlProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", () -> "seatwise_app");
        registry.add("spring.datasource.password", () -> "seatwise_app");
        registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
        registry.add("spring.sql.init.mode", () -> "never");
        registry.add("spring.flyway.enabled", () -> "false");
    }

    @BeforeAll
    static void migrateFromV6ToV8() {
        JdbcTemplate migrationJdbc = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()));
        migrateTo("6");
        paramsTextBeforeV8 = paramsText(migrationJdbc);
        paramsBinaryBeforeV8 = paramsBinary(migrationJdbc);
        migrationJdbc.update(
                "INSERT INTO zone (id, name, open_from, open_to) VALUES ('east', 'East', '08:00', '22:00')");
        migrationJdbc.update(
                "INSERT INTO seat (zone_id, label, status) VALUES ('east', 'E-01', 'ACTIVE')");
        seatId = migrationJdbc.queryForObject(
                "SELECT id FROM seat WHERE label = 'E-01'",
                Long.class);
        migrationJdbc.update("""
                INSERT INTO booking (user_id, seat_id, slot_start, slot_end, state)
                VALUES ('legacy-user', ?, ?, ?, 'PENDING_CHECKIN')
                """, seatId, LEGACY_SLOT_START, LEGACY_SLOT_START.plusHours(2));

        migrateTo(null);
        paramsTextAfterV8 = paramsText(migrationJdbc);
        paramsBinaryAfterV8 = paramsBinary(migrationJdbc);
        awayTimeoutKeyCount = migrationJdbc.queryForObject(
                "SELECT JSON_CONTAINS_PATH(params, 'one', '$.away_timeout_minutes') "
                        + "FROM policy_version WHERE version = ?",
                Integer.class,
                POLICY_VERSION);
        legacyPolicyVersion = migrationJdbc.queryForObject(
                "SELECT policy_version FROM booking WHERE user_id = 'legacy-user'",
                Integer.class);
        legacyGracePeriodMinutes = migrationJdbc.queryForObject(
                "SELECT grace_period_minutes FROM booking WHERE user_id = 'legacy-user'",
                Integer.class);
        Timestamp deadline = migrationJdbc.queryForObject(
                "SELECT check_in_deadline FROM booking WHERE user_id = 'legacy-user'",
                Timestamp.class);
        legacyCheckInDeadline = deadline.toLocalDateTime();
    }

    @BeforeEach
    void clearBookings() {
        JdbcTemplate adminJdbc = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()));
        adminJdbc.update("DELETE FROM idempotency");
        adminJdbc.update("DELETE FROM booking_event");
        adminJdbc.update("DELETE FROM credit_ledger");
        adminJdbc.update("DELETE FROM waiting_list_entry");
        adminJdbc.update("DELETE FROM booking");
        adminJdbc.update("DELETE FROM policy_version WHERE version <> ?", POLICY_VERSION);
        adminJdbc.update("UPDATE policy_version SET status = 'ACTIVE' WHERE version = ?",
                POLICY_VERSION);
    }

    @Test
    void migrationPreservesHistoricalJsonAndBackfillsLegacyBooking() {
        assertEquals(paramsTextBeforeV8, paramsTextAfterV8);
        assertEquals(paramsBinaryBeforeV8, paramsBinaryAfterV8);
        assertEquals(0, awayTimeoutKeyCount);
        assertEquals(POLICY_VERSION, legacyPolicyVersion);
        assertEquals(15, legacyGracePeriodMinutes);
        assertEquals(LEGACY_SLOT_START.plusMinutes(15), legacyCheckInDeadline);
    }

    @Test
    void migrationAddsNullableReleaseReasonColumn() {
        Map<String, Object> column = jdbcTemplate.queryForMap("""
                SELECT COLUMN_TYPE, IS_NULLABLE, CHARACTER_MAXIMUM_LENGTH
                FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'booking'
                  AND column_name = 'release_reason'
                """);

        assertEquals("varchar(500)", column.get("COLUMN_TYPE"));
        assertEquals("YES", column.get("IS_NULLABLE"));
        assertEquals(500L, ((Number) column.get("CHARACTER_MAXIMUM_LENGTH")).longValue());
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM booking WHERE release_reason IS NOT NULL", Integer.class));
    }

    @Test
    void partialDraftOnMigratedV6BaselineGetsDefault30WithoutRewritingSnapshot() {
        String before = paramsText(jdbcTemplate);

        int version = (Integer) policyService.createDraft(
                Map.of("grace_period_minutes", 20),
                "调整宽限期",
                "operator").get("policy_version");

        Integer draftAwayTimeout = jdbcTemplate.queryForObject(
                "SELECT CAST(JSON_UNQUOTE(JSON_EXTRACT(params, '$.away_timeout_minutes')) AS UNSIGNED) "
                        + "FROM policy_version WHERE version = ?",
                Integer.class,
                version);
        Integer draftGracePeriod = jdbcTemplate.queryForObject(
                "SELECT CAST(JSON_UNQUOTE(JSON_EXTRACT(params, '$.grace_period_minutes')) AS UNSIGNED) "
                        + "FROM policy_version WHERE version = ?",
                Integer.class,
                version);
        assertEquals(30, draftAwayTimeout);
        assertEquals(20, draftGracePeriod);
        assertEquals(30, policyService.bookingPolicy(version).awayTimeoutMinutes());
        assertEquals(before, paramsText(jdbcTemplate));
    }

    @Test
    void historicalPolicyWithoutAwayTimeoutReadsDefault30() {
        assertEquals(30, policyService.bookingPolicy(POLICY_VERSION).awayTimeoutMinutes());
        assertEquals(15, policyService.bookingPolicy(POLICY_VERSION).gracePeriodMinutes());
    }

    @Test
    void pendingCheckInBeforeDeadlineIsNotSettled() {
        long bookingId = insertBooking("mysql-pending", "PENDING_CHECKIN", CHECK_IN_DEADLINE, null);

        int released = bookingEngineService.releaseExpiredBookings(
                200,
                instant(CHECK_IN_DEADLINE.minusSeconds(1)));

        assertEquals(0, released);
        assertEquals("PENDING_CHECKIN", bookingState(bookingId));
        assertEquals(0, ledgerCount());
    }

    @Test
    void noShowSettlementUsesV6Snapshot() {
        long bookingId = insertBooking("mysql-no-show", "PENDING_CHECKIN", CHECK_IN_DEADLINE, null);

        int released = bookingEngineService.releaseExpiredBookings(200, instant(CHECK_IN_DEADLINE));

        assertEquals(1, released);
        assertEquals("NO_SHOW", bookingState(bookingId));
        assertEquals("NO_SHOW", bookingSettleReason(bookingId));
        assertEquals("R_NO_SHOW", ledgerRuleCode());
        assertEquals(-5, ledgerDelta());
        assertEquals(POLICY_VERSION, ledgerPolicyVersion());
    }

    @Test
    void awayAt29Minutes59SecondsDoesNotTimeout() {
        long bookingId = insertBooking("mysql-away-before", "AWAY", CHECK_IN_DEADLINE, SLOT_START);

        int released = bookingEngineService.releaseExpiredBookings(
                200,
                instant(SLOT_START.plusMinutes(29).plusSeconds(59)));

        assertEquals(0, released);
        assertEquals("AWAY", bookingState(bookingId));
        assertNull(bookingSettleReason(bookingId));
        assertEquals(0, ledgerCount());
    }

    @Test
    void awayAt30MinutesTimesOutUsingDefault30AndV6Delta() {
        long bookingId = insertBooking("mysql-away-timeout", "AWAY", CHECK_IN_DEADLINE, SLOT_START);

        int released = bookingEngineService.releaseExpiredBookings(
                200,
                instant(SLOT_START.plusMinutes(30)));

        assertEquals(1, released);
        assertEquals("FINISHED", bookingState(bookingId));
        assertEquals("AWAY_TIMEOUT", bookingSettleReason(bookingId));
        assertEquals("R_AWAY_TIMEOUT", ledgerRuleCode());
        assertEquals(-2, ledgerDelta());
        assertEquals(POLICY_VERSION, ledgerPolicyVersion());
    }

    private static void migrateTo(String target) {
        var configuration = Flyway.configure()
                .dataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword())
                .locations("classpath:db/migration");
        if (target != null) {
            configuration.target(target);
        }
        configuration.load().migrate();
    }

    private static String paramsText(JdbcTemplate jdbc) {
        return jdbc.queryForObject(
                "SELECT params FROM policy_version WHERE version = ?",
                String.class,
                POLICY_VERSION);
    }

    private static String paramsBinary(JdbcTemplate jdbc) {
        return jdbc.queryForObject(
                "SELECT HEX(params) FROM policy_version WHERE version = ?",
                String.class,
                POLICY_VERSION);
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
                VALUES (?, ?, ?, ?, ?, ?, 15, ?, ?)
                """,
                userId,
                seatId,
                SLOT_START,
                SLOT_END,
                state,
                POLICY_VERSION,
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
}

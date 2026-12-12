package com.seatwise.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

@Testcontainers(disabledWithoutDocker = true)
class LegacyIdempotencyMysqlTest {

    private static final String POLICY_KEY = "0190a5e2-0b7e-7c3a-9f10-3f9b0c6d2a21";
    private static final String EMOJI_BUSINESS_KEY = "座位😀";

    @Container
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
            .withDatabaseName("seatwise")
            .withUsername("seatwise_migrator")
            .withPassword("seatwise_migrator")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("mysql-test-init.sql"),
                    "/docker-entrypoint-initdb.d/01-seatwise-test-users.sql");

    @Test
    void v11FlagsOldRowsAndMatchesNonBmpBusinessLockLength() throws Exception {
        JdbcTemplate root = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()));
        flyway("8");
        String paramsText = root.queryForObject(
                "SELECT params FROM policy_version WHERE version = 1", String.class);
        String paramsHex = root.queryForObject(
                "SELECT HEX(params) FROM policy_version WHERE version = 1", String.class);

        root.update("""
                INSERT INTO idempotency (business_key, op, version, result_ref)
                VALUES (?, 'ACTIVATE', '1', 'policy:1'),
                       (?, 'CREATE', '1', 'booking:1')
                """, POLICY_KEY, EMOJI_BUSINESS_KEY);
        String businessKeyPolicy = root.queryForObject(
                "SELECT CONCAT(business_key, ':', op, ':', version, ':', result_ref) "
                        + "FROM idempotency WHERE business_key = ?",
                String.class,
                POLICY_KEY);

        flyway("11");

        assertEquals(paramsText, root.queryForObject(
                "SELECT params FROM policy_version WHERE version = 1", String.class));
        assertEquals(paramsHex, root.queryForObject(
                "SELECT HEX(params) FROM policy_version WHERE version = 1", String.class));
        assertEquals(businessKeyPolicy, root.queryForObject(
                "SELECT CONCAT(business_key, ':', op, ':', version, ':', result_ref) "
                        + "FROM idempotency WHERE business_key = ?",
                String.class,
                POLICY_KEY));

        assertEquals(POLICY_KEY, root.queryForObject(
                "SELECT client_key FROM idempotency WHERE business_key = ?", String.class, POLICY_KEY));
        assertEquals(Boolean.TRUE, root.queryForObject(
                "SELECT legacy_response FROM idempotency WHERE business_key = ?",
                Boolean.class,
                POLICY_KEY));
        assertNull(root.queryForObject(
                "SELECT response_body FROM idempotency WHERE business_key = ?",
                String.class,
                POLICY_KEY));

        assertEquals(Boolean.TRUE, root.queryForObject(
                "SELECT legacy_response FROM idempotency_lock WHERE lock_key = ?",
                Boolean.class,
                "client:" + POLICY_KEY));
        assertEquals(Boolean.TRUE, root.queryForObject(
                "SELECT legacy_response FROM idempotency_lock WHERE lock_key = ?",
                Boolean.class,
                "business:36:" + POLICY_KEY + ":ACTIVATE:1"));

        String expectedEmojiLock =
                "business:3:" + EMOJI_BUSINESS_KEY + ":CREATE:1";
        assertEquals(1, root.queryForObject(
                "SELECT COUNT(*) FROM idempotency_lock WHERE lock_key = ?",
                Integer.class,
                expectedEmojiLock));
        assertEquals(0, root.queryForObject(
                "SELECT COUNT(*) FROM idempotency_lock WHERE lock_key = ?",
                Integer.class,
                "business:4:" + EMOJI_BUSINESS_KEY + ":CREATE:1"));

        DriverManagerDataSource appDataSource = new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), "seatwise_app", "seatwise_app");
        JdbcTemplate app = new JdbcTemplate(appDataSource);
        assertTrue(app.queryForObject("SELECT CURRENT_USER()", String.class).startsWith("seatwise_app@"));
        IdempotencyService idempotencyService = new IdempotencyService(app);
        int locksBefore = app.queryForObject("SELECT COUNT(*) FROM idempotency_lock", Integer.class);
        Optional<IdempotencyService.Replay> replay =
                idempotencyService.claimBusinessResult(EMOJI_BUSINESS_KEY, "CREATE", "1");
        assertTrue(replay.isPresent());
        assertEquals(EMOJI_BUSINESS_KEY, replay.orElseThrow().businessKey());
        assertTrue(replay.orElseThrow().legacyResponse());
        assertEquals(locksBefore, app.queryForObject(
                "SELECT COUNT(*) FROM idempotency_lock", Integer.class));

        List<String> grants = root.queryForList("SHOW GRANTS FOR 'seatwise_app'@'%'", String.class);
        assertTrue(grants.stream().anyMatch(
                grant -> grant.contains("SELECT, INSERT, UPDATE ON `seatwise`.`idempotency_lock`")));
        assertFalse(grants.stream().anyMatch(grant -> grant.contains("ALL PRIVILEGES")));
        assertThrows(DataAccessException.class,
                () -> app.update("UPDATE credit_ledger SET delta = delta WHERE 1 = 0"));
        assertThrows(DataAccessException.class,
                () -> app.update("DELETE FROM credit_ledger WHERE 1 = 0"));

        root.update("""
                INSERT INTO idempotency (client_key, business_key, op, version, result_ref)
                VALUES ('0190a5e2-0b7e-7c3a-9f10-3f9b0c6d2a22', 'new-business', 'CREATE', '1', '1')
                """);
        assertFalse(root.queryForObject(
                "SELECT legacy_response FROM idempotency WHERE business_key = 'new-business'",
                Boolean.class));

        root.update("""
                INSERT INTO idempotency
                    (business_key, op, version, result_ref, response_status, response_body)
                VALUES ('adopt-business', 'CREATE', '1', 'bkg:1', 201, '{\"id\":\"bkg_1\"}')
                """);
        TransactionTemplate transaction = new TransactionTemplate(
                new DataSourceTransactionManager(appDataSource));
        transaction.executeWithoutResult(status -> idempotencyService.recordClientKey(
                "adopt-client", "adopt-business", "CREATE", "1", "bkg:1"));
        assertEquals("adopt-client", root.queryForObject(
                "SELECT client_key FROM idempotency WHERE business_key = 'adopt-business'",
                String.class));
        assertEquals(Boolean.FALSE, root.queryForObject(
                "SELECT legacy_response FROM idempotency WHERE business_key = 'adopt-business'",
                Boolean.class));
    }

    private static void flyway(String target) {
        Flyway.configure()
                .dataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword())
                .target(MigrationVersion.fromVersion(target))
                .load()
                .migrate();
    }
}

package com.seatwise.prediction;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** 7.7 / ADR-4: the prediction account may only write its result tables. */
class PredictionReadOnlyTest {

    private static final Path ENV = Path.of("..", ".env");

    @Test
    void readOnlyAccountCannotWriteBusinessRowsOrModelPointers() throws Exception {
        Properties env = loadEnv();
        String password = setting(env, "SEATWISE_RO_TEST_PASSWORD", "SEATWISE_RO_PASSWORD", "");
        assumeTrue(!password.isBlank(),
                "SEATWISE_RO_TEST_PASSWORD/SEATWISE_RO_PASSWORD missing; skipping MySQL check");

        String url = setting(env, "SEATWISE_RO_TEST_URL", "SPRING_DATASOURCE_URL",
                "jdbc:mysql://localhost:3306/seatwise");
        assumeTrue(canConnect(url, password), "MySQL is not reachable; skipping read-only probe");

        assertDenied(url, password, "INSERT INTO booking (user_id, seat_id, slot_start, slot_end, state)"
                + " VALUES ('ro_probe', 1, UTC_TIMESTAMP(), UTC_TIMESTAMP(), 'FINISHED')");
        assertDenied(url, password, "INSERT INTO credit_ledger (user_id, reason, delta)"
                + " VALUES ('ro_probe', 'NO_SHOW', -1)");
        assertDenied(url, password, "INSERT INTO policy_version (version, params, status, operator, reason)"
                + " VALUES (999999, '{}', 'DRAFT', 'ro_probe', 'ro_probe')");
        assertDenied(url, password, "UPDATE model_version SET status = 'ACTIVE'"
                + " WHERE model_version = 'd2-2026w51'");
    }

    private static void assertDenied(String url, String password, String sql) {
        SQLException failure = assertThrows(SQLException.class,
                () -> execute(url, password, sql), "write should be denied: " + sql);
        assertTrue(Set.of(1142, 1044).contains(failure.getErrorCode()),
                "unexpected error code " + failure.getErrorCode() + " for " + sql);
    }

    private static void execute(String url, String password, String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(url, "seatwise_ro", password);
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        }
    }

    private static boolean canConnect(String url, String password) {
        try (Connection ignored = DriverManager.getConnection(url, "seatwise_ro", password)) {
            return true;
        } catch (SQLException exception) {
            return false;
        }
    }

    private static String setting(Properties env, String primary, String fallback,
            String defaultValue) {
        String value = System.getenv(primary);
        if (value == null || value.isBlank()) {
            value = env.getProperty(primary);
        }
        if (value == null || value.isBlank()) {
            value = env.getProperty(fallback);
        }
        return value == null || value.isBlank() ? defaultValue : value;
    }

    private static Properties loadEnv() throws IOException {
        Properties properties = new Properties();
        if (!Files.exists(ENV)) {
            return properties;
        }
        for (String line : Files.readAllLines(ENV)) {
            int equals = line.indexOf('=');
            if (equals > 0 && !line.startsWith("#")) {
                properties.setProperty(line.substring(0, equals).trim(), line.substring(equals + 1).trim());
            }
        }
        return properties;
    }
}

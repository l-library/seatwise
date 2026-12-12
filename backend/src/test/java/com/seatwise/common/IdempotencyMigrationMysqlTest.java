package com.seatwise.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

@Testcontainers(disabledWithoutDocker = true)
class IdempotencyMigrationMysqlTest {

    @Container
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
            .withDatabaseName("seatwise")
            .withUsername("seatwise_migrator")
            .withPassword("seatwise_migrator")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("mysql-test-init.sql"),
                    "/docker-entrypoint-initdb.d/01-seatwise-test-users.sql");

    @Test
    void backfillsLegacyPolicyKeysWithoutOverwritingAnExistingOwner() throws Exception {
        flyway("8");
        String collisionKey = "0190a5e2-0b7e-7c3a-9f10-3f9b0c6d2a11";
        String policyKey = "0190a5e2-0b7e-7c3a-9f10-3f9b0c6d2a12";
        String repeatedKey = "0190a5e2-0b7e-7c3a-9f10-3f9b0c6d2a13";
        try (Connection connection = root();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                    INSERT INTO idempotency (client_key, business_key, op, version, result_ref)
                    VALUES (NULL, '%s', 'ACTIVATE', '1', 'policy:1'),
                           ('%s', 'booking-business', 'CREATE', '1', '1'),
                           (NULL, '%s', 'ACTIVATE', '2', 'policy:2'),
                           (NULL, '%s', 'ACTIVATE', '1', 'policy:1'),
                           (NULL, '%s', 'ACTIVATE', '2', 'policy:2')
                    """.formatted(collisionKey, collisionKey, policyKey, repeatedKey, repeatedKey));
        }

        flyway("11");

        try (Connection connection = root();
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("""
                        SELECT business_key, client_key FROM idempotency ORDER BY id
                        """)) {
            rows.next();
            assertNull(rows.getString("client_key"));
            assertEquals(collisionKey, rows.getString("business_key"));
            rows.next();
            assertEquals(collisionKey, rows.getString("client_key"));
            rows.next();
            assertEquals(policyKey, rows.getString("client_key"));
            rows.next();
            assertEquals(repeatedKey, rows.getString("client_key"));
            rows.next();
            assertNull(rows.getString("client_key"));
        }
        try (Connection connection = root();
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("""
                        SELECT COUNT(*) FROM idempotency_lock
                        WHERE lock_key IN (CONCAT('client:', '%s'), CONCAT('client:', '%s'))
                        """.formatted(policyKey, repeatedKey))) {
            rows.next();
            assertEquals(2, rows.getInt(1));
        }
    }

    private static void flyway(String target) {
        Flyway.configure()
                .dataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword())
                .target(MigrationVersion.fromVersion(target))
                .load()
                .migrate();
    }

    private static Connection root() throws Exception {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
    }
}

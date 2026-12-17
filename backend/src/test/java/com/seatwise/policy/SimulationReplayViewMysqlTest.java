package com.seatwise.policy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/** V27: MySQL applies the replay views and grants them to the read-only account only. */
@Testcontainers(disabledWithoutDocker = true)
class SimulationReplayViewMysqlTest {

    @Container
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
            .withDatabaseName("seatwise")
            .withUsername("seatwise_migrator")
            .withPassword("seatwise_migrator")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("mysql-test-init.sql"),
                    "/docker-entrypoint-initdb.d/01-seatwise-test-users.sql");

    private static JdbcTemplate root;
    private static long zoneSeatBookingId;
    private static long cancelledBookingId;

    @BeforeAll
    static void migrateAndSeed() {
        Flyway.configure()
                .dataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword())
                .load()
                .migrate();
        root = new JdbcTemplate(new DriverManagerDataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()));
        root.update("""
                INSERT INTO zone (id, name, open_from, open_to)
                VALUES ('replay', 'Replay Zone', '00:00', '23:59')
                """);
        root.update("INSERT INTO seat (zone_id, label, status) VALUES ('replay', 'R-01', 'ACTIVE')");
        root.update("INSERT INTO seat (zone_id, label, status) VALUES ('replay', 'R-02', 'ACTIVE')");
        root.update("INSERT INTO seat (zone_id, label, status) VALUES ('replay', 'R-03', 'DISABLED')");
        root.update("""
                INSERT INTO zone (id, name, open_from, open_to, status)
                VALUES ('replay-closed', 'Closed Replay Zone', '00:00', '23:59', 'CLOSED')
                """);
        root.update("INSERT INTO seat (zone_id, label, status) VALUES ('replay-closed', 'C-01', 'ACTIVE')");
        Long seatId = root.queryForObject("SELECT id FROM seat WHERE label = 'R-01'", Long.class);
        Integer policyVersion = root.queryForObject(
                "SELECT version FROM policy_version ORDER BY version DESC LIMIT 1", Integer.class);
        LocalDateTime start = LocalDateTime.of(2026, 11, 20, 10, 0);
        root.update("""
                INSERT INTO booking (user_id, seat_id, slot_start, slot_end, state, policy_version,
                                     grace_period_minutes, check_in_deadline)
                VALUES ('mysql-replay-user', ?, ?, ?, 'FINISHED', ?, 30, ?)
                """, seatId, start, start.plusMinutes(60), policyVersion, start.plusMinutes(30));
        zoneSeatBookingId = root.queryForObject(
                "SELECT id FROM booking WHERE user_id = 'mysql-replay-user'", Long.class);
        root.update("""
                INSERT INTO booking_event (booking_id, event, actor, at)
                VALUES (?, 'STATE_IN_USE', 'mysql-replay-user', ?), (?, 'CREATED', 'mysql-replay-user', ?)
                """, zoneSeatBookingId, start.plusMinutes(2), zoneSeatBookingId, start.minusHours(1));
        root.update("""
                INSERT INTO booking (user_id, seat_id, slot_start, slot_end, state, policy_version,
                                     grace_period_minutes, check_in_deadline)
                VALUES ('mysql-cancelled-user', ?, ?, ?, 'CANCELLED', ?, 30, ?)
                """, seatId, start.plusHours(2), start.plusHours(3), policyVersion, start.plusHours(2).plusMinutes(30));
        cancelledBookingId = root.queryForObject(
                "SELECT id FROM booking WHERE user_id = 'mysql-cancelled-user'", Long.class);
    }

    @Test
    void replayViewsAreAppliedAndReadableOnlyThroughReadOnlyGrant() throws Exception {
        assertEquals(1, root.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '27' AND success = 1", Integer.class));
        String expectedRef = root.queryForObject("SELECT SHA2('mysql-replay-user', 256)", String.class);

        try (Connection connection = readOnly();
                Statement statement = connection.createStatement()) {
            try (ResultSet events = statement.executeQuery("""
                    SELECT booking_id, user_ref, zone_id, event_name, event_at
                    FROM v_simulation_booking_events
                    """)) {
                int rows = 0;
                while (events.next()) {
                    rows++;
                    assertEquals(zoneSeatBookingId, events.getLong("booking_id"));
                    assertEquals(expectedRef, events.getString("user_ref"));
                    assertEquals("replay", events.getString("zone_id"));
                    assertEquals("STATE_IN_USE", events.getString("event_name"));
                    assertTrue(events.getTimestamp("event_at").toLocalDateTime()
                            .equals(LocalDateTime.of(2026, 11, 20, 10, 2)));
                }
                assertEquals(1, rows);
            }
            try (ResultSet capacity = statement.executeQuery(
                    "SELECT active_seats, open_minutes FROM v_simulation_zone_capacity WHERE zone_id = 'replay'")) {
                assertTrue(capacity.next());
                assertEquals(2, capacity.getInt("active_seats"));
                assertEquals(1439, capacity.getInt("open_minutes"));
                assertFalse(capacity.next());
            }
            try (ResultSet closed = statement.executeQuery(
                    "SELECT COUNT(*) FROM v_simulation_zone_capacity WHERE zone_id = 'replay-closed'")) {
                assertTrue(closed.next());
                assertEquals(0, closed.getInt(1));
            }
        }

        SQLException denied = assertThrows(SQLException.class, () -> {
            try (Connection connection = readOnly();
                    Statement statement = connection.createStatement();
                    ResultSet ignored = statement.executeQuery(
                            "SELECT user_id FROM booking WHERE id = " + cancelledBookingId)) {
                ignored.next();
            }
        });
        assertTrue(Set.of(1142, 1044).contains(denied.getErrorCode()),
                "unexpected error code " + denied.getErrorCode());
        List<String> plaintext = root.queryForList(
                "SELECT DISTINCT user_ref FROM v_simulation_booking_events", String.class);
        assertTrue(plaintext.stream().noneMatch(value -> value.contains("mysql-replay-user")));
    }

    private static Connection readOnly() throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), "seatwise_ro", "seatwise_ro");
    }
}

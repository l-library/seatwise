package com.seatwise.booking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
class WaitlistMysqlRejoinTest {

    @Container
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
            .withDatabaseName("seatwise")
            .withUsername("seatwise_migrator")
            .withPassword("seatwise_migrator")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("mysql-test-init.sql"),
                    "/docker-entrypoint-initdb.d/01-seatwise-test-users.sql");

    @Autowired
    private WaitlistService waitlistService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @DynamicPropertySource
    static void mysqlProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", () -> "seatwise_app");
        registry.add("spring.datasource.password", () -> "seatwise_app");
        registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
        registry.add("spring.sql.init.mode", () -> "never");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.url", MYSQL::getJdbcUrl);
        registry.add("spring.flyway.user", () -> "root");
        registry.add("spring.flyway.password", MYSQL::getPassword);
    }

    @BeforeEach
    void resetDatabase() {
        JdbcTemplate adminJdbc = adminJdbc();
        adminJdbc.update("DELETE FROM idempotency");
        adminJdbc.update("DELETE FROM booking_event");
        adminJdbc.update("DELETE FROM credit_ledger");
        adminJdbc.update("DELETE FROM waiting_list_entry");
        adminJdbc.update("DELETE FROM booking");
        adminJdbc.update("DELETE FROM seat");
        adminJdbc.update("DELETE FROM zone");
        jdbcTemplate.update(
                "INSERT INTO zone (id, name, open_from, open_to) VALUES ('east', 'East', '08:00', '22:00')");
        jdbcTemplate.update(
                "INSERT INTO seat (zone_id, label, status) VALUES ('east', 'E-01', 'ACTIVE')");
    }

    private JdbcTemplate adminJdbc() {
        return new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()));
    }

    @Test
    void leavingThenRejoiningTheSameSlotKeepsHistoryAndCreatesANewRow() {
        OffsetDateTime start = futureStart();
        WaitlistService.WaitlistEntry first = waitlistService.join("mysql-rejoin-user", "east", start, 60);
        waitlistService.leave(first.id(), "mysql-rejoin-user");

        WaitlistService.WaitlistEntry second =
                waitlistService.join("mysql-rejoin-user", "east", start, 60);

        assertNotEquals(first.id(), second.id());
        assertEquals("WAITING", second.status());
        assertEquals("CANCELLED", statusOf(first.id()));
        assertEquals(2, countEntries());
    }

    @Test
    void duplicateActiveJoinIsRejectedByTheActiveUniqueKey() {
        OffsetDateTime start = futureStart();
        WaitlistService.WaitlistEntry first = waitlistService.join("mysql-duplicate-user", "east", start, 60);

        BookingEngineException exception = assertThrows(
                BookingEngineException.class,
                () -> waitlistService.join("mysql-duplicate-user", "east", start, 60));

        assertEquals("WAITLIST_ALREADY_JOINED", exception.code());
        assertEquals(1, countEntries());
        assertEquals("WAITING", statusOf(first.id()));
    }

    @Test
    void capacityOneWithTwoConcurrentJoinsKeepsASingleActiveEntry() throws Exception {
        String originalParams = jdbcTemplate.queryForObject(
                "SELECT params FROM policy_version WHERE status = 'ACTIVE'",
                String.class);
        adminJdbc().update(
                """
                UPDATE policy_version
                SET params = JSON_SET(params, '$.waitlist_capacity_per_slot', 1)
                WHERE status = 'ACTIVE'
                """);
        try {
            OffsetDateTime start = futureStart();
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch begin = new CountDownLatch(1);
            ExecutorService executor = Executors.newFixedThreadPool(2);
            try {
                List<Future<String>> attempts = new ArrayList<>();
                for (int index = 0; index < 2; index++) {
                    String user = "mysql-capacity-one-user-" + index;
                    attempts.add(executor.submit(() -> {
                        ready.countDown();
                        begin.await();
                        try {
                            waitlistService.join(user, "east", start, 60);
                            return "JOINED";
                        } catch (BookingEngineException exception) {
                            if ("WAITLIST_FULL".equals(exception.code())) {
                                return "WAITLIST_FULL";
                            }
                            throw exception;
                        }
                    }));
                }
                assertTrue(ready.await(10, TimeUnit.SECONDS));
                begin.countDown();
                List<String> results = new ArrayList<>();
                for (Future<String> attempt : attempts) {
                    results.add(attempt.get(30, TimeUnit.SECONDS));
                }
                assertEquals(1, results.stream().filter("JOINED"::equals).count());
                assertEquals(1, results.stream().filter("WAITLIST_FULL"::equals).count());
                assertEquals(
                        1,
                        jdbcTemplate.queryForObject(
                                "SELECT COUNT(*) FROM waiting_list_entry WHERE status = 'WAITING'",
                                Integer.class));
            } finally {
                executor.shutdownNow();
            }
        } finally {
            adminJdbc().update(
                    "UPDATE policy_version SET params = ? WHERE status = 'ACTIVE'",
                    originalParams);
        }
    }

    @Test
    void concurrentJoinsForDifferentZonesDoNotDeadlockOnTheQueueIndex() throws Exception {
        OffsetDateTime start = futureStart();
        for (int index = 0; index < 8; index++) {
            jdbcTemplate.update(
                    "INSERT INTO zone (id, name, open_from, open_to) VALUES (?, ?, '08:00', '22:00')",
                    "probe-" + index,
                    "Probe " + index);
        }
        CountDownLatch ready = new CountDownLatch(8);
        CountDownLatch begin = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(8);
        try {
            List<Future<Long>> attempts = new ArrayList<>();
            for (int index = 0; index < 8; index++) {
                String user = "mysql-cross-zone-user-" + index;
                String zone = "probe-" + index;
                attempts.add(executor.submit(() -> {
                    ready.countDown();
                    begin.await();
                    return waitlistService.join(user, zone, start, 60).id();
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            begin.countDown();
            for (Future<Long> attempt : attempts) {
                attempt.get(30, TimeUnit.SECONDS);
            }
            assertEquals(
                    8,
                    jdbcTemplate.queryForObject(
                            "SELECT COUNT(*) FROM waiting_list_entry WHERE status = 'WAITING'",
                            Integer.class));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void concurrentCapacityCheckNeverExceedsThePolicyLimit() throws Exception {
        OffsetDateTime start = futureStart();
        CountDownLatch ready = new CountDownLatch(21);
        CountDownLatch begin = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(21);
        try {
            List<Future<String>> attempts = new ArrayList<>();
            for (int index = 0; index < 21; index++) {
                String user = "mysql-capacity-user-" + index;
                attempts.add(executor.submit(() -> {
                    ready.countDown();
                    begin.await();
                    try {
                        waitlistService.join(user, "east", start, 60);
                        return "JOINED";
                    } catch (BookingEngineException exception) {
                        if ("WAITLIST_FULL".equals(exception.code())) {
                            return "WAITLIST_FULL";
                        }
                        throw exception;
                    }
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            begin.countDown();
            List<String> results = new ArrayList<>();
            for (Future<String> attempt : attempts) {
                results.add(attempt.get(30, TimeUnit.SECONDS));
            }
            assertEquals(20, results.stream().filter("JOINED"::equals).count());
            assertEquals(1, results.stream().filter("WAITLIST_FULL"::equals).count());
            assertEquals(
                    20,
                    jdbcTemplate.queryForObject(
                            "SELECT COUNT(*) FROM waiting_list_entry WHERE status = 'WAITING'",
                            Integer.class));
        } finally {
            executor.shutdownNow();
        }
    }

    private String statusOf(long entryId) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM waiting_list_entry WHERE id = ?",
                String.class,
                entryId);
    }

    private int countEntries() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM waiting_list_entry", Integer.class);
    }

    private static OffsetDateTime futureStart() {
        ZoneId shanghai = ZoneId.of("Asia/Shanghai");
        return LocalDate.now(shanghai)
                .plusDays(1)
                .atTime(9, 0)
                .atZone(shanghai)
                .toOffsetDateTime();
    }
}

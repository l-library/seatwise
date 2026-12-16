package com.seatwise.booking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
class BookingAwayMysqlConcurrencyTest {

    private static final String USER = "away-cycle-user";
    private static final int VERSION_COLUMN_LENGTH = 32;
    private static final String MAXIMAL_VERSION = "4294967295:18446744073709551615";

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
    private SeatCodeVerifier seatCodeVerifier;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private long firstSeatId;

    @DynamicPropertySource
    static void mysqlProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", () -> "seatwise_app");
        registry.add("spring.datasource.password", () -> "seatwise_app");
        registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "2");
        registry.add("spring.datasource.hikari.minimum-idle", () -> "0");
        registry.add("spring.datasource.hikari.connection-timeout", () -> "2000");
        registry.add("spring.sql.init.mode", () -> "never");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.url", MYSQL::getJdbcUrl);
        registry.add("spring.flyway.user", () -> "root");
        registry.add("spring.flyway.password", () -> MYSQL.getPassword());
    }

    @BeforeEach
    void resetDatabase() {
        JdbcTemplate adminJdbc = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()));
        adminJdbc.update("DELETE FROM idempotency_lock");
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
        firstSeatId = jdbcTemplate.queryForObject(
                "SELECT id FROM seat WHERE label = 'E-01'", Long.class);
    }

    @Test
    void repeatableReadSnapshotTakenBeforeReturnUsesTheNextCyclesAwayAnchor() throws Exception {
        long bookingId = checkedInBooking();
        startAway(bookingId);
        returnFromAway(bookingId);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch snapshotPinned = new CountDownLatch(1);
        CountDownLatch secondCycleCommitted = new CountDownLatch(1);
        try {
            Future<BookingEngineService.BookingRecord> frozen = executor.submit(() ->
                    new TransactionTemplate(transactionManager).execute(status -> {
                        jdbcTemplate.queryForObject(
                                "SELECT COUNT(*) FROM booking_event WHERE booking_id = ?",
                                Integer.class,
                                bookingId);
                        snapshotPinned.countDown();
                        await(secondCycleCommitted);
                        return startAway(bookingId);
                    }));
            Future<?> secondCycle = executor.submit(() -> {
                try {
                    await(snapshotPinned);
                    startAway(bookingId);
                    returnFromAway(bookingId);
                } finally {
                    secondCycleCommitted.countDown();
                }
                return null;
            });

            BookingEngineService.BookingRecord result = frozen.get(30, TimeUnit.SECONDS);
            secondCycle.get(30, TimeUnit.SECONDS);

            assertEquals(BookingState.AWAY, result.state());
            long latestInUseEventId = latestEventId(bookingId, "STATE_IN_USE");
            assertEquals(activePolicyVersion() + ":" + latestInUseEventId, latestVersion("AWAY"),
                    "AWAY must anchor on the newest IN_USE event, not the snapshot taken before the lock");
            assertEquals(3, count("SELECT COUNT(*) FROM booking_event WHERE event = 'STATE_AWAY'"));
            assertEquals(3, count("SELECT COUNT(*) FROM booking_event WHERE event = 'STATE_IN_USE'"));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void repeatableReadSnapshotTakenBeforeAwayStillReturnsWithTheFreshAwayStart() throws Exception {
        long bookingId = checkedInBooking();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch snapshotPinned = new CountDownLatch(1);
        CountDownLatch awayCommitted = new CountDownLatch(1);
        try {
            Future<BookingEngineService.BookingRecord> frozen = executor.submit(() ->
                    new TransactionTemplate(transactionManager).execute(status -> {
                        jdbcTemplate.queryForObject(
                                "SELECT COUNT(*) FROM booking WHERE id = ?", Integer.class, bookingId);
                        snapshotPinned.countDown();
                        await(awayCommitted);
                        return returnFromAway(bookingId);
                    }));
            Future<?> firstAway = executor.submit(() -> {
                try {
                    await(snapshotPinned);
                    startAway(bookingId);
                } finally {
                    awayCommitted.countDown();
                }
                return null;
            });

            BookingEngineService.BookingRecord result = frozen.get(30, TimeUnit.SECONDS);
            firstAway.get(30, TimeUnit.SECONDS);

            assertEquals(BookingState.IN_USE, result.state());
            assertNull(result.awayStartedAt());
            long awayEventId = latestEventId(bookingId, "STATE_AWAY");
            assertEquals(activePolicyVersion() + ":" + awayEventId, latestVersion("RETURN"),
                    "RETURN must version itself by the newest AWAY event");
            assertEquals(1, count("SELECT COUNT(*) FROM booking_event WHERE event = 'STATE_AWAY'"));
            assertEquals(2, count("SELECT COUNT(*) FROM booking_event WHERE event = 'STATE_IN_USE'"));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void concurrentSameClientKeyAwayRunsOnce() throws Exception {
        long bookingId = checkedInBooking();
        String key = UUID.randomUUID().toString();

        List<BookingEngineService.BookingRecord> results = runConcurrently(
                () -> bookingEngineService.startAway(bookingId, USER, key),
                () -> bookingEngineService.startAway(bookingId, USER, key));

        assertEquals(BookingState.AWAY, results.get(0).state());
        assertEquals(BookingState.AWAY, results.get(1).state());
        assertEquals(1, count("SELECT COUNT(*) FROM booking_event WHERE event = 'STATE_AWAY'"));
        assertEquals(1, count("SELECT COUNT(*) FROM idempotency WHERE client_key = '" + key + "'"));
    }

    @Test
    void concurrentDifferentClientKeysAwayRunsOnce() throws Exception {
        long bookingId = checkedInBooking();

        List<BookingEngineService.BookingRecord> results = runConcurrently(
                () -> startAway(bookingId),
                () -> startAway(bookingId));

        assertEquals(BookingState.AWAY, results.get(0).state());
        assertEquals(BookingState.AWAY, results.get(1).state());
        assertEquals(1, count("SELECT COUNT(*) FROM booking_event WHERE event = 'STATE_AWAY'"));
        assertEquals(1, count("SELECT COUNT(*) FROM booking_event WHERE event = 'STATE_IN_USE'"));
    }

    @Test
    void anchorLockingReadWorksForTheRuntimeRoleAndTheVersionFitsVarchar32() throws Exception {
        String limitedUser = "away_anchor_runtime";
        try (Connection root = DriverManager.getConnection(
                        MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
                Statement statement = root.createStatement()) {
            statement.execute("CREATE USER '" + limitedUser + "'@'%' IDENTIFIED BY 'runtime'");
            statement.execute(
                    "GRANT SELECT, INSERT, UPDATE ON seatwise.booking_event TO '" + limitedUser + "'@'%'");
        }
        long bookingId = checkedInBooking();

        try (Connection connection = DriverManager.getConnection(
                        MYSQL.getJdbcUrl(), limitedUser, "runtime")) {
            connection.setAutoCommit(false);
            try (PreparedStatement select = connection.prepareStatement(
                    "SELECT id FROM booking_event WHERE booking_id = ? AND event = ? "
                            + "ORDER BY id DESC LIMIT 1 FOR UPDATE")) {
                select.setLong(1, bookingId);
                select.setString(2, "STATE_IN_USE");
                try (ResultSet rows = select.executeQuery()) {
                    assertTrue(rows.next(), "the anchor locking read returns the current event");
                }
            }
            connection.rollback();
        } finally {
            try (Connection root = DriverManager.getConnection(
                            MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
                    Statement statement = root.createStatement()) {
                statement.execute("DROP USER IF EXISTS '" + limitedUser + "'@'%'");
            }
        }

        Integer versionLength = jdbcTemplate.queryForObject(
                """
                SELECT CHARACTER_MAXIMUM_LENGTH FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'idempotency'
                    AND COLUMN_NAME = 'version'
                """,
                Integer.class);
        assertEquals(VERSION_COLUMN_LENGTH, versionLength);
        assertEquals(31, MAXIMAL_VERSION.length());
        jdbcTemplate.update(
                "INSERT INTO idempotency (business_key, op, version, result_ref) VALUES (?, ?, ?, ?)",
                "capacity-boundary",
                "AWAY",
                MAXIMAL_VERSION,
                "1");
        assertEquals(MAXIMAL_VERSION, jdbcTemplate.queryForObject(
                "SELECT version FROM idempotency WHERE business_key = 'capacity-boundary'",
                String.class));

        Map<String, Object> plan = jdbcTemplate.queryForMap(
                "EXPLAIN SELECT id FROM booking_event WHERE booking_id = ? AND event = ? "
                        + "ORDER BY id DESC LIMIT 1",
                bookingId,
                "STATE_IN_USE");
        String usedIndex = plan.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase("key"))
                .map(entry -> String.valueOf(entry.getValue()))
                .findFirst()
                .orElse("");
        assertEquals("idx_booking_event_booking_event_id", usedIndex);
    }

    private long checkedInBooking() {
        OffsetDateTime start = futureStart();
        BookingEngineService.BookingRecord booking = bookingEngineService.create(
                USER, firstSeatId, start, 60, UUID.randomUUID().toString());
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        jdbcTemplate.update(
                "UPDATE booking SET slot_start = ?, slot_end = ? WHERE id = ?",
                now.minusMinutes(1),
                now.plusMinutes(59),
                booking.id());
        String seatCode = seatCodeVerifier.issue(
                booking.id(), booking.seatId(), Instant.now().plusSeconds(300));
        bookingEngineService.checkIn(
                booking.id(), USER, seatCode, UUID.randomUUID().toString());
        return booking.id();
    }

    private BookingEngineService.BookingRecord startAway(long bookingId) {
        return bookingEngineService.startAway(bookingId, USER, UUID.randomUUID().toString());
    }

    private BookingEngineService.BookingRecord returnFromAway(long bookingId) {
        return bookingEngineService.returnFromAway(bookingId, USER, UUID.randomUUID().toString());
    }

    private long latestEventId(long bookingId, String event) {
        Long id = jdbcTemplate.queryForObject(
                "SELECT MAX(id) FROM booking_event WHERE booking_id = ? AND event = ?",
                Long.class,
                bookingId,
                event);
        return id == null ? 0 : id;
    }

    private String latestVersion(String operation) {
        return jdbcTemplate.queryForObject(
                "SELECT version FROM idempotency WHERE op = ? ORDER BY id DESC LIMIT 1",
                String.class,
                operation);
    }

    private int count(String sql) {
        Integer count = jdbcTemplate.queryForObject(sql, Integer.class);
        return count == null ? 0 : count;
    }

    private int activePolicyVersion() {
        Integer version = jdbcTemplate.queryForObject(
                "SELECT version FROM policy_version WHERE status = 'ACTIVE'", Integer.class);
        return version == null ? 1 : version;
    }

    private static OffsetDateTime futureStart() {
        return LocalDate.now(ZoneOffset.UTC)
                .plusDays(30)
                .atTime(10, 0)
                .atOffset(ZoneOffset.UTC);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "latch timed out");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }

    private static <T> List<T> runConcurrently(Callable<T> first, Callable<T> second) throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch begin = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            List<Future<T>> futures = List.of(
                    executor.submit(() -> {
                        ready.countDown();
                        begin.await();
                        return first.call();
                    }),
                    executor.submit(() -> {
                        ready.countDown();
                        begin.await();
                        return second.call();
                    }));
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            begin.countDown();
            return List.of(
                    futures.get(0).get(30, TimeUnit.SECONDS),
                    futures.get(1).get(30, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
    }
}

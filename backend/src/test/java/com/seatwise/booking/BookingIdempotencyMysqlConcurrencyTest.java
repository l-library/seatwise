package com.seatwise.booking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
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
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
class BookingIdempotencyMysqlConcurrencyTest {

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
    private WaitlistService waitlistService;

    @Autowired
    private SeatCodeVerifier seatCodeVerifier;

    @Autowired
    private JdbcTemplate jdbcTemplate;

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
        jdbcTemplate.update(
                "INSERT INTO seat (zone_id, label, status) VALUES ('east', 'E-02', 'ACTIVE')");
        firstSeatId = jdbcTemplate.queryForObject(
                "SELECT id FROM seat WHERE label = 'E-01'",
                Long.class);
    }

    @Test
    void sameClientKeyConcurrentCreateRunsOnceAndBothRequestsReplay() throws Exception {
        OffsetDateTime start = futureStart();
        String key = UUID.randomUUID().toString();

        List<BookingEngineService.BookingRecord> results = runConcurrently(
                () -> bookingEngineService.create("idem-create-user", firstSeatId, start, 60, key),
                () -> bookingEngineService.create("idem-create-user", firstSeatId, start, 60, key));

        assertEquals(results.get(0).id(), results.get(1).id());
        assertEquals(1, count("SELECT COUNT(*) FROM booking"));
        assertEquals(1, count("SELECT COUNT(*) FROM booking_event WHERE event = 'BOOKING_CREATED'"));
        assertEquals(1, count("SELECT COUNT(*) FROM idempotency WHERE client_key = '" + key + "'"));

        BookingEngineService.BookingRecord retry =
                bookingEngineService.create("idem-create-user", firstSeatId, start, 60, key);
        assertEquals(results.get(0).id(), retry.id());
        assertEquals(1, count("SELECT COUNT(*) FROM booking"));
    }

    @Test
    void sameClientKeyConcurrentCheckInRunsOnceAndBothRequestsReplay() throws Exception {
        OffsetDateTime start = futureStart();
        BookingEngineService.BookingRecord booking = bookingEngineService.create(
                "idem-checkin-user", firstSeatId, start, 60, UUID.randomUUID().toString());
        markBookingStarted(booking.id());
        String key = UUID.randomUUID().toString();
        String seatCode = seatCodeVerifier.issue(
                booking.id(),
                booking.seatId(),
                Instant.now().plusSeconds(300));

        List<BookingEngineService.BookingRecord> results = runConcurrently(
                () -> bookingEngineService.checkIn(booking.id(), "idem-checkin-user", seatCode, key),
                () -> bookingEngineService.checkIn(booking.id(), "idem-checkin-user", seatCode, key));

        assertEquals(BookingState.IN_USE, results.get(0).state());
        assertEquals(BookingState.IN_USE, results.get(1).state());
        assertEquals(1, count("SELECT COUNT(*) FROM booking_event WHERE event = 'STATE_IN_USE'"));
        assertEquals(1, count("SELECT COUNT(*) FROM idempotency WHERE client_key = '" + key + "'"));
    }

    @Test
    void sameClientKeyConcurrentReleaseRunsOnceAndAppendsOneLedgerEntry() throws Exception {
        OffsetDateTime start = futureStart();
        BookingEngineService.BookingRecord booking = bookingEngineService.create(
                "idem-release-user", firstSeatId, start, 60, UUID.randomUUID().toString());
        markBookingStarted(booking.id());
        String seatCode = seatCodeVerifier.issue(
                booking.id(), booking.seatId(), Instant.now().plusSeconds(300));
        bookingEngineService.checkIn(booking.id(), "idem-release-user", seatCode,
                UUID.randomUUID().toString());
        String key = UUID.randomUUID().toString();

        List<BookingEngineService.BookingRecord> results = runConcurrently(
                () -> bookingEngineService.release(booking.id(), "idem-release-user", key),
                () -> bookingEngineService.release(booking.id(), "idem-release-user", key));

        assertEquals(BookingState.FINISHED, results.get(0).state());
        assertEquals(BookingState.FINISHED, results.get(1).state());
        assertEquals(1, count("SELECT COUNT(*) FROM booking_event WHERE event = 'STATE_FINISHED'"));
        assertEquals(1, count("SELECT COUNT(*) FROM credit_ledger"));
        assertEquals(1, count("SELECT SUM(delta) FROM credit_ledger"));
        assertEquals(1, count("SELECT COUNT(*) FROM idempotency WHERE client_key = '" + key + "'"));
    }

    @Test
    void sameClientKeyConcurrentWaitlistConfirmRunsOnceAndBothRequestsReplay() throws Exception {
        OffsetDateTime start = futureStart();
        WaitlistService.WaitlistEntry entry =
                waitlistService.join("idem-confirm-user", "east", start, 60);
        assertEquals(
                1,
                waitlistService.processAvailableWaitlists(20, LocalDateTime.now(ZoneOffset.UTC)));
        Long offeredBookingId = jdbcTemplate.queryForObject(
                "SELECT offered_booking_id FROM waiting_list_entry WHERE id = ?",
                Long.class,
                entry.id());
        assertTrue(offeredBookingId != null);
        String key = UUID.randomUUID().toString();

        List<BookingEngineService.BookingRecord> results = runConcurrently(
                () -> waitlistService.confirm(entry.id(), "idem-confirm-user", key),
                () -> waitlistService.confirm(entry.id(), "idem-confirm-user", key));

        assertEquals(offeredBookingId, results.get(0).id());
        assertEquals(offeredBookingId, results.get(1).id());
        assertEquals(
                "CONFIRMED",
                jdbcTemplate.queryForObject(
                        "SELECT status FROM waiting_list_entry WHERE id = ?",
                        String.class,
                        entry.id()));
        assertEquals(1, count("SELECT COUNT(*) FROM booking"));
        assertEquals(
                1,
                count("SELECT COUNT(*) FROM idempotency WHERE client_key = '" + key
                        + "' AND op = 'CONFIRM'"));
    }

    @Test
    void differentClientKeysForTheSameCreateReplayTheFirstResult() throws Exception {
        OffsetDateTime start = futureStart();

        List<BookingEngineService.BookingRecord> results = runConcurrently(
                () -> bookingEngineService.create("idem-business-user", firstSeatId, start, 60,
                        UUID.randomUUID().toString()),
                () -> bookingEngineService.create("idem-business-user", firstSeatId, start, 60,
                        UUID.randomUUID().toString()));

        assertEquals(results.get(0).id(), results.get(1).id());
        assertEquals(1, count("SELECT COUNT(*) FROM booking"));
        assertEquals(1, count("SELECT COUNT(*) FROM booking_event WHERE event = 'BOOKING_CREATED'"));
    }

    @Test
    void rolledBackClaimDoesNotBlockTheSameClientKeyRetry() throws Exception {
        OffsetDateTime start = futureStart();
        String key = UUID.randomUUID().toString();
        Long inactiveSeatId = jdbcTemplate.queryForObject(
                "SELECT id FROM seat WHERE label = 'E-02'",
                Long.class);
        jdbcTemplate.update("UPDATE seat SET status = 'DISABLED' WHERE id = ?", inactiveSeatId);

        try {
            bookingEngineService.create("idem-rollback-user", inactiveSeatId, start, 60, key);
        } catch (BookingEngineException exception) {
            assertEquals("RULE_VIOLATION", exception.code());
        }

        BookingEngineService.BookingRecord booking =
                bookingEngineService.create("idem-rollback-user", firstSeatId, start, 60, key);

        assertEquals(1, count("SELECT COUNT(*) FROM booking"));
        assertEquals(booking.id(), jdbcTemplate.queryForObject(
                "SELECT id FROM booking WHERE user_id = 'idem-rollback-user'",
                Long.class));
        assertEquals(1, count("SELECT COUNT(*) FROM idempotency WHERE client_key = '" + key + "'"));
    }

    @Test
    void lockTableWorksWithTheRuntimeGrantSet() throws Exception {
        String lockKey = "client:" + UUID.randomUUID();
        try (Connection connection = DriverManager.getConnection(
                MYSQL.getJdbcUrl(), "seatwise_app", "seatwise_app")) {
            connection.setAutoCommit(false);
            try (var insert = connection.prepareStatement(
                    "INSERT INTO idempotency_lock (lock_key) VALUES (?) "
                            + "ON DUPLICATE KEY UPDATE lock_key = lock_key")) {
                insert.setString(1, lockKey);
                insert.executeUpdate();
            }
            try (var select = connection.prepareStatement(
                    "SELECT lock_key FROM idempotency_lock WHERE lock_key = ? FOR UPDATE")) {
                select.setString(1, lockKey);
                try (ResultSet rows = select.executeQuery()) {
                    assertTrue(rows.next());
                }
            }
            try (var update = connection.prepareStatement(
                    "UPDATE idempotency_lock SET op = 'CREATE' WHERE lock_key = ?")) {
                update.setString(1, lockKey);
                assertEquals(1, update.executeUpdate());
            }
            connection.commit();
            try (Statement statement = connection.createStatement()) {
                assertThrows(SQLException.class,
                        () -> statement.executeUpdate("DELETE FROM idempotency_lock"));
                assertThrows(SQLException.class,
                        () -> statement.execute("CREATE TABLE app_cannot_ddl (id INT)"));
            }
        }
    }

    private int count(String sql) {
        Integer count = jdbcTemplate.queryForObject(sql, Integer.class);
        return count == null ? 0 : count;
    }

    private void markBookingStarted(long bookingId) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        jdbcTemplate.update(
                "UPDATE booking SET slot_start = ?, slot_end = ? WHERE id = ?",
                now.minusMinutes(1),
                now.plusMinutes(59),
                bookingId);
    }

    private static OffsetDateTime futureStart() {
        return LocalDate.now(ZoneOffset.UTC)
                .plusDays(30)
                .atTime(10, 0)
                .atOffset(ZoneOffset.UTC);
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

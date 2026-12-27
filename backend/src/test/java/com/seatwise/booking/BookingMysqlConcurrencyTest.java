package com.seatwise.booking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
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
@Import(BookingMysqlConcurrencyTest.ClockConfig.class)
class BookingMysqlConcurrencyTest {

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
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private SeatCodeVerifier seatCodeVerifier;

    @Autowired
    private Clock clock;

    @Autowired
    private PlatformTransactionManager transactionManager;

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
        JdbcTemplate adminJdbc = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()));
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
    }

    @Test
    void concurrentOverlappingIntervalsCannotBothBookTheSameSeat() throws Exception {
        OffsetDateTime firstStart = LocalDate.now(ZoneOffset.UTC)
                .plusDays(1)
                .atTime(10, 0)
                .atOffset(ZoneOffset.UTC);
        OffsetDateTime secondStart = firstStart.plusMinutes(30);
        long seatId = jdbcTemplate.queryForObject("SELECT id FROM seat WHERE label = 'E-01'", Long.class);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch begin = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            List<Future<String>> attempts = new ArrayList<>();
            attempts.add(executor.submit(() -> tryCreate("mysql-user-1", seatId, firstStart, ready, begin)));
            attempts.add(executor.submit(() -> tryCreate("mysql-user-2", seatId, secondStart, ready, begin)));
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            begin.countDown();
            List<String> results = List.of(
                    attempts.get(0).get(30, TimeUnit.SECONDS),
                    attempts.get(1).get(30, TimeUnit.SECONDS));

            assertEquals(1, results.stream().filter("CREATED"::equals).count());
            assertEquals(1, results.stream().filter("SEAT_TAKEN"::equals).count());
            assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM booking", Integer.class));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void oneHundredConcurrentMysqlRequestsCannotBookTheSameLastSeat() throws Exception {
        OffsetDateTime start = LocalDate.now(ZoneOffset.UTC)
                .plusDays(1)
                .atTime(10, 0)
                .atOffset(ZoneOffset.UTC);
        long seatId = jdbcTemplate.queryForObject(
                "SELECT id FROM seat WHERE label = 'E-01'", Long.class);
        int users = 100;
        CountDownLatch ready = new CountDownLatch(users);
        CountDownLatch begin = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(users);
        try {
            List<Future<String>> attempts = new ArrayList<>();
            for (int index = 0; index < users; index++) {
                String userId = "mysql-user-" + index;
                attempts.add(executor.submit(() ->
                        tryCreate(userId, seatId, start, ready, begin)));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            begin.countDown();
            int created = 0;
            int seatTaken = 0;
            for (Future<String> attempt : attempts) {
                String result = attempt.get(30, TimeUnit.SECONDS);
                if ("CREATED".equals(result)) {
                    created++;
                } else if ("SEAT_TAKEN".equals(result)) {
                    seatTaken++;
                }
            }
            assertEquals(1, created);
            assertEquals(users - 1, seatTaken);
            assertEquals(1, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM booking", Integer.class));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void checkInAndNoShowWorkerCommitOnlyOneLegalOutcome() throws Exception {
        BookingEngineService.BookingRecord booking = pendingBooking();
        String code = seatCodeVerifier.issue(booking.id(), booking.seatId(), clock.instant().plusSeconds(900));
        Instant deadline = booking.checkInDeadline().toInstant(ZoneOffset.UTC);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch begin = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<Boolean> checkIn = executor.submit(() -> {
                ready.countDown();
                begin.await();
                try {
                    bookingEngineService.checkIn(booking.id(), "checkin-race", code, UUID.randomUUID().toString());
                    return true;
                } catch (BookingEngineException exception) {
                    assertEquals("BOOKING_STATE_CONFLICT", exception.code());
                    return false;
                }
            });
            Future<Integer> worker = executor.submit(() -> {
                ready.countDown();
                begin.await();
                return bookingEngineService.releaseExpiredBookings(200, deadline);
            });
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            begin.countDown();
            boolean checkedIn = checkIn.get(30, TimeUnit.SECONDS);
            assertEquals(checkedIn ? 0 : 1, worker.get(30, TimeUnit.SECONDS));
            assertEquals(checkedIn ? "IN_USE" : "NO_SHOW", jdbcTemplate.queryForObject(
                    "SELECT state FROM booking WHERE id = ?", String.class, booking.id()));
            assertEquals(1, jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM booking_event WHERE event IN ('STATE_IN_USE', 'STATE_NO_SHOW')",
                    Integer.class));
            assertEquals(checkedIn ? 0 : 1, jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM credit_ledger", Integer.class));
            assertEquals(checkedIn ? 0 : -5, jdbcTemplate.queryForObject(
                    "SELECT COALESCE(SUM(delta), 0) FROM credit_ledger", Integer.class));
        }
    }

    @Test
    void workerRechecksTheLockedRowEvenWhenItsSnapshotStillContainsAPendingBooking() throws Exception {
        BookingEngineService.BookingRecord booking = pendingBooking();
        String code = seatCodeVerifier.issue(booking.id(), booking.seatId(), clock.instant().plusSeconds(900));
        CountDownLatch snapshot = new CountDownLatch(1);
        CountDownLatch checkedIn = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            TransactionTemplate transaction = new TransactionTemplate(transactionManager);
            Future<Integer> worker = executor.submit(() -> transaction.execute(status -> {
                assertEquals("PENDING_CHECKIN", jdbcTemplate.queryForObject(
                        "SELECT state FROM booking WHERE id = ?", String.class, booking.id()));
                snapshot.countDown();
                try {
                    assertTrue(checkedIn.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(exception);
                }
                return bookingEngineService.releaseExpiredBookings(
                        200, booking.checkInDeadline().toInstant(ZoneOffset.UTC));
            }));
            try {
                assertTrue(snapshot.await(10, TimeUnit.SECONDS));
                bookingEngineService.checkIn(booking.id(), "checkin-race", code, UUID.randomUUID().toString());
            } finally {
                checkedIn.countDown();
            }
            assertEquals(0, worker.get(30, TimeUnit.SECONDS));
            assertEquals("IN_USE", jdbcTemplate.queryForObject(
                    "SELECT state FROM booking WHERE id = ?", String.class, booking.id()));
            assertEquals(0, jdbcTemplate.queryForObject("SELECT COUNT(*) FROM credit_ledger", Integer.class));
        }
    }

    private BookingEngineService.BookingRecord pendingBooking() {
        long seatId = jdbcTemplate.queryForObject("SELECT id FROM seat WHERE label = 'E-01'", Long.class);
        return bookingEngineService.create("checkin-race", seatId,
                OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC), 60, UUID.randomUUID().toString());
    }

    @TestConfiguration
    static class ClockConfig {
        @Bean
        Clock clock() {
            return Clock.fixed(LocalDate.now(ZoneOffset.UTC).plusDays(1).atTime(1, 0)
                    .toInstant(ZoneOffset.UTC), ZoneOffset.UTC);
        }
    }

    private String tryCreate(
            String userId,
            long seatId,
            OffsetDateTime start,
            CountDownLatch ready,
            CountDownLatch begin) throws Exception {
        ready.countDown();
        begin.await();
        try {
            bookingEngineService.create(userId, seatId, start, 60, UUID.randomUUID().toString());
            return "CREATED";
        } catch (BookingEngineException exception) {
            if ("SEAT_TAKEN".equals(exception.code())) {
                return "SEAT_TAKEN";
            }
            throw exception;
        }
    }
}

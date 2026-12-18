package com.seatwise.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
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
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
class BookingRateLimitMysqlTest {

    @Container
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
            .withDatabaseName("seatwise")
            .withUsername("seatwise_migrator")
            .withPassword("seatwise_migrator")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("mysql-test-init.sql"),
                    "/docker-entrypoint-initdb.d/01-seatwise-test-users.sql");

    @Autowired
    private RateLimitService rateLimitService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @DynamicPropertySource
    static void mysqlProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", () -> "seatwise_app");
        registry.add("spring.datasource.password", () -> "seatwise_app");
        registry.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "20");
        registry.add("spring.sql.init.mode", () -> "never");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.url", MYSQL::getJdbcUrl);
        registry.add("spring.flyway.user", () -> "root");
        registry.add("spring.flyway.password", MYSQL::getPassword);
    }

    @BeforeEach
    void resetBuckets() {
        JdbcTemplate adminJdbc = new JdbcTemplate(new DriverManagerDataSource(
                MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()));
        adminJdbc.update("DELETE FROM booking_rate_limit_bucket");
    }

    @Test
    void concurrentUsersSharingAnIpPassExactlyTenTimes() throws Exception {
        awaitFreshWindow();

        List<Boolean> results = race(20, index ->
                rateLimitService.consume("mysql-ip-user-" + index, "10.20.0.1").allowed());

        assertEquals(10, allowed(results));
        assertEquals(10, results.size() - allowed(results));
        assertEquals(20, totalHits("ip", "10.20.0.1"));
    }

    @Test
    void concurrentIpsSharingAUserPassExactlyTenTimes() throws Exception {
        awaitFreshWindow();

        List<Boolean> results = race(20, index ->
                rateLimitService.consume("mysql-roaming-user", "10.21.0." + index).allowed());

        assertEquals(10, allowed(results));
        assertEquals(20, totalHits("user", "mysql-roaming-user"));
    }

    @Test
    void concurrentSameUserAndSameIpPassExactlyTenTimes() throws Exception {
        awaitFreshWindow();

        List<Boolean> results = race(20, index ->
                rateLimitService.consume("mysql-pinned-user", "10.23.0.1").allowed());

        assertEquals(10, allowed(results));
        assertEquals(20, totalHits("user", "mysql-pinned-user"));
        assertEquals(20, totalHits("ip", "10.23.0.1"));
        assertFalse(rateLimitService.consume("mysql-pinned-user", "10.23.0.1").allowed());
    }

    @Test
    void repeatedColdStartsAcrossInstancesCountEveryRequestExactlyOnce() throws Exception {
        Clock fixed = Clock.fixed(Instant.parse("2026-01-05T10:00:17Z"), ZoneOffset.UTC);
        RateLimitService first = new RateLimitService(jdbcTemplate, transactionManager, fixed);
        RateLimitService second = new RateLimitService(jdbcTemplate, transactionManager, fixed);
        for (int round = 0; round < 30; round++) {
            resetBuckets();
            String user = "mysql-pinned-user";
            String ip = "10.23.0.1";
            List<Boolean> results = race(20, index -> {
                RateLimitService instance = index % 2 == 0 ? first : second;
                return instance.consume(user, ip).allowed();
            });

            assertEquals(10, allowed(results), "round " + round);
            assertEquals(20, totalHits("user", user), "round " + round);
            assertEquals(20, totalHits("ip", ip), "round " + round);
        }
    }

    @Test
    void twoServiceInstancesShareOneBucketAndAdmitExactlyTen() throws Exception {
        RateLimitService secondInstance = new RateLimitService(
                jdbcTemplate, transactionManager, Clock.systemUTC());
        awaitFreshWindow();

        List<Boolean> results = race(20, index -> {
            RateLimitService instance = index % 2 == 0 ? rateLimitService : secondInstance;
            return instance.consume("mysql-shared-user", "10.22.0.1").allowed();
        });

        assertEquals(10, allowed(results));
        assertEquals(20, totalHits("user", "mysql-shared-user"));
        assertEquals(20, totalHits("ip", "10.22.0.1"));
        assertFalse(rateLimitService.consume("mysql-shared-user", "10.22.0.1").allowed());
    }

    @Test
    void concurrentSeparateUsersAndIpsDoNotConsumeEachOthersBuckets() throws Exception {
        awaitFreshWindow();

        List<Boolean> results = race(40, index -> {
            String user = index % 2 == 0 ? "mysql-isolated-a" : "mysql-isolated-b";
            String ip = index % 2 == 0 ? "10.24.0.1" : "10.24.0.2";
            return rateLimitService.consume(user, ip).allowed();
        });

        assertEquals(20, allowed(results));
        int allowedA = 0;
        int allowedB = 0;
        for (int index = 0; index < results.size(); index++) {
            if (results.get(index)) {
                if (index % 2 == 0) {
                    allowedA++;
                } else {
                    allowedB++;
                }
            }
        }
        assertEquals(10, allowedA);
        assertEquals(10, allowedB);
        assertEquals(20, totalHits("user", "mysql-isolated-a"));
        assertEquals(20, totalHits("user", "mysql-isolated-b"));
        assertEquals(20, totalHits("ip", "10.24.0.1"));
        assertEquals(20, totalHits("ip", "10.24.0.2"));
    }

    @Test
    void expiredBucketsAreCleanedUpWhileRequestsStillCountExactly() throws Exception {
        long epochSecond = Instant.now().getEpochSecond();
        long activeWindowStart = epochSecond - Math.floorMod(epochSecond, RateLimitService.WINDOW_SECONDS);
        long expiredWindowStart = activeWindowStart - RateLimitService.WINDOW_SECONDS;
        for (int index = 0; index < 100; index++) {
            jdbcTemplate.update("""
                    INSERT INTO booking_rate_limit_bucket (bucket_key, window_start, hits, expires_at)
                    VALUES (?, ?, 1, ?)
                    """, RateLimitService.bucketKey("user", "mysql-stale-" + index),
                    expiredWindowStart, activeWindowStart);
        }
        awaitFreshWindow();

        List<Boolean> results = race(20, index ->
                rateLimitService.consume("mysql-cleanup-user", "10.25.0.1").allowed());

        assertEquals(10, allowed(results));
        assertEquals(20, totalHits("user", "mysql-cleanup-user"));
        assertEquals(0, jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM booking_rate_limit_bucket WHERE expires_at <= ?
                """, Integer.class, Instant.now().getEpochSecond()));
    }

    private List<Boolean> race(int attempts, IntFunction<Boolean> action) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(attempts);
        CountDownLatch ready = new CountDownLatch(attempts);
        CountDownLatch begin = new CountDownLatch(1);
        try {
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int index = 0; index < attempts; index++) {
                int attempt = index;
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    begin.await();
                    return action.apply(attempt);
                }));
            }
            assertTrue(ready.await(30, TimeUnit.SECONDS));
            begin.countDown();
            List<Boolean> results = new ArrayList<>();
            for (Future<Boolean> future : futures) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }

    private int allowed(List<Boolean> results) {
        return (int) results.stream().filter(Boolean::booleanValue).count();
    }

    private long totalHits(String dimension, String subject) {
        Long total = jdbcTemplate.queryForObject("""
                SELECT COALESCE(SUM(hits), 0) FROM booking_rate_limit_bucket WHERE bucket_key = ?
                """, Long.class, RateLimitService.bucketKey(dimension, subject));
        return total == null ? 0 : total;
    }

    /** 避免并发窗口恰好跨过 60 秒边界时把命中拆到两个窗口。 */
    private static void awaitFreshWindow() throws InterruptedException {
        long intoWindow = Math.floorMod(
                Instant.now().getEpochSecond(), RateLimitService.WINDOW_SECONDS);
        if (intoWindow >= RateLimitService.WINDOW_SECONDS - 10) {
            Thread.sleep((RateLimitService.WINDOW_SECONDS - intoWindow) * 1000 + 100);
        }
    }
}

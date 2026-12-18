package com.seatwise.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

class RateLimitServiceTest {

    private static final Instant START = Instant.parse("2026-01-05T10:00:17Z");

    private JdbcTemplate jdbc;
    private JdbcDataSource dataSource;
    private AdjustableClock clock;
    private RateLimitService service;

    @BeforeEach
    void setUp() {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:rate-limit-" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE booking_rate_limit_bucket (
                    bucket_key CHAR(64) NOT NULL,
                    window_start BIGINT NOT NULL,
                    hits INT UNSIGNED NOT NULL,
                    expires_at BIGINT NOT NULL,
                    PRIMARY KEY (bucket_key, window_start)
                )
                """);
        clock = new AdjustableClock(START);
        service = new RateLimitService(
                jdbc, new DataSourceTransactionManager(dataSource), clock);
    }

    @Test
    void tenthRequestAllowedAndEleventhRejectedWithRetryAfter() {
        for (int attempt = 1; attempt <= 10; attempt++) {
            assertTrue(service.consume("user-1", "10.0.0.1").allowed(), "attempt " + attempt);
        }

        RateLimitService.Decision rejected = service.consume("user-1", "10.0.0.1");

        assertFalse(rejected.allowed());
        assertEquals(43, rejected.retryAfterSeconds());
        assertEquals(11, hits("user", "user-1"));
        assertEquals(11, hits("ip", "10.0.0.1"));
    }

    @Test
    void nextEpochAlignedWindowStartsFromZero() {
        for (int attempt = 1; attempt <= 10; attempt++) {
            assertTrue(service.consume("user-1", "10.0.0.1").allowed());
        }
        assertFalse(service.consume("user-1", "10.0.0.1").allowed());

        clock.advance(Duration.ofSeconds(43));

        RateLimitService.Decision nextWindow = service.consume("user-1", "10.0.0.1");
        assertTrue(nextWindow.allowed());
        assertEquals(60, nextWindow.retryAfterSeconds());
        assertEquals(1, hits("user", "user-1"));
    }

    @Test
    void differentUsersOnTheSameIpShareTheIpLimit() {
        for (int user = 0; user < 10; user++) {
            assertTrue(service.consume("user-" + user, "10.0.0.1").allowed());
        }

        assertFalse(service.consume("user-10", "10.0.0.1").allowed());
    }

    @Test
    void sameUserFromDifferentIpsSharesTheUserLimit() {
        for (int ip = 0; ip < 10; ip++) {
            assertTrue(service.consume("user-1", "10.0.0." + ip).allowed());
        }

        assertFalse(service.consume("user-1", "10.0.0.10").allowed());
    }

    @Test
    void bucketKeyIsAStableBoundedDigestThatSeparatesDimensions() {
        String shortKey = RateLimitService.bucketKey("user", "user-1");
        String longKey = RateLimitService.bucketKey("user", "x".repeat(10_000));

        assertEquals(64, shortKey.length());
        assertEquals(64, longKey.length());
        assertEquals(shortKey, RateLimitService.bucketKey("user", "user-1"));
        assertNotEquals(shortKey, RateLimitService.bucketKey("ip", "user-1"));
    }

    @Test
    void everyRequestCleansExpiredBucketsWithoutTouchingTheActiveWindow() {
        long activeWindowStart = windowStart();
        long expiredWindowStart = activeWindowStart - RateLimitService.WINDOW_SECONDS;
        jdbc.update("""
                INSERT INTO booking_rate_limit_bucket (bucket_key, window_start, hits, expires_at)
                VALUES (?, ?, 1, ?)
                """, RateLimitService.bucketKey("user", "stale"), expiredWindowStart, activeWindowStart);

        assertTrue(service.consume("cleanup-user", "10.0.0.9").allowed());

        assertEquals(0, jdbc.queryForObject("""
                SELECT COUNT(*) FROM booking_rate_limit_bucket WHERE bucket_key = ?
                """, Integer.class, RateLimitService.bucketKey("user", "stale")));
        assertEquals(1, hits("user", "cleanup-user"));
    }

    @Test
    void anonymousRequestsOnlyCountTheIpBucket() {
        for (int attempt = 1; attempt <= 10; attempt++) {
            assertTrue(service.consume(null, "10.0.0.7").allowed(), "attempt " + attempt);
        }

        RateLimitService.Decision rejected = service.consume(null, "10.0.0.7");

        assertFalse(rejected.allowed());
        assertEquals(43, rejected.retryAfterSeconds());
        assertEquals(11, hits("ip", "10.0.0.7"));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM booking_rate_limit_bucket
                """, Integer.class));
    }

    @Test
    void anonymousAndAuthenticatedRequestsShareTheIpBucket() {
        for (int attempt = 0; attempt < 10; attempt++) {
            assertTrue(service.consume(null, "10.0.0.8").allowed());
        }

        assertFalse(service.consume("user-1", "10.0.0.8").allowed());
    }

    @Test
    void retriesTransientDeadlockWithoutDoubleCounting() {
        AtomicInteger ipUpdates = new AtomicInteger();
        JdbcTemplate flaky = new JdbcTemplate(dataSource) {
            @Override
            public int update(String sql, Object... args) {
                if (args[0].equals(RateLimitService.bucketKey("ip", "10.0.0.10"))
                        && ipUpdates.getAndIncrement() == 0) {
                    throw new CannotAcquireLockException("injected deadlock after user increment");
                }
                return super.update(sql, args);
            }
        };
        RateLimitService retrying = new RateLimitService(
                flaky, new DataSourceTransactionManager(dataSource), clock);

        assertTrue(retrying.consume("retry-user", "10.0.0.10").allowed());
        assertEquals(1, hits("user", "retry-user"));
        assertEquals(1, hits("ip", "10.0.0.10"));
    }

    @Test
    void concurrentFirstInsertRetriesBothBucketsWithoutDoubleCounting() {
        service.consume(null, "10.0.0.11");
        AtomicInteger ipUpdates = new AtomicInteger();
        JdbcTemplate racing = new JdbcTemplate(dataSource) {
            @Override
            public int update(String sql, Object... args) {
                if (sql.stripLeading().startsWith("UPDATE booking_rate_limit_bucket")
                        && args[0].equals(RateLimitService.bucketKey("ip", "10.0.0.11"))
                        && ipUpdates.getAndIncrement() == 0) {
                    // 模拟 UPDATE 未命中后，另一个实例已提交首插；随后的 INSERT 真实撞键。
                    return 0;
                }
                return super.update(sql, args);
            }
        };
        RateLimitService retrying = new RateLimitService(
                racing, new DataSourceTransactionManager(dataSource), clock);

        assertTrue(retrying.consume("insert-race-user", "10.0.0.11").allowed());
        assertEquals(2, ipUpdates.get());
        assertEquals(1, hits("user", "insert-race-user"));
        assertEquals(2, hits("ip", "10.0.0.11"));
    }

    @Test
    void persistentContentionStopsAfterThreeAttemptsAndRollsBackBothBuckets() {
        AtomicInteger attempts = new AtomicInteger();
        JdbcTemplate failing = new JdbcTemplate(dataSource) {
            @Override
            public int update(String sql, Object... args) {
                if (args[0].equals(RateLimitService.bucketKey("ip", "10.0.0.12"))) {
                    attempts.incrementAndGet();
                    throw new CannotAcquireLockException("persistent injected deadlock");
                }
                return super.update(sql, args);
            }
        };
        RateLimitService retrying = new RateLimitService(
                failing, new DataSourceTransactionManager(dataSource), clock);

        assertThrows(CannotAcquireLockException.class,
                () -> retrying.consume("persistent-race-user", "10.0.0.12"));
        assertEquals(3, attempts.get());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM booking_rate_limit_bucket", Integer.class));
    }

    @Test
    void nonContentionErrorsAreNotRetriedOrAllowed() {
        AtomicInteger attempts = new AtomicInteger();
        JdbcTemplate failing = new JdbcTemplate(dataSource) {
            @Override
            public int update(String sql, Object... args) {
                if (args[0].equals(RateLimitService.bucketKey("ip", "10.0.0.13"))) {
                    attempts.incrementAndGet();
                    throw new DataIntegrityViolationException("injected invalid bucket data");
                }
                return super.update(sql, args);
            }
        };
        RateLimitService retrying = new RateLimitService(
                failing, new DataSourceTransactionManager(dataSource), clock);

        assertThrows(DataIntegrityViolationException.class,
                () -> retrying.consume("invalid-bucket-user", "10.0.0.13"));
        assertEquals(1, attempts.get());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM booking_rate_limit_bucket", Integer.class));
    }

    private long windowStart() {
        long epochSecond = clock.instant().getEpochSecond();
        return epochSecond - Math.floorMod(epochSecond, RateLimitService.WINDOW_SECONDS);
    }

    private int hits(String dimension, String subject) {
        return jdbc.queryForObject("""
                SELECT hits FROM booking_rate_limit_bucket
                WHERE bucket_key = ? AND window_start = ?
                """, Integer.class, RateLimitService.bucketKey(dimension, subject), windowStart());
    }

    private static final class AdjustableClock extends Clock {

        private Instant instant;

        private AdjustableClock(Instant instant) {
            this.instant = instant;
        }

        void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(instant, zone);
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}

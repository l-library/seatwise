package com.seatwise.common;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * SRS 7.2.2：预约与签到共用“用户 + IP”两个独立固定窗口计数桶。
 *
 * <p>窗口按 Unix epoch 对齐 60 秒。每个请求的两个桶 upsert、命中读取与判定在同一个
 * {@code REQUIRES_NEW} 事务内按 user→ip 固定顺序完成，MySQL 行锁保证跨进程原子。
 * 未认证请求没有可信 userId，只计 IP 桶。计数事务独立提交，所以业务失败、重试与 429 本身都计数；
 * 并发首插偶发的 InnoDB 死锁最多重试 3 次；过期桶在计数事务提交后每次请求都 best-effort
 * 清理一批，清理使用 {@code READ_COMMITTED} 只锁实际过期记录，避免范围扫描锁住活跃桶与计数互锁。
 */
@Service
public class RateLimitService {

    public static final int LIMIT_PER_WINDOW = 10;
    public static final long WINDOW_SECONDS = 60;
    private static final int CLEANUP_BATCH = 2000;
    private static final int MAX_DEADLOCK_ATTEMPTS = 3;
    private static final Logger log = LoggerFactory.getLogger(RateLimitService.class);

    public record Decision(boolean allowed, long retryAfterSeconds) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final TransactionTemplate cleanupTransaction;
    private final Clock clock;

    @Autowired
    public RateLimitService(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            ObjectProvider<Clock> clockProvider) {
        this(jdbc, transactionManager, clockProvider.getIfAvailable(Clock::systemUTC));
    }

    RateLimitService(JdbcTemplate jdbc, PlatformTransactionManager transactionManager, Clock clock) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.cleanupTransaction = new TransactionTemplate(transactionManager);
        this.cleanupTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.cleanupTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.clock = clock;
    }

    /** 记录一次请求并给出是否放行；{@code userId} 为 null 表示未认证，只按 IP 限流。 */
    public Decision consume(String userId, String remoteAddress) {
        return consume("ip", userId, remoteAddress, LIMIT_PER_WINDOW);
    }

    /** 独立 IP 维度的固定窗口限流，例如登录 5 次/分钟。 */
    public Decision consumeIp(String dimension, String remoteAddress, int limit) {
        return consume(dimension, null, remoteAddress, limit);
    }

    /** 通用 subject 维度的固定窗口限流，例如设备每 30 次/分钟签发二维码。 */
    public Decision consumeSubject(String dimension, String subject, int limit) {
        return consume(dimension, null, subject, limit);
    }

    private Decision consume(String ipDimension, String userId, String remoteAddress, int limit) {
        Instant now = clock.instant();
        long epochSecond = now.getEpochSecond();
        long windowStart = epochSecond - Math.floorMod(epochSecond, WINDOW_SECONDS);
        long expiresAt = windowStart + WINDOW_SECONDS;
        long retryAfterSeconds = expiresAt - epochSecond;

        Decision decision;
        for (int attempt = 1; ; attempt++) {
            try {
                decision = transaction.execute(status -> {
                    int userHits = 0;
                    if (userId != null) {
                        userHits = recordHit(bucketKey("user", userId), windowStart, expiresAt);
                    }
                    int ipHits = recordHit(
                            bucketKey(ipDimension, remoteAddress), windowStart, expiresAt);
                    boolean allowed = (userId == null || userHits <= limit) && ipHits <= limit;
                    return new Decision(allowed, retryAfterSeconds);
                });
                break;
            } catch (ConcurrencyFailureException exception) {
                if (attempt >= MAX_DEADLOCK_ATTEMPTS) {
                    throw exception;
                }
                log.warn("rate limit deadlock, retrying attempt {}/{}",
                        attempt, MAX_DEADLOCK_ATTEMPTS);
            }
        }
        if (decision == null) {
            throw new IllegalStateException("rate limit decision missing");
        }
        cleanupExpired(epochSecond);
        return decision;
    }

    private int recordHit(String key, long windowStart, long expiresAt) {
        jdbc.update("""
                INSERT INTO booking_rate_limit_bucket (bucket_key, window_start, hits, expires_at)
                VALUES (?, ?, 1, ?)
                ON DUPLICATE KEY UPDATE hits = hits + 1
                """, key, windowStart, expiresAt);
        Integer hits = jdbc.queryForObject("""
                SELECT hits FROM booking_rate_limit_bucket
                WHERE bucket_key = ? AND window_start = ?
                """, Integer.class, key, windowStart);
        if (hits == null) {
            throw new IllegalStateException("rate limit bucket row missing after upsert");
        }
        return hits;
    }

    /**
     * 过期桶清理是 best-effort：每次请求在计数事务提交后独立事务删除一批（索引
     * {@code idx_booking_rate_limit_expires}），失败只 warn，不影响已提交的计数与业务请求。
     * 清理事务使用 READ COMMITTED，范围扫描只锁实际匹配的过期行，不阻塞活跃桶计数。
     * 不依赖进程内计数，所以进程重启或低频实例也不会停止清理。
     */
    private void cleanupExpired(long epochSecond) {
        try {
            cleanupTransaction.executeWithoutResult(status -> jdbc.update("""
                    DELETE FROM booking_rate_limit_bucket
                    WHERE expires_at <= ?
                    LIMIT ?
                    """, epochSecond, CLEANUP_BATCH));
        } catch (DataAccessException ex) {
            log.warn("rate limit bucket cleanup failed", ex);
        }
    }

    static String bucketKey(String dimension, String subject) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((dimension + ':' + subject).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}

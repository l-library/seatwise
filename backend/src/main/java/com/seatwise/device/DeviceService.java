package com.seatwise.device;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.seatwise.audit.AuditWriter;
import com.seatwise.auth.PasswordHasher;
import com.seatwise.common.ProblemException;
import com.seatwise.common.RateLimitService;
import com.seatwise.common.Times;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 签到设备登录、会话与区域二维码令牌签发（与用户会话完全独立）。 */
@Service
public class DeviceService {

    static final int LOGIN_LIMIT_PER_MINUTE = 5;
    static final int QR_ISSUE_LIMIT_PER_MINUTE = 30;
    static final int MAX_FAILED_ATTEMPTS = 5;
    static final Duration LOCK_DURATION = Duration.ofMinutes(15);
    static final Duration SESSION_DURATION = Duration.ofHours(12);
    private static final String DUMMY_HASH =
            "pbkdf2$210000$PqXI2iFk8N9Pbif7bEx29Q==$506UIdn5OP6wWRYJBdmEkGedG8GlbV3EobltckKaCgM=";
    private static final SecureRandom RANDOM = new SecureRandom();

    public record ZoneView(String id, String name) {
    }

    public record DeviceView(
            String id,
            @JsonProperty("device_code") String deviceCode,
            ZoneView zone) {
    }

    public record SessionView(
            @JsonProperty("device_token") String deviceToken,
            @JsonProperty("expires_at") String expiresAt,
            DeviceView device) {
    }

    public record QrTokenView(
            @JsonProperty("qr_token") String qrToken,
            @JsonProperty("issued_at") String issuedAt,
            @JsonProperty("expires_at") String expiresAt,
            @JsonProperty("ttl_seconds") long ttlSeconds,
            ZoneView zone) {
    }

    private record DeviceRow(
            String id,
            String zoneId,
            String zoneName,
            String secretHash,
            boolean enabled,
            int failedAttempts,
            LocalDateTime lockedUntil) {
    }

    private record LoginOutcome(SessionView session, String failureCode, LocalDateTime lockedUntil) {
        static LoginOutcome success(SessionView session) {
            return new LoginOutcome(session, null, null);
        }

        static LoginOutcome failure(String code, LocalDateTime lockedUntil) {
            return new LoginOutcome(null, code, lockedUntil);
        }
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final RateLimitService rateLimitService;
    private final AuditWriter auditWriter;
    private final DeviceQrTokenService qrTokenService;
    private final Clock clock;

    @Autowired
    public DeviceService(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            RateLimitService rateLimitService,
            AuditWriter auditWriter,
            DeviceQrTokenService qrTokenService,
            ObjectProvider<Clock> clockProvider) {
        this(jdbc, transactionManager, rateLimitService, auditWriter, qrTokenService,
                clockProvider.getIfAvailable(Clock::systemUTC));
    }

    DeviceService(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            RateLimitService rateLimitService,
            AuditWriter auditWriter,
            DeviceQrTokenService qrTokenService,
            Clock clock) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        this.rateLimitService = rateLimitService;
        this.auditWriter = auditWriter;
        this.qrTokenService = qrTokenService;
        this.clock = clock;
    }

    public SessionView login(String deviceCode, String secret, String remoteAddress) {
        if (deviceCode == null || deviceCode.isBlank() || deviceCode.length() > 64
                || secret == null || secret.isEmpty() || secret.length() > 200) {
            throw validation("设备代码和密钥不能为空，且长度不能超限");
        }
        RateLimitService.Decision decision = rateLimitService.consumeIp(
                "device-login-ip", remoteAddress, LOGIN_LIMIT_PER_MINUTE);
        if (!decision.allowed()) {
            throw new ProblemException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
                    "请求过于频繁，请稍后再试",
                    Map.of("retry_after_seconds", decision.retryAfterSeconds()));
        }
        String normalized = deviceCode.trim();
        LoginOutcome outcome = transaction.execute(status -> attemptLogin(normalized, secret));
        if (outcome == null) {
            throw new IllegalStateException("device login outcome missing");
        }
        if (outcome.failureCode() != null) {
            throw failure(outcome);
        }
        return outcome.session();
    }

    private LoginOutcome attemptLogin(String deviceCode, String secret) {
        LocalDateTime now = utcNow();
        List<DeviceRow> devices = jdbc.query("""
                SELECT d.id, d.zone_id, z.name AS zone_name, d.secret_hash,
                       d.enabled, d.failed_attempts, d.locked_until
                FROM device d JOIN zone z ON z.id = d.zone_id
                WHERE d.device_code = ? FOR UPDATE
                """, (rs, row) -> new DeviceRow(
                        rs.getString("id"),
                        rs.getString("zone_id"),
                        rs.getString("zone_name"),
                        rs.getString("secret_hash"),
                        rs.getBoolean("enabled"),
                        rs.getInt("failed_attempts"),
                        rs.getObject("locked_until", LocalDateTime.class)), deviceCode);
        if (devices.isEmpty()) {
            PasswordHasher.verify(secret, DUMMY_HASH);
            auditWriter.record(deviceCode, "DEVICE_LOGIN_FAILED", "DEVICE", deviceCode, null,
                    Map.of("reason", "INVALID_CREDENTIALS"));
            return LoginOutcome.failure("UNAUTHENTICATED", null);
        }
        DeviceRow device = devices.get(0);
        if (device.lockedUntil() != null && device.lockedUntil().isAfter(now)) {
            auditWriter.record(device.id(), "DEVICE_LOGIN_FAILED", "DEVICE", device.id(), null,
                    Map.of("reason", "ACCOUNT_LOCKED"));
            return LoginOutcome.failure("ACCOUNT_LOCKED", device.lockedUntil());
        }
        int failedAttempts = device.failedAttempts();
        if (device.lockedUntil() != null) {
            failedAttempts = 0;
            jdbc.update("UPDATE device SET failed_attempts = 0, locked_until = NULL WHERE id = ?",
                    device.id());
        }
        boolean secretValid = PasswordHasher.verify(secret, device.secretHash());
        if (!device.enabled()) {
            auditWriter.record(device.id(), "DEVICE_LOGIN_FAILED", "DEVICE", device.id(), null,
                    Map.of("reason", "DEVICE_DISABLED"));
            return LoginOutcome.failure("UNAUTHENTICATED", null);
        }
        if (!secretValid) {
            int nextAttempts = failedAttempts + 1;
            LocalDateTime lockedUntil = nextAttempts >= MAX_FAILED_ATTEMPTS
                    ? now.plus(LOCK_DURATION) : null;
            jdbc.update("""
                    UPDATE device SET failed_attempts = ?, locked_until = ? WHERE id = ?
                    """, nextAttempts, lockedUntil, device.id());
            auditWriter.record(device.id(), "DEVICE_LOGIN_FAILED", "DEVICE", device.id(), null,
                    Map.of("reason", lockedUntil == null ? "INVALID_CREDENTIALS" : "ACCOUNT_LOCKED",
                            "failed_attempts", nextAttempts));
            return LoginOutcome.failure(lockedUntil == null ? "UNAUTHENTICATED" : "ACCOUNT_LOCKED",
                    lockedUntil);
        }
        jdbc.update("""
                UPDATE device SET failed_attempts = 0, locked_until = NULL WHERE id = ?
                """, device.id());
        String token = newToken();
        LocalDateTime expiresAt = now.plus(SESSION_DURATION);
        jdbc.update("""
                INSERT INTO device_session (token_hash, device_id, expires_at) VALUES (?, ?, ?)
                """, tokenHash(token), device.id(), expiresAt);
        auditWriter.record(device.id(), "DEVICE_LOGIN_SUCCESS", "DEVICE", device.id(), null,
                Map.of("zone_id", device.zoneId()));
        return LoginOutcome.success(new SessionView(
                token,
                Times.utc(expiresAt),
                new DeviceView(device.id(), deviceCode, new ZoneView(device.zoneId(), device.zoneName()))));
    }

    public Optional<DeviceAuth.CurrentDevice> findSession(String token) {
        if (token == null || token.isBlank() || token.length() > 512) {
            return Optional.empty();
        }
        List<DeviceAuth.CurrentDevice> devices = jdbc.query("""
                SELECT d.id, d.device_code, d.zone_id, z.name AS zone_name
                FROM device_session s
                JOIN device d ON d.id = s.device_id
                JOIN zone z ON z.id = d.zone_id
                WHERE s.token_hash = ? AND s.expires_at > ? AND d.enabled = 1
                """, (rs, row) -> new DeviceAuth.CurrentDevice(
                        rs.getString("id"),
                        rs.getString("device_code"),
                        rs.getString("zone_id"),
                        rs.getString("zone_name")),
                tokenHash(token), utcNow());
        return devices.stream().findFirst();
    }

    public void logout(String token, DeviceAuth.CurrentDevice device) {
        if (token == null || token.isBlank() || token.length() > 512) {
            return;
        }
        int deleted = jdbc.update("DELETE FROM device_session WHERE token_hash = ?",
                tokenHash(token.trim()));
        if (deleted > 0) {
            auditWriter.record(device.id(), "DEVICE_LOGOUT", "DEVICE", device.id(), null, null);
        }
    }

    public QrTokenView issueQrToken(DeviceAuth.CurrentDevice device) {
        RateLimitService.Decision decision = rateLimitService.consumeSubject(
                "device-qr", device.id(), QR_ISSUE_LIMIT_PER_MINUTE);
        if (!decision.allowed()) {
            throw new ProblemException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
                    "请求过于频繁，请稍后再试",
                    Map.of("retry_after_seconds", decision.retryAfterSeconds()));
        }
        DeviceQrTokenService.IssuedToken issued = qrTokenService.issue(device.zoneId());
        auditWriter.record(device.id(), "DEVICE_QR_ISSUED", "DEVICE", device.id(), null,
                Map.of("zone_id", device.zoneId(), "expires_at", issued.expiresAt().toString()));
        return new QrTokenView(
                issued.token(),
                Times.utc(LocalDateTime.ofInstant(issued.issuedAt(), ZoneOffset.UTC)),
                Times.utc(LocalDateTime.ofInstant(issued.expiresAt(), ZoneOffset.UTC)),
                issued.ttlSeconds(),
                new ZoneView(device.zoneId(), device.zoneName()));
    }

    private ProblemException failure(LoginOutcome outcome) {
        if ("ACCOUNT_LOCKED".equals(outcome.failureCode())) {
            long retryAfterSeconds = Math.max(1,
                    Duration.between(clock.instant(), instantOf(outcome.lockedUntil())).toSeconds());
            return new ProblemException(HttpStatus.LOCKED, "ACCOUNT_LOCKED",
                    "设备登录失败次数过多，已临时锁定",
                    Map.of("retry_after_seconds", retryAfterSeconds));
        }
        return new ProblemException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED",
                "设备代码或密钥错误");
    }

    private static Instant instantOf(LocalDateTime value) {
        return value == null ? Instant.EPOCH : value.toInstant(ZoneOffset.UTC);
    }

    private LocalDateTime utcNow() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String tokenHash(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static ProblemException validation(String detail) {
        return new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", detail);
    }
}

package com.seatwise.auth;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.seatwise.audit.AuditWriter;
import com.seatwise.common.Auth;
import com.seatwise.common.ProblemException;
import com.seatwise.common.RateLimitService;
import com.seatwise.common.Times;
import com.seatwise.credit.CreditService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** UC-16 本地登录、锁号、服务端会话与身份查询（SRS 7.2.1）。 */
@Service
public class AuthService {

    static final int LOGIN_LIMIT_PER_MINUTE = 5;
    static final int MAX_FAILED_ATTEMPTS = 5;
    static final Duration LOCK_DURATION = Duration.ofMinutes(15);
    static final Duration SESSION_DURATION = Duration.ofHours(8);
    private static final String DUMMY_HASH =
            "pbkdf2$210000$PqXI2iFk8N9Pbif7bEx29Q==$506UIdn5OP6wWRYJBdmEkGedG8GlbV3EobltckKaCgM=";
    private static final SecureRandom RANDOM = new SecureRandom();

    public record UserView(
            String id,
            @JsonProperty("display_name") String displayName,
            @JsonProperty("credit_score") int creditScore) {
    }

    public record SessionView(
            @JsonProperty("access_token") String accessToken,
            @JsonProperty("expires_at") String expiresAt,
            Auth.Role role,
            UserView user) {
    }

    public record MeView(UserView user, Auth.Role role) {
    }

    private record UserRow(String id, String displayName, Auth.Role role, String passwordHash,
            int failedAttempts, LocalDateTime lockedUntil, boolean enabled) {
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
    private final CreditService creditService;
    private final AuditWriter auditWriter;
    private final Clock clock;

    @Autowired
    public AuthService(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            RateLimitService rateLimitService,
            CreditService creditService,
            AuditWriter auditWriter,
            ObjectProvider<Clock> clockProvider) {
        this(jdbc, transactionManager, rateLimitService, creditService, auditWriter,
                clockProvider.getIfAvailable(Clock::systemUTC));
    }

    AuthService(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            RateLimitService rateLimitService,
            CreditService creditService,
            AuditWriter auditWriter,
            Clock clock) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        this.rateLimitService = rateLimitService;
        this.creditService = creditService;
        this.auditWriter = auditWriter;
        this.clock = clock;
    }

    public SessionView login(String username, String password, String remoteAddress) {
        if (username == null || username.isBlank() || username.length() > 64
                || password == null || password.isEmpty() || password.length() > 200) {
            throw validation("用户名和密码不能为空，且长度不能超限");
        }
        RateLimitService.Decision decision =
                rateLimitService.consumeIp("login-ip", remoteAddress, LOGIN_LIMIT_PER_MINUTE);
        if (!decision.allowed()) {
            throw new ProblemException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
                    "登录请求过于频繁，请稍后再试",
                    Map.of("retry_after_seconds", decision.retryAfterSeconds()));
        }
        String normalized = username.trim().toLowerCase(Locale.ROOT);
        LoginOutcome outcome = transaction.execute(status -> attemptLogin(normalized, password));
        if (outcome == null) {
            throw new IllegalStateException("login outcome missing");
        }
        if (outcome.failureCode() != null) {
            throw failure(outcome);
        }
        return outcome.session();
    }

    private LoginOutcome attemptLogin(String username, String password) {
        LocalDateTime now = utcNow();
        List<UserRow> users = jdbc.query("""
                SELECT id, display_name, role, password_hash, failed_attempts, locked_until, enabled
                FROM auth_user WHERE username = ? FOR UPDATE
                """, (rs, row) -> new UserRow(
                        rs.getString("id"),
                        rs.getString("display_name"),
                        Auth.Role.valueOf(rs.getString("role")),
                        rs.getString("password_hash"),
                        rs.getInt("failed_attempts"),
                        rs.getObject("locked_until", LocalDateTime.class), rs.getBoolean("enabled")), username);
        if (users.isEmpty()) {
            PasswordHasher.verify(password, DUMMY_HASH);
            auditWriter.record(username, "LOGIN_FAILED", "USER", username, null,
                    Map.of("reason", "INVALID_CREDENTIALS"));
            return LoginOutcome.failure("UNAUTHENTICATED", null);
        }
        UserRow user = users.get(0);
        if (!user.enabled()) {
            PasswordHasher.verify(password, DUMMY_HASH);
            auditWriter.record(username, "LOGIN_FAILED", "USER", user.id(), null,
                    Map.of("reason", "ACCOUNT_DISABLED"));
            return LoginOutcome.failure("UNAUTHENTICATED", null);
        }
        if (user.lockedUntil() != null && user.lockedUntil().isAfter(now)) {
            auditWriter.record(username, "LOGIN_FAILED", "USER", user.id(), null,
                    Map.of("reason", "ACCOUNT_LOCKED"));
            return LoginOutcome.failure("ACCOUNT_LOCKED", user.lockedUntil());
        }
        int failedAttempts = user.failedAttempts();
        if (user.lockedUntil() != null) {
            // 锁定期已过，重新开始计数。
            failedAttempts = 0;
            jdbc.update("UPDATE auth_user SET failed_attempts = 0, locked_until = NULL WHERE id = ?",
                    user.id());
        }
        if (!PasswordHasher.verify(password, user.passwordHash())) {
            int nextAttempts = failedAttempts + 1;
            LocalDateTime lockedUntil = nextAttempts >= MAX_FAILED_ATTEMPTS
                    ? now.plus(LOCK_DURATION) : null;
            jdbc.update("""
                    UPDATE auth_user SET failed_attempts = ?, locked_until = ? WHERE id = ?
                    """, nextAttempts, lockedUntil, user.id());
            auditWriter.record(username, "LOGIN_FAILED", "USER", user.id(), null,
                    Map.of("reason", lockedUntil == null ? "INVALID_CREDENTIALS" : "ACCOUNT_LOCKED",
                            "failed_attempts", nextAttempts));
            return LoginOutcome.failure(lockedUntil == null ? "UNAUTHENTICATED" : "ACCOUNT_LOCKED",
                    lockedUntil);
        }
        jdbc.update("""
                UPDATE auth_user SET failed_attempts = 0, locked_until = NULL WHERE id = ?
                """, user.id());
        String token = newToken();
        LocalDateTime expiresAt = now.plus(SESSION_DURATION);
        jdbc.update("""
                INSERT INTO auth_session (token_hash, user_id, expires_at) VALUES (?, ?, ?)
                """, tokenHash(token), user.id(), expiresAt);
        auditWriter.record(user.id(), "LOGIN_SUCCESS", "USER", user.id(), null,
                Map.of("role", user.role().name()));
        SessionView session = new SessionView(
                token,
                Times.utc(expiresAt),
                user.role(),
                new UserView(user.id(), user.displayName(), creditService.account(user.id()).score()));
        return LoginOutcome.success(session);
    }

    public Optional<Auth.CurrentUser> findSession(String token) {
        if (token == null || token.isBlank() || token.length() > 512) {
            return Optional.empty();
        }
        LocalDateTime now = utcNow();
        List<Auth.CurrentUser> users = jdbc.query("""
                SELECT u.id, u.role
                FROM auth_session s JOIN auth_user u ON u.id = s.user_id
                WHERE s.token_hash = ? AND s.expires_at > ? AND u.enabled = 1
                """, (rs, row) -> new Auth.CurrentUser(
                        rs.getString("id"), Auth.Role.valueOf(rs.getString("role"))),
                tokenHash(token), now);
        return users.stream().findFirst();
    }

    public void logout(String token, Auth.CurrentUser currentUser) {
        int deleted = jdbc.update("DELETE FROM auth_session WHERE token_hash = ?",
                tokenHash(token));
        if (deleted > 0) {
            auditWriter.record(currentUser.id(), "LOGOUT", "USER", currentUser.id(), null, null);
        }
    }

    public MeView me(Auth.CurrentUser currentUser) {
        List<String> names = jdbc.query(
                "SELECT display_name FROM auth_user WHERE id = ?",
                (rs, row) -> rs.getString(1), currentUser.id());
        String displayName = names.isEmpty() ? currentUser.id() : names.get(0);
        return new MeView(
                new UserView(currentUser.id(), displayName,
                        creditService.account(currentUser.id()).score()),
                currentUser.role());
    }

    private ProblemException failure(LoginOutcome outcome) {
        if ("ACCOUNT_LOCKED".equals(outcome.failureCode())) {
            long retryAfter = Math.max(1,
                    Duration.between(utcNow(), outcome.lockedUntil()).getSeconds());
            return new ProblemException(HttpStatus.LOCKED, "ACCOUNT_LOCKED",
                    "连续登录失败次数过多，账号已锁定",
                    Map.of("retry_after_seconds", retryAfter));
        }
        return new ProblemException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "用户名或密码错误");
    }

    private static ProblemException validation(String message) {
        return new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", message);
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
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}

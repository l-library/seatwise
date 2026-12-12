package com.seatwise.common;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Serializes retries and stores the first result for each client key and business key.
 *
 * <p>The lock row is both the mutex and the replay mapping. A waiting request takes a locking read
 * of that row after the first request commits, so it sees the committed result without a second
 * transaction or a repeatable-read snapshot taken before the lock was acquired. All methods must
 * run inside the caller's business transaction; the lock and the result therefore commit or roll
 * back together.
 */
@Service
public class IdempotencyService {

    /**
     * The first committed result of an operation. {@code responseStatus}/{@code responseBody} are
     * filled by the HTTP layer in the same transaction as the business side effects; rows written
     * before V11 may have a null snapshot.
     */
    public record Replay(
            String operation,
            String businessKey,
            String version,
            String resultRef,
            Integer responseStatus,
            String responseBody,
            boolean legacyResponse) {
    }

    private static final String CLIENT_PREFIX = "client:";
    private static final String BUSINESS_PREFIX = "business:";

    private final JdbcTemplate jdbc;

    public IdempotencyService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Serializes requests that carry the same client key, then returns the first committed replay.
     * The actor/operation/resource/semantic fields form this alias's first-request fingerprint;
     * a later retry must match it before any response is replayed.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Replay> claimClientKey(
            String clientKey,
            String actor,
            String operation,
            String resource,
            String... semanticFields) {
        String fingerprint = requestFingerprint(actor, operation, resource, semanticFields);
        String lockKey = CLIENT_PREFIX + clientKey;
        LockRow lock = claimLock(lockKey);
        if (lock.operation() != null) {
            return Optional.of(validateAlias(lock, actor, fingerprint));
        }
        Optional<Replay> existing = clientReplay(clientKey);
        if (existing.isPresent()) {
            Replay replay = existing.get();
            if (!replay.legacyResponse()) {
                recordAliasIdentity(lockKey, actor, fingerprint);
            }
            bindClaim(lockKey, replay);
            return existing;
        }
        recordAliasIdentity(lockKey, actor, fingerprint);
        return Optional.empty();
    }

    /**
     * Temporary compile bridge for callers that have not yet supplied request identity. It performs
     * no alias fingerprint check; every production caller must migrate to the overload above.
     */
    @Deprecated(forRemoval = true)
    public Optional<Replay> claimClientKey(String clientKey) {
        String lockKey = CLIENT_PREFIX + clientKey;
        LockRow lock = claimLock(lockKey);
        if (lock.operation() != null) {
            return Optional.of(lock.toReplay());
        }
        return legacyClientReplay(clientKey, lockKey);
    }

    /**
     * Serializes requests with the same business key before they perform side effects, then returns
     * the first committed result. Different client keys for the same operation therefore replay.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Replay> claimBusinessResult(String businessKey, String operation, String version) {
        String lockKey = businessLockKey(businessKey, operation, version);
        LockRow lock = claimLock(lockKey);
        if (lock.operation() != null) {
            return Optional.of(lock.toReplay());
        }
        return legacyBusinessReplay(businessKey, operation, version, lockKey);
    }

    /**
     * Records the canonical row for a client-key request and maps both the client and business lock
     * rows to it. The business row is also the target of different-client-key replays.
     */
    public void recordClientKey(
            String clientKey, String businessKey, String operation, String version, String resultRef) {
        Replay replay = new Replay(operation, businessKey, version, resultRef, null, null, false);
        try {
            jdbc.update("""
                    INSERT INTO idempotency (client_key, business_key, op, version, result_ref)
                    VALUES (?, ?, ?, ?, ?)
                    """, clientKey, businessKey, operation, version, resultRef);
        } catch (DuplicateKeyException exception) {
            replay = adoptLegacyRow(clientKey, operation, businessKey, version).orElseThrow(() -> exception);
        }
        bindClaim(CLIENT_PREFIX + clientKey, replay);
        bindClaim(businessLockKey(businessKey, operation, version), replay);
    }

    /** Records a result that has no client-key alias, such as a waitlist offer. */
    public void recordBusinessResult(String businessKey, String operation, String version, String resultRef) {
        jdbc.update("""
                INSERT INTO idempotency (business_key, op, version, result_ref)
                VALUES (?, ?, ?, ?)
                """, businessKey, operation, version, resultRef);
        bindClaim(
                businessLockKey(businessKey, operation, version),
                new Replay(operation, businessKey, version, resultRef, null, null, false));
    }

    /**
     * Binds an additional client key to a result that was first produced under another client key.
     * Reusing that key later is checked against the recorded operation/business key by the caller.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void bindClientKey(String clientKey, Replay replay) {
        String lockKey = CLIENT_PREFIX + clientKey;
        LockRow lock = claimLock(lockKey);
        if (lock.operation() == null) {
            bindClaim(lockKey, replay);
            return;
        }
        if (!lock.matches(replay)) {
            throw new IllegalStateException("Idempotency key is already bound to another operation");
        }
        if (lock.responseStatus() == null && replay.responseStatus() != null) {
            jdbc.update(
                    "UPDATE idempotency_lock SET response_status = ?, response_body = ?, "
                            + "legacy_response = ? WHERE lock_key = ?",
                    replay.responseStatus(),
                    replay.responseBody(),
                    replay.legacyResponse(),
                    lockKey);
        }
    }

    /**
     * Saves the first HTTP response snapshot. It is called in the business transaction after the
     * serialized operation returns; the conditional update guarantees a retry can never overwrite
     * the first status or body.
     */
    public void saveResponse(String clientKey, int status, String body) {
        List<Replay> rows = jdbc.query(
                """
                SELECT op, business_key, version, result_ref, response_status, response_body, legacy_response
                FROM idempotency
                WHERE client_key = ?
                """,
                (resultSet, rowNumber) -> replay(resultSet),
                clientKey);
        if (rows.isEmpty()) {
            throw new IllegalStateException("Idempotency row not found for client key: " + clientKey);
        }
        if (rows.get(0).responseStatus() == null) {
            jdbc.update(
                    "UPDATE idempotency SET response_status = ?, response_body = ? WHERE client_key = ?",
                    status,
                    body,
                    clientKey);
        }
        List<Replay> saved = jdbc.query(
                """
                SELECT op, business_key, version, result_ref, response_status, response_body, legacy_response
                FROM idempotency
                WHERE client_key = ?
                """,
                (resultSet, rowNumber) -> replay(resultSet),
                clientKey);
        Replay replay = saved.get(0);
        jdbc.update(
                """
                UPDATE idempotency_lock
                SET response_status = ?, response_body = ?, legacy_response = ?
                WHERE lock_key IN (?, ?)
                """,
                replay.responseStatus(),
                replay.responseBody(),
                replay.legacyResponse(),
                CLIENT_PREFIX + clientKey,
                businessLockKey(replay.businessKey(), replay.operation(), replay.version()));
    }

    /**
     * A pre-V11 row may already own the canonical business key while its client key was left null
     * because that key was occupied by another row. Adopt only the matching row; a different
     * owner is a real key collision and must not be hidden.
     */
    private Optional<Replay> adoptLegacyRow(
            String clientKey, String operation, String businessKey, String version) {
        List<CanonicalRow> rows = jdbc.query(
                """
                SELECT id, client_key, op, business_key, version, result_ref,
                       response_status, response_body, legacy_response
                FROM idempotency
                WHERE business_key = ? AND op = ? AND version = ?
                FOR UPDATE
                """,
                (resultSet, rowNumber) -> new CanonicalRow(
                        resultSet.getLong("id"),
                        resultSet.getString("client_key"),
                        replay(resultSet)),
                businessKey,
                operation,
                version);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        CanonicalRow row = rows.get(0);
        if (row.clientKey() != null && !row.clientKey().equals(clientKey)) {
            throw new IllegalStateException(
                    "Canonical idempotency row is owned by another client key: " + businessKey);
        }
        jdbc.update(
                "UPDATE idempotency SET client_key = ? WHERE id = ? AND client_key IS NULL",
                clientKey,
                row.id());
        return Optional.of(row.replay());
    }

    private Optional<Replay> legacyClientReplay(String clientKey, String lockKey) {
        Optional<Replay> replay = clientReplay(clientKey);
        replay.ifPresent(value -> bindClaim(lockKey, value));
        return replay;
    }

    private Optional<Replay> clientReplay(String clientKey) {
        List<Replay> rows = jdbc.query(
                """
                SELECT op, business_key, version, result_ref, response_status, response_body, legacy_response
                FROM idempotency
                WHERE client_key = ?
                """,
                (resultSet, rowNumber) -> replay(resultSet),
                clientKey);
        return rows.stream().findFirst();
    }

    private Optional<Replay> legacyBusinessReplay(
            String businessKey, String operation, String version, String lockKey) {
        List<Replay> rows = jdbc.query(
                """
                SELECT op, business_key, version, result_ref, response_status, response_body, legacy_response
                FROM idempotency
                WHERE business_key = ? AND op = ? AND version = ?
                """,
                (resultSet, rowNumber) -> replay(resultSet),
                businessKey,
                operation,
                version);
        rows.stream().findFirst().ifPresent(replay -> bindClaim(lockKey, replay));
        return rows.stream().findFirst();
    }

    private LockRow claimLock(String lockKey) {
        // The upsert and the locking read happen in the caller's transaction. Inserting the lock row
        // here (rather than in a nested transaction) avoids needing a second pooled connection.
        jdbc.update("""
                INSERT INTO idempotency_lock (lock_key) VALUES (?)
                ON DUPLICATE KEY UPDATE lock_key = lock_key
                """, lockKey);
        List<LockRow> rows = jdbc.query("""
                SELECT op, business_key, version, result_ref, response_status, response_body,
                       legacy_response, request_actor, request_fingerprint
                FROM idempotency_lock
                WHERE lock_key = ?
                FOR UPDATE
                """,
                (resultSet, rowNumber) -> new LockRow(
                        resultSet.getString("op"),
                        resultSet.getString("business_key"),
                        resultSet.getString("version"),
                        resultSet.getString("result_ref"),
                        resultSet.getObject("response_status", Integer.class),
                        resultSet.getString("response_body"),
                        resultSet.getBoolean("legacy_response"),
                        resultSet.getString("request_actor"),
                        resultSet.getString("request_fingerprint"),
                        lockKey),
                lockKey);
        if (rows.isEmpty()) {
            throw new IllegalStateException("Idempotency lock row disappeared: " + lockKey);
        }
        return rows.get(0);
    }

    private void bindClaim(String lockKey, Replay replay) {
        int updated = jdbc.update("""
                UPDATE idempotency_lock
                SET op = ?, business_key = ?, version = ?, result_ref = ?,
                    response_status = COALESCE(response_status, ?),
                    response_body = COALESCE(response_body, ?),
                    legacy_response = ?
                WHERE lock_key = ? AND op IS NULL
                """,
                replay.operation(),
                replay.businessKey(),
                replay.version(),
                replay.resultRef(),
                replay.responseStatus(),
                replay.responseBody(),
                replay.legacyResponse(),
                lockKey);
        if (updated == 1 || !lockExists(lockKey)) {
            return;
        }
        LockRow existing = currentLock(lockKey);
        if (!existing.matches(replay)) {
            throw new IllegalStateException("Idempotency lock row is already bound to another result: " + lockKey);
        }
    }

    private boolean lockExists(String lockKey) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM idempotency_lock WHERE lock_key = ?",
                Integer.class,
                lockKey);
        return count != null && count > 0;
    }

    private LockRow currentLock(String lockKey) {
        List<LockRow> rows = jdbc.query("""
                SELECT op, business_key, version, result_ref, response_status, response_body,
                       legacy_response, request_actor, request_fingerprint
                FROM idempotency_lock
                WHERE lock_key = ?
                """,
                (resultSet, rowNumber) -> new LockRow(
                        resultSet.getString("op"),
                        resultSet.getString("business_key"),
                        resultSet.getString("version"),
                        resultSet.getString("result_ref"),
                        resultSet.getObject("response_status", Integer.class),
                        resultSet.getString("response_body"),
                        resultSet.getBoolean("legacy_response"),
                        resultSet.getString("request_actor"),
                        resultSet.getString("request_fingerprint"),
                        lockKey),
                lockKey);
        if (rows.isEmpty()) {
            throw new IllegalStateException("Idempotency lock row disappeared: " + lockKey);
        }
        return rows.get(0);
    }

    private Replay validateAlias(LockRow lock, String actor, String fingerprint) {
        if (lock.legacyResponse()) {
            return lock.toReplay();
        }
        if (lock.requestActor() == null || lock.requestFingerprint() == null) {
            throw new IllegalStateException(
                    "Non-legacy idempotency alias has no request fingerprint: " + lock.lockKey());
        }
        if (!lock.requestActor().equals(actor)) {
            throw new ProblemException(HttpStatus.FORBIDDEN, "FORBIDDEN",
                    "Idempotency-Key 已被其他用户使用");
        }
        if (!lock.requestFingerprint().equals(fingerprint)) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "同一 Idempotency-Key 的请求内容与首次请求不一致",
                    Map.of("errors", List.of(Map.of(
                            "field", "Idempotency-Key",
                            "message", "请求内容与首次请求不一致"))));
        }
        return lock.toReplay();
    }

    private void recordAliasIdentity(String lockKey, String actor, String fingerprint) {
        jdbc.update("""
                UPDATE idempotency_lock
                SET request_actor = ?, request_fingerprint = ?
                WHERE lock_key = ? AND op IS NULL
                """, actor, fingerprint, lockKey);
    }

    private static String requestFingerprint(
            String actor, String operation, String resource, String... semanticFields) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
        updateFingerprint(digest, actor);
        updateFingerprint(digest, operation);
        updateFingerprint(digest, resource);
        for (String field : semanticFields) {
            updateFingerprint(digest, field);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void updateFingerprint(MessageDigest digest, String value) {
        // Length-prefix every UTF-8 value; -1 distinguishes null from an empty value.
        if (value == null) {
            digest.update("-1;".getBytes(StandardCharsets.UTF_8));
            return;
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update((bytes.length + ";").getBytes(StandardCharsets.UTF_8));
        digest.update(bytes);
    }

    private static String businessLockKey(String businessKey, String operation, String version) {
        // Length-prefix the business key so values containing ':' cannot collide.
        return BUSINESS_PREFIX + businessKey.codePointCount(0, businessKey.length())
                + ":" + businessKey + ":" + operation + ":" + version;
    }

    private static Replay replay(ResultSet resultSet) throws SQLException {
        return new Replay(
                resultSet.getString("op"),
                resultSet.getString("business_key"),
                resultSet.getString("version"),
                resultSet.getString("result_ref"),
                resultSet.getObject("response_status", Integer.class),
                resultSet.getString("response_body"),
                resultSet.getBoolean("legacy_response"));
    }

    private record CanonicalRow(long id, String clientKey, Replay replay) {
    }

    private record LockRow(
            String operation,
            String businessKey,
            String version,
            String resultRef,
            Integer responseStatus,
            String responseBody,
            boolean legacyResponse,
            String requestActor,
            String requestFingerprint,
            String lockKey) {

        Replay toReplay() {
            return new Replay(
                    operation, businessKey, version, resultRef, responseStatus, responseBody, legacyResponse);
        }

        boolean matches(Replay replay) {
            return Objects.equals(operation, replay.operation())
                    && Objects.equals(businessKey, replay.businessKey())
                    && Objects.equals(version, replay.version())
                    && Objects.equals(resultRef, replay.resultRef());
        }
    }
}

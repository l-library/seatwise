package com.seatwise.ops;

import com.seatwise.audit.AuditWriter;
import com.seatwise.common.ProblemException;
import com.seatwise.policy.PolicyRepository;
import com.seatwise.prediction.ModelRepository;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Runtime feature flags with a short cache and optimistic version check. */
@Service
public class FeatureFlagService {

    public record Snapshot(boolean prediction, boolean waitlist, boolean oversell, boolean llm,
            long version) {
        public Map<String, Object> featureFlags() {
            Map<String, Object> values = new LinkedHashMap<>();
            values.put("prediction", prediction);
            values.put("waitlist", waitlist);
            values.put("oversell", oversell);
            values.put("llm", llm);
            return values;
        }
    }

    private static final long CACHE_TTL_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final Set<String> KEYS = Set.of(
            "prediction", "waitlist", "oversell", "llm");

    private final JdbcTemplate jdbc;
    private final PolicyRepository policies;
    private final ModelRepository models;
    private final AuditWriter audit;
    private volatile Snapshot cache;
    private volatile long cacheExpiresAt;

    public FeatureFlagService(JdbcTemplate jdbc, PolicyRepository policies,
            ModelRepository models, AuditWriter audit) {
        this.jdbc = jdbc;
        this.policies = policies;
        this.models = models;
        this.audit = audit;
    }

    public Snapshot snapshot() {
        long now = System.nanoTime();
        Snapshot current = cache;
        if (current != null && now < cacheExpiresAt) {
            return current;
        }
        synchronized (this) {
            now = System.nanoTime();
            current = cache;
            if (current != null && now < cacheExpiresAt) {
                return current;
            }
            current = load();
            cache = current;
            cacheExpiresAt = now + CACHE_TTL_NANOS;
            return current;
        }
    }

    public boolean enabled(String key) {
        Snapshot value = snapshot();
        return switch (key) {
            case "prediction" -> value.prediction();
            case "waitlist" -> value.waitlist();
            case "oversell" -> value.oversell();
            case "llm" -> value.llm();
            default -> throw new IllegalArgumentException("unknown feature flag: " + key);
        };
    }

    public Map<String, Object> view() {
        return view(snapshot());
    }

    public Map<String, Object> view(Snapshot value) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("policy_version", policies.findActive()
                .map(PolicyRepository.Row::version).orElse(0));
        body.put("model_version", models.active("FIND_SEAT")
                .map(ModelRepository.Row::modelVersion).orElse(null));
        body.put("feature_flag", value.featureFlags());
        return body;
    }

    @Transactional
    public Snapshot update(Map<String, Object> patch, String reason, String actor,
            Long expectedVersion) {
        if (patch == null || patch.isEmpty()) {
            throw validation("feature_flag", "至少提交一个开关");
        }
        if (reason == null || reason.isBlank()) {
            throw validation("reason", "开关修改必须填写理由");
        }
        for (Map.Entry<String, Object> entry : patch.entrySet()) {
            if (!KEYS.contains(entry.getKey())) {
                throw validation("feature_flag." + entry.getKey(), "未知开关");
            }
            if (!(entry.getValue() instanceof Boolean)) {
                throw validation("feature_flag." + entry.getKey(), "开关值必须是布尔值");
            }
        }
        if (Boolean.TRUE.equals(patch.get("llm"))) {
            throw validation("feature_flag.llm", "本轮未实现 L1，LLM 开关只能关闭");
        }
        if (Boolean.TRUE.equals(patch.get("oversell"))) {
            throw validation("feature_flag.oversell", "G4 未通过，超额准入不能开启");
        }
        Snapshot before = loadForUpdate();
        if (expectedVersion != null && expectedVersion != before.version()) {
            throw new ProblemException(HttpStatus.CONFLICT, "VALIDATION_FAILED",
                    "开关版本已变化，请重新读取后再修改");
        }
        Map<String, Object> merged = before.featureFlags();
        merged.putAll(patch);
        long nextVersion = before.version() + 1;
        int updated = jdbc.update("""
                UPDATE feature_flag
                SET prediction = ?, waitlist = ?, oversell = ?, llm = ?,
                    version = ?, reason = ?, updated_by = ?, updated_at = CURRENT_TIMESTAMP
                WHERE id = 1 AND version = ?
                """, merged.get("prediction"), merged.get("waitlist"), merged.get("oversell"),
                merged.get("llm"), nextVersion, reason.trim(), actor, before.version());
        if (updated == 0) {
            throw new ProblemException(HttpStatus.CONFLICT, "VALIDATION_FAILED",
                    "开关版本已变化，请重新读取后再修改");
        }
        Snapshot after = new Snapshot(
                (Boolean) merged.get("prediction"), (Boolean) merged.get("waitlist"),
                (Boolean) merged.get("oversell"), (Boolean) merged.get("llm"), nextVersion);
        invalidateAfterCommit();
        audit.record(actor, "UPDATE_FLAGS", "FEATURE_FLAG", "1", reason.trim(),
                Map.of("version", nextVersion, "feature_flag", after.featureFlags()));
        return after;
    }

    private Snapshot load() {
        return jdbc.queryForObject("""
                SELECT prediction, waitlist, oversell, llm, version
                FROM feature_flag WHERE id = 1
                """, (rs, rowNumber) -> new Snapshot(
                rs.getBoolean("prediction"), rs.getBoolean("waitlist"),
                rs.getBoolean("oversell"), rs.getBoolean("llm"), rs.getLong("version")));
    }

    private Snapshot loadForUpdate() {
        return jdbc.queryForObject("""
                SELECT prediction, waitlist, oversell, llm, version
                FROM feature_flag WHERE id = 1 FOR UPDATE
                """, (rs, rowNumber) -> new Snapshot(
                rs.getBoolean("prediction"), rs.getBoolean("waitlist"),
                rs.getBoolean("oversell"), rs.getBoolean("llm"), rs.getLong("version")));
    }

    private synchronized void invalidate() {
        cache = null;
        cacheExpiresAt = 0;
    }

    private void invalidateAfterCommit() {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            invalidate();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                invalidate();
            }
        });
    }

    private static ProblemException validation(String field, String message) {
        return new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                message, Map.of("errors", List.of(Map.of("field", field, "message", message))));
    }
}

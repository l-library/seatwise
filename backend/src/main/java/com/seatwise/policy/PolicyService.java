package com.seatwise.policy;

import com.seatwise.audit.AuditWriter;
import com.seatwise.common.Auth;
import com.seatwise.common.Auth.CurrentUser;
import com.seatwise.common.PageResponse;
import com.seatwise.common.ProblemException;
import com.seatwise.common.Times;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/** 政策版本化：草稿可改、历史只读、生效只移动指针（ADR-5、UC-12）。 */
@Service
public class PolicyService {

    private static final int MAX_PAGE_SIZE = 100;
    private static final String ACTIVATE_OP = "ACTIVATE";

    private final PolicyRepository repository;
    private final PolicyIdempotencyRepository idempotencyRepository;
    private final AuditWriter audit;
    private final ObjectMapper objectMapper;

    public PolicyService(PolicyRepository repository,
            PolicyIdempotencyRepository idempotencyRepository, AuditWriter audit,
            ObjectMapper objectMapper) {
        this.repository = repository;
        this.idempotencyRepository = idempotencyRepository;
        this.audit = audit;
        this.objectMapper = objectMapper;
    }

    /** 生效结果：replay 为 true 表示命中幂等键、返回首次结果。 */
    public record Activation(Map<String, Object> body, boolean replay) {
    }

    public record BookingPolicy(
            int version,
            int gracePeriodMinutes,
            int awayTimeoutMinutes,
            int singleBookingMinutes,
            int dailyBookingMinutes,
            int creditThreshold,
            double oversellRatioMax,
            int waitlistCapacity,
            int waitlistConfirmTimeoutMinutes,
            List<CreditPriorityTier> creditPriorityTiers,
            Map<String, Integer> creditRuleDeltas) {
    }

    public record CreditPriorityTier(int minimumScore, int advanceBookingHours) {
    }

    public Map<String, Object> current(CurrentUser user) {
        return view(active(), user);
    }

    public PageResponse<Map<String, Object>> list(int page, int size) {
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        int safePage = Math.max(page, 0);
        List<Map<String, Object>> items = repository.page(safeSize, safePage * safeSize).stream()
                .map(this::summary)
                .toList();
        return new PageResponse<>(items, safePage, safeSize, repository.count());
    }

    public Map<String, Object> get(int version, CurrentUser user) {
        return view(find(version), user);
    }

    @Transactional
    public Map<String, Object> createDraft(Map<String, Object> params, String reason, String operator) {
        if (params == null || params.isEmpty()) {
            throw validation("params", "至少提交一个要修改的参数");
        }
        if (reason == null || reason.isBlank()) {
            throw validation("reason", "必须填写变更理由");
        }
        PolicyRepository.Row baseline = active();
        Map<String, Object> merged = merge(parse(baseline.params()), params);
        List<Map<String, String>> errors = PolicyValidator.validate(merged);
        if (!errors.isEmpty()) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "POLICY_PARAM_OUT_OF_RANGE",
                    "政策参数越界", Map.of("errors", errors));
        }
        int version = repository.nextVersion();
        repository.insertDraft(version, write(merged), operator, reason);
        audit.record(operator, "CREATE_POLICY_DRAFT", "POLICY_VERSION",
                String.valueOf(version), reason, Map.of("baseline_version", baseline.version()));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("policy_version", version);
        body.put("status", "DRAFT");
        return body;
    }

    @Transactional
    public Activation activate(int version, Boolean confirm, String reason, String operator,
            String idempotencyKey) {
        requireIdempotencyKey(idempotencyKey);
        if (!Boolean.TRUE.equals(confirm)) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "CONFIRMATION_REQUIRED",
                    "生效政策需要二次确认");
        }
        PolicyRepository.Row target = find(version);
        // 业务键必须是请求头：用版本号当业务键会让回滚（再次激活旧版本）永远命中重放。
        boolean firstAttempt = idempotencyRepository.claim(idempotencyKey, ACTIVATE_OP,
                String.valueOf(version));
        if (!firstAttempt) {
            return new Activation(activationView(find(version)), true);
        }
        if ("ACTIVE".equals(target.status())) {
            return new Activation(activationView(target), false);
        }
        repository.supersedeActive();
        if (repository.activate(version) == 0) {
            throw new ProblemException(HttpStatus.CONFLICT, "BOOKING_STATE_CONFLICT",
                    "该版本当前状态不允许生效",
                    Map.of("current_state", target.status()));
        }
        audit.record(operator, "ACTIVATE_POLICY", "POLICY_VERSION",
                String.valueOf(version), reason, Map.of("previous_status", target.status()));
        return new Activation(activationView(find(version)), false);
    }

    private static void requireIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "缺少 Idempotency-Key 请求头",
                    Map.of("errors", List.of(Map.of("field", "Idempotency-Key",
                            "message", "生效政策必须携带幂等键"))));
        }
        try {
            UUID.fromString(idempotencyKey);
        } catch (IllegalArgumentException ex) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "Idempotency-Key 必须是 UUID",
                    Map.of("errors", List.of(Map.of("field", "Idempotency-Key",
                            "message", "格式应为 UUID"))));
        }
    }

    /** 指定历史版本的计分规则分值；版本不存在或未配置时为空。 */
    public Optional<Map<String, Integer>> ruleDeltasForVersion(int version) {
        return repository.findByVersion(version).map(row -> ruleDeltas(parse(row.params())));
    }

    public BookingPolicy bookingPolicy() {
        return toBookingPolicy(active());
    }

    public BookingPolicy bookingPolicy(int version) {
        return toBookingPolicy(find(version));
    }

    /** 当前生效版本的计分规则分值；没有生效版本时返回空 map，由 CreditRules 用默认值。 */
    public Map<String, Integer> activeRuleDeltas() {
        return repository.findActive()
                .map(row -> ruleDeltas(parse(row.params())))
                .orElseGet(Map::of);
    }

    private PolicyRepository.Row active() {
        return repository.findActive()
                .orElseThrow(() -> new ProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND",
                        "没有生效的政策版本"));
    }

    private PolicyRepository.Row find(int version) {
        return repository.findByVersion(version)
                .orElseThrow(() -> new ProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND",
                        "政策版本不存在：" + version));
    }

    private Map<String, Object> view(PolicyRepository.Row row, CurrentUser user) {
        Map<String, Object> params = parse(row.params());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("policy_version", row.version());
        body.put("status", row.status());
        body.put("effective_at", Times.utc(row.effectiveAt()));
        body.put("effective_by", row.operator());
        body.put("public_params", publicParams(params));
        if (user.role() != Auth.Role.STUDENT) {
            body.put("params", params);
        }
        return body;
    }

    private BookingPolicy toBookingPolicy(PolicyRepository.Row row) {
        Map<String, Object> params = parse(row.params());
        Map<?, ?> limits = requiredMap(params, "max_booking_minutes");
        Object ratio = params.get("oversell_ratio_max");
        if (!(ratio instanceof Number ratioValue)) {
            throw new IllegalStateException("Policy parameter is missing or invalid: oversell_ratio_max");
        }
        Object tiersValue = params.get("credit_priority_tiers");
        if (!(tiersValue instanceof List<?> tiers)) {
            throw new IllegalStateException("Policy parameter is missing or invalid: credit_priority_tiers");
        }
        List<CreditPriorityTier> parsedTiers = tiers.stream()
                .map(value -> {
                    if (!(value instanceof Map<?, ?> tier)) {
                        throw new IllegalStateException("Policy credit_priority_tiers contains an invalid entry");
                    }
                    return new CreditPriorityTier(
                            requiredInt(tier, "min_score"),
                            requiredInt(tier, "advance_booking_hours"));
                })
                .toList();
        return new BookingPolicy(
                row.version(),
                requiredInt(params, "grace_period_minutes"),
                optionalInt(params, "away_timeout_minutes", 30),
                requiredInt(limits, "single"),
                requiredInt(limits, "daily"),
                requiredInt(params, "credit_threshold"),
                ratioValue.doubleValue(),
                requiredInt(params, "waitlist_capacity_per_slot"),
                requiredInt(params, "waitlist_confirm_timeout_minutes"),
                parsedTiers,
                ruleDeltas(params));
    }

    private static Map<?, ?> requiredMap(Map<String, Object> source, String name) {
        Object value = source.get(name);
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalStateException("Policy parameter is missing or invalid: " + name);
        }
        return map;
    }

    private static int requiredInt(Map<?, ?> source, String name) {
        Object value = source.get(name);
        if (!(value instanceof Number number)) {
            throw new IllegalStateException("Policy parameter is missing or invalid: " + name);
        }
        return number.intValue();
    }

    private static int optionalInt(Map<?, ?> source, String name, int fallback) {
        Object value = source.get(name);
        if (value == null) {
            return fallback;
        }
        if (!(value instanceof Number number)) {
            throw new IllegalStateException("Policy parameter is invalid: " + name);
        }
        return number.intValue();
    }

    private Map<String, Object> summary(PolicyRepository.Row row) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("policy_version", row.version());
        body.put("status", row.status());
        body.put("effective_at", Times.utc(row.effectiveAt()));
        body.put("effective_by", row.operator());
        body.put("reason", row.reason());
        body.put("created_at", Times.utc(row.createdAt()));
        return body;
    }

    private Map<String, Object> activationView(PolicyRepository.Row row) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("policy_version", row.version());
        body.put("status", row.status());
        body.put("effective_at", Times.utc(row.effectiveAt()));
        return body;
    }

    private static Map<String, Object> publicParams(Map<String, Object> params) {
        Map<String, Object> publicParams = new LinkedHashMap<>();
        publicParams.put("grace_period_minutes", params.get("grace_period_minutes"));
        publicParams.put("max_booking_minutes", params.get("max_booking_minutes"));
        return publicParams;
    }

    private static ProblemException validation(String field, String message) {
        return new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", message,
                Map.of("errors", List.of(Map.of("field", field, "message", message))));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parse(String json) {
        return (Map<String, Object>) objectMapper.readValue(json, Map.class);
    }

    private Map<String, Object> merge(Map<String, Object> base, Map<String, Object> overrides) {
        Map<String, Object> merged = new LinkedHashMap<>(base);
        overrides.forEach((key, value) -> {
            if (value instanceof Map<?, ?> incoming && merged.get(key) instanceof Map<?, ?> existing) {
                Map<String, Object> nested = new LinkedHashMap<>();
                existing.forEach((nestedKey, nestedValue) ->
                        nested.put(String.valueOf(nestedKey), nestedValue));
                incoming.forEach((nestedKey, nestedValue) ->
                        nested.put(String.valueOf(nestedKey), nestedValue));
                merged.put(key, nested);
            } else {
                merged.put(key, value);
            }
        });
        return merged;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Integer> ruleDeltas(Map<String, Object> params) {
        Object value = params.get("credit_rule_deltas");
        if (!(value instanceof Map<?, ?> deltas)) {
            return Map.of();
        }
        Map<String, Integer> result = new LinkedHashMap<>();
        deltas.forEach((code, delta) -> {
            if (delta instanceof Number number) {
                result.put(String.valueOf(code), number.intValue());
            }
        });
        return result;
    }

    private String write(Map<String, Object> value) {
        return objectMapper.writeValueAsString(value);
    }
}

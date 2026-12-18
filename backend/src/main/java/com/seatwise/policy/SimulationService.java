package com.seatwise.policy;

import com.seatwise.common.ProblemException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/** UC-14: replay the selected history window through the same policy engine. */
@Service
public class SimulationService {

    public record Window(String from, String to) {
    }

    public record CreateRequest(Map<String, Object> candidate_params, String baseline,
            Window window) {
    }

    public record Accepted(String simulationId, String status, int pollAfterSeconds) {
    }

    private static final Set<String> ONLINE_CANDIDATE_KEYS = Set.of(
            "grace_period_minutes", "away_timeout_minutes", "max_booking_minutes");
    private static final String SUPPORTED_PARAMETER_NAMES =
            "grace_period_minutes、away_timeout_minutes、max_booking_minutes.single、"
                    + "max_booking_minutes.daily";
    private static final int DEFAULT_AWAY_TIMEOUT_MINUTES = 30;

    private final PolicyRepository policies;
    private final SimulationRepository reports;
    private final SimulationReportWriter writer;
    private final OnlineSimulationEngine engine;
    private final ObjectMapper objectMapper;

    public SimulationService(PolicyRepository policies, SimulationRepository reports,
            SimulationReportWriter writer, OnlineSimulationEngine engine,
            ObjectMapper objectMapper) {
        this.policies = policies;
        this.reports = reports;
        this.writer = writer;
        this.engine = engine;
        this.objectMapper = objectMapper;
    }

    public Accepted create(CreateRequest request, String operator) {
        if (request == null || !"current".equals(request.baseline())) {
            throw problem("baseline 只支持 current");
        }
        if (request.window() == null) {
            throw problem("必须提供历史窗口");
        }
        LocalDate from = date(request.window().from(), "window.from");
        LocalDate to = date(request.window().to(), "window.to");
        if (!from.isBefore(to) || ChronoUnit.DAYS.between(from, to) > 93
                || to.isAfter(LocalDate.now(ZoneOffset.UTC))) {
            throw problem("请选择过去的历史区间，每次最多比较93天");
        }
        PolicyRepository.Row current = policies.findActive()
                .orElseThrow(() -> problem("没有生效政策版本"));
        if (request.candidate_params() == null || request.candidate_params().isEmpty()) {
            throw problem("必须提供 candidate_params");
        }
        Map<String, Object> candidate = request.candidate_params();
        validateCandidateShape(candidate);
        Map<String, Object> baseline = new LinkedHashMap<>(parseMap(current.params()));
        baseline.putIfAbsent("away_timeout_minutes", DEFAULT_AWAY_TIMEOUT_MINUTES);
        Map<String, Object> merged = mergeCandidate(baseline, candidate);
        List<Map<String, String>> errors = PolicyValidator.validate(merged);
        if (!errors.isEmpty()) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "候选政策参数不合法",
                    Map.of("errors", errors));
        }
        OnlineSimulationEngine.ReplayPolicy baselinePolicy = replayPolicy(baseline);
        OnlineSimulationEngine.ReplayPolicy candidatePolicy = replayPolicy(merged);
        if (baselinePolicy.equals(candidatePolicy)) {
            throw problem("候选参数与当前生效政策一致，至少修改一项可模拟参数："
                    + SUPPORTED_PARAMETER_NAMES);
        }
        OnlineSimulationEngine.Run run = engine
                .simulate(from, to, baselinePolicy, candidatePolicy).orElse(null);
        String simulationId = "sim_" + UUID.randomUUID().toString()
                .replace("-", "").substring(0, 12);
        if (run == null) {
            writer.insertFailed(simulationId, current.version(), json(candidate), from, to,
                    json(List.of("所选日期没有可重放的预约历史，请调整日期区间后重试。")),
                    operator);
            return new Accepted(simulationId, "FAILED", 1);
        }
        writer.insertDone(simulationId, current.version(), json(candidate), from, to,
                run.directionOnly(), json(run.results()), json(run.dataNotes()),
                run.coverage(), run.modelVersion(), operator);
        return new Accepted(simulationId, "DONE", 1);
    }

    private void validateCandidateShape(Map<String, Object> candidate) {
        for (String key : candidate.keySet()) {
            if (!ONLINE_CANDIDATE_KEYS.contains(key)) {
                throw problem("不支持的候选参数：" + key + "；当前模拟支持："
                        + SUPPORTED_PARAMETER_NAMES);
            }
        }
        if (candidate.containsKey("grace_period_minutes")) {
            requireInteger(candidate.get("grace_period_minutes"), "grace_period_minutes");
        }
        if (candidate.containsKey("away_timeout_minutes")) {
            requireInteger(candidate.get("away_timeout_minutes"), "away_timeout_minutes");
        }
        if (candidate.containsKey("max_booking_minutes")) {
            Object value = candidate.get("max_booking_minutes");
            if (!(value instanceof Map<?, ?> limits)) {
                throw problem("max_booking_minutes 必须是仅含 single、daily 的对象；当前模拟支持："
                        + SUPPORTED_PARAMETER_NAMES);
            }
            for (Object key : limits.keySet()) {
                if (!"single".equals(key) && !"daily".equals(key)) {
                    throw problem("不支持的候选参数：max_booking_minutes." + key
                            + "；当前模拟支持：" + SUPPORTED_PARAMETER_NAMES);
                }
            }
            if (limits.containsKey("single")) {
                requireInteger(limits.get("single"), "max_booking_minutes.single");
            }
            if (limits.containsKey("daily")) {
                requireInteger(limits.get("daily"), "max_booking_minutes.daily");
            }
        }
    }

    private static void requireInteger(Object value, String field) {
        if (!(value instanceof Number number)) {
            throw problem(field + " 必须是整数");
        }
        double parsed = number.doubleValue();
        if (!Double.isFinite(parsed) || parsed != Math.rint(parsed)
                || parsed < Integer.MIN_VALUE || parsed > Integer.MAX_VALUE) {
            throw problem(field + " 必须是整数");
        }
    }

    private static Map<String, Object> mergeCandidate(Map<String, Object> baseline,
            Map<String, Object> candidate) {
        Map<String, Object> merged = new LinkedHashMap<>(baseline);
        if (candidate.containsKey("grace_period_minutes")) {
            merged.put("grace_period_minutes", candidate.get("grace_period_minutes"));
        }
        if (candidate.containsKey("away_timeout_minutes")) {
            merged.put("away_timeout_minutes", candidate.get("away_timeout_minutes"));
        }
        if (candidate.get("max_booking_minutes") instanceof Map<?, ?> overrides) {
            Map<String, Object> limits = new LinkedHashMap<>();
            if (baseline.get("max_booking_minutes") instanceof Map<?, ?> existing) {
                for (Map.Entry<?, ?> entry : existing.entrySet()) {
                    limits.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
            for (Map.Entry<?, ?> entry : overrides.entrySet()) {
                limits.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            merged.put("max_booking_minutes", limits);
        }
        return merged;
    }

    private static OnlineSimulationEngine.ReplayPolicy replayPolicy(
            Map<String, Object> params) {
        Map<?, ?> limits = (Map<?, ?>) params.get("max_booking_minutes");
        return new OnlineSimulationEngine.ReplayPolicy(
                policyInt(params.get("grace_period_minutes"), "grace_period_minutes"),
                policyInt(params.get("away_timeout_minutes"), "away_timeout_minutes"),
                policyInt(limits.get("single"), "max_booking_minutes.single"),
                policyInt(limits.get("daily"), "max_booking_minutes.daily"));
    }

    private static int policyInt(Object value, String field) {
        if (!(value instanceof Number number)) {
            throw new IllegalStateException("policy parameter is invalid: " + field);
        }
        return number.intValue();
    }

    public Map<String, Object> get(String simulationId) {
        SimulationRepository.Row row = reports.find(simulationId)
                .orElseThrow(() -> new ProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND",
                        "模拟任务不存在：" + simulationId));
        PolicyRepository.Row policy = policies.findByVersion(row.baselinePolicyVersion())
                .orElse(null);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("simulation_id", row.simulationId());
        body.put("status", row.status());
        Map<String, Object> baseline = new LinkedHashMap<>();
        baseline.put("policy_version", row.baselinePolicyVersion());
        baseline.put("params", policy == null ? Map.of() : parseMap(policy.params()));
        body.put("baseline", baseline);
        body.put("candidate", Map.of("params", parseMap(row.candidateParams())));
        body.put("window", window(row.windowFrom(), row.windowTo()));
        body.put("results", parseList(row.results()));
        body.put("direction_only", row.directionOnly());
        if (row.coverage() != null) {
            body.put("coverage", row.coverage().doubleValue());
        }
        body.put("data_notes", parseList(row.dataNotes()));
        if (row.modelVersion() != null) {
            body.put("model_version", row.modelVersion());
        }
        body.put("created_at", row.createdAt().atOffset(ZoneOffset.UTC).toString());
        return body;
    }

    public Map<String, Object> historyWindow() {
        return engine.historyWindow();
    }

    private Map<String, Object> window(LocalDate from, LocalDate to) {
        Map<String, Object> window = new LinkedHashMap<>();
        window.put("from", from.toString());
        window.put("to", to.toString());
        window.put("weeks", (int) (ChronoUnit.DAYS.between(from, to) / 7));
        return window;
    }

    private static LocalDate date(String value, String field) {
        try {
            return LocalDate.parse(value);
        } catch (RuntimeException exception) {
            throw problem(field + " 必须是 ISO 日期");
        }
    }

    private String json(Object value) {
        return objectMapper.writeValueAsString(value);
    }

    private Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> value = (Map<String, Object>) objectMapper.readValue(json, Map.class);
        return value == null ? Map.of() : value;
    }

    private List<Object> parseList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        @SuppressWarnings("unchecked")
        List<Object> value = (List<Object>) objectMapper.readValue(json, List.class);
        return value == null ? List.of() : value;
    }

    private static ProblemException problem(String message) {
        return new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", message);
    }
}

package com.seatwise.policy;

import com.seatwise.common.ProblemException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/** UC-14: stored demo report plus online KTH fake-log replay for other requests. */
@Service
public class SimulationService {

    public record Window(String from, String to) {
    }

    public record CreateRequest(Map<String, Object> candidate_params, String baseline,
            Window window) {
    }

    public record Accepted(String simulationId, String status, int pollAfterSeconds) {
    }

    public static final String DEMO_ID = "sim_demo_30_60";
    public static final LocalDate DEMO_FROM = LocalDate.of(2025, 5, 5);
    public static final LocalDate DEMO_TO = LocalDate.of(2025, 6, 2);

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
        if (!from.isBefore(to)) {
            throw problem("window.from 必须早于 window.to");
        }
        PolicyRepository.Row current = policies.findActive()
                .orElseThrow(() -> problem("没有生效政策版本"));
        Map<String, Object> candidate = request.candidate_params() == null
                ? Map.of() : request.candidate_params();
        if (isDemo(current, candidate, from, to)) {
            SimulationRepository.Row report = reports.find(DEMO_ID).orElse(null);
            if (report != null && "DONE".equals(report.status())
                    && report.baselinePolicyVersion() == current.version()
                    && from.equals(report.windowFrom()) && to.equals(report.windowTo())) {
                return new Accepted(DEMO_ID, "DONE", 1);
            }
        }
        String simulationId = "sim_" + UUID.randomUUID().toString()
                .replace("-", "").substring(0, 12);
        Map<String, Object> baseline = parseMap(current.params());
        Integer candidateGrace = candidate.get("grace_period_minutes") instanceof Number number
                ? number.intValue() : null;
        Integer baselineGrace = baseline.get("grace_period_minutes") instanceof Number number
                ? number.intValue() : null;
        if (candidateGrace == null || baselineGrace == null) {
            writer.insertFailed(simulationId, current.version(), json(candidate), from, to,
                    json(List.of("在线模拟目前要求 baseline/candidate 都提供 grace_period_minutes。")),
                    operator);
            return new Accepted(simulationId, "FAILED", 1);
        }
        OnlineSimulationEngine.Run run = engine
                .simulate(from, to, baselineGrace, candidateGrace).orElse(null);
        if (run == null) {
            writer.insertFailed(simulationId, current.version(), json(candidate), from, to,
                    json(List.of("模拟窗口内没有 KTH 假日志；请先执行 KTH simulation history seed。")),
                    operator);
            return new Accepted(simulationId, "FAILED", 1);
        }
        writer.insertDone(simulationId, current.version(), json(candidate), from, to,
                run.directionOnly(), json(run.results()), json(run.dataNotes()),
                run.coverage(), run.modelVersion(), operator);
        return new Accepted(simulationId, "DONE", 1);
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

    private boolean isDemo(PolicyRepository.Row current,
            Map<String, Object> candidate, LocalDate from, LocalDate to) {
        if (current.version() != 2 || !DEMO_FROM.equals(from) || !DEMO_TO.equals(to)) {
            return false;
        }
        if (candidate.size() != 1 || !(candidate.get("grace_period_minutes") instanceof Number n)) {
            return false;
        }
        Map<String, Object> baseline = parseMap(current.params());
        return n.intValue() == 60 && baseline.get("grace_period_minutes") instanceof Number b
                && b.intValue() == 30;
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

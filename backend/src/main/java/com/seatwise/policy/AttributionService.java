package com.seatwise.policy;

import com.seatwise.common.ProblemException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/** UC-14 before/after attribution. It is deliberately not a causal (DID) estimator. */
@Service
public class AttributionService {

    private final PolicyRepository policies;
    private final SimulationRepository reports;
    private final ObjectMapper objectMapper;

    public AttributionService(PolicyRepository policies, SimulationRepository reports,
            ObjectMapper objectMapper) {
        this.policies = policies;
        this.reports = reports;
        this.objectMapper = objectMapper;
    }

    public Map<String, Object> attribution(int policyVersion, LocalDate from, LocalDate to) {
        if ((from == null) != (to == null)) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "from 和 to 必须同时提供");
        }
        if (from != null && !from.isBefore(to)) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "from 必须早于 to");
        }
        if (policies.findByVersion(policyVersion).isEmpty()) {
            throw new ProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND",
                    "政策版本不存在：" + policyVersion);
        }
        SimulationRepository.Row report = reports.findDoneByPolicyVersion(policyVersion).stream()
                .filter(row -> from == null || (from.equals(row.windowFrom())
                        && to.equals(row.windowTo())))
                .findFirst()
                .orElse(null);
        List<Map<String, Object>> rows = new ArrayList<>();
        if (report != null) {
            for (Object item : parseList(report.results())) {
                if (!(item instanceof Map<?, ?> result)) {
                    continue;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("key", result.get("key"));
                row.put("before", result.get("baseline"));
                row.put("after", result.get("candidate"));
                row.put("delta", result.get("delta"));
                row.put("unit", result.get("unit"));
                row.put("confidence", result.get("confidence"));
                rows.add(row);
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("method", "before_after");
        body.put("causal_claim", false);
        body.put("policy_version", policyVersion);
        Map<String, Object> window = new LinkedHashMap<>();
        if (report == null) {
            if (from != null) {
                window.put("from", from.toString());
            }
            if (to != null) {
                window.put("to", to.toString());
            }
        } else {
            window.put("from", report.windowFrom().toString());
            window.put("to", report.windowTo().toString());
            body.put("simulation_id", report.simulationId());
        }
        body.put("window", window);
        body.put("rows", rows);
        body.put("source", "simulation_report");
        body.put("data_notes", List.of(
                "C3 归因使用已存 KTH 演示模拟的前后对比，不是上线后实测；",
                "method=before_after，causal_claim=false；未做 DID 平行趋势检验，不能解释为因果。"));
        return body;
    }

    private List<Object> parseList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        @SuppressWarnings("unchecked")
        List<Object> value = (List<Object>) objectMapper.readValue(json, List.class);
        return value == null ? List.of() : value;
    }
}

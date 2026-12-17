package com.seatwise.prediction;

import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** Release-gate checks shared by model activation, batch scoring, and read queries. */
@Component
public class ModelGatePolicy {

    private final ObjectMapper objectMapper;

    public ModelGatePolicy(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * A model is publishable only when all required gates are present and PASS. Persistence
     * comparison rows can still be selected as ACTIVE, but they must not produce user-facing
     * numbers when they fail this check.
     */
    public boolean publishable(ModelRepository.Row row) {
        Map<String, Object> gates = parse(row.gates());
        List<String> required = "DAILY_DEMAND".equals(row.family())
                ? List.of("g1") : List.of("g2", "g3");
        return required.stream().allMatch(key -> "PASS".equals(gates.get(key)))
                && gates.values().stream().allMatch(value -> "PASS".equals(value));
    }

    /** Mocks and assumption-only models can feed internal batches but never public numbers. */
    public boolean assumptionOnly(ModelRepository.Row row) {
        Map<String, Object> metrics = parse(row.metrics());
        return Boolean.TRUE.equals(metrics.get("assumption_only"));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parse(String json) {
        return (Map<String, Object>) objectMapper.readValue(json, Map.class);
    }
}

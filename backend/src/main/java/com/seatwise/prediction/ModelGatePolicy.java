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

    /** Gate requirements depend on the model family, never on its name or provenance. */
    public boolean publishable(ModelRepository.Row row) {
        Map<String, Object> gates = parse(row.gates());
        List<String> required = switch (row.family()) {
            case "DAILY_DEMAND", "DAILY_DEMAND_7D" -> List.of("g1");
            case "OCCUPANCY", "FIND_SEAT", "ZONE_FORECAST_7D" -> List.of("g2", "g3");
            default -> List.of("contract");
        };
        return required.stream().allMatch(key -> "PASS".equals(gates.get(key)))
                && gates.values().stream().allMatch(value -> "PASS".equals(value));
    }

    /** Provenance metadata, independent of release eligibility. */
    public boolean assumptionOnly(ModelRepository.Row row) {
        Map<String, Object> metrics = parse(row.metrics());
        return Boolean.TRUE.equals(metrics.get("assumption_only"));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parse(String json) {
        return (Map<String, Object>) objectMapper.readValue(json, Map.class);
    }
}

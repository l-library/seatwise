package com.seatwise.prediction;

import com.seatwise.audit.AuditWriter;
import com.seatwise.common.IdempotencyService;
import com.seatwise.common.ProblemException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/** 模型版本列表与按族切换；发布资格只在服务端判定（UC-15 / 7.5.3）。 */
@Service
public class ModelService {

    private static final String ACTIVATE_OP = "ACTIVATE_MODEL";

    public record Activation(Map<String, Object> body, boolean replay, Integer responseStatus) {
    }

    private final ModelRepository repository;
    private final IdempotencyService idempotencyService;
    private final AuditWriter audit;
    private final ObjectMapper objectMapper;
    private final ModelGatePolicy gatePolicy;

    public ModelService(ModelRepository repository, IdempotencyService idempotencyService,
            AuditWriter audit, ObjectMapper objectMapper, ModelGatePolicy gatePolicy) {
        this.repository = repository;
        this.idempotencyService = idempotencyService;
        this.audit = audit;
        this.objectMapper = objectMapper;
        this.gatePolicy = gatePolicy;
    }

    public Map<String, Object> list() {
        List<Map<String, Object>> items = repository.all().stream().map(this::view).toList();
        return Map.of("items", items);
    }

    @Transactional
    public Activation activate(String modelVersion, Boolean confirm, String reason, String operator,
            String idempotencyKey) {
        requireIdempotencyKey(idempotencyKey);
        if (!Boolean.TRUE.equals(confirm)) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "CONFIRMATION_REQUIRED",
                    "切换模型需要二次确认");
        }
        String normalizedReason = requireReason(reason);
        IdempotencyService.Replay replay = idempotencyService.claimClientKey(
                idempotencyKey, operator, ACTIVATE_OP, modelVersion, normalizedReason, "true")
                .orElse(null);
        if (replay != null) {
            if (!ACTIVATE_OP.equals(replay.operation())
                    || !idempotencyKey.equals(replay.businessKey())
                    || !modelVersion.equals(replay.version())) {
                throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                        "Idempotency-Key 已用于其他模型操作");
            }
            if (replay.responseStatus() == null || replay.responseBody() == null) {
                throw new ProblemException(HttpStatus.CONFLICT, "IDEMPOTENCY_RESULT_UNAVAILABLE",
                        "该幂等键对应的首次响应不可恢复");
            }
            return new Activation(parse(replay.responseBody()), true, replay.responseStatus());
        }
        ModelRepository.Row target = repository.find(modelVersion)
                .orElseThrow(() -> new ProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND",
                        "模型版本不存在：" + modelVersion));
        idempotencyService.recordClientKey(idempotencyKey, idempotencyKey, ACTIVATE_OP,
                modelVersion, "model:" + modelVersion);
        Map<String, Object> body;
        if ("ACTIVE".equals(target.status())) {
            body = activationView(target);
        } else {
            requireGates(target);
            repository.deactivateActive(target.family());
            if (repository.activate(modelVersion) == 0) {
                throw new ProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND",
                        "模型版本不存在：" + modelVersion);
            }
            audit.record(operator, "ACTIVATE_MODEL", "MODEL_VERSION", modelVersion,
                    normalizedReason, Map.of("family", target.family(),
                            "previous_status", target.status()));
            body = activationView(repository.find(modelVersion).orElseThrow());
        }
        idempotencyService.saveResponse(idempotencyKey, 200,
                objectMapper.writeValueAsString(body));
        return new Activation(body, false, 200);
    }

    public Map<String, Object> activeByFamily(String family) {
        return repository.active(family).map(this::view).orElse(null);
    }

    private Map<String, Object> activationView(ModelRepository.Row row) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model_version", row.modelVersion());
        body.put("status", "ACTIVE");
        return body;
    }

    private Map<String, Object> view(ModelRepository.Row row) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model_version", row.modelVersion());
        body.put("family", row.family());
        body.put("status", row.status());
        body.put("trained_on", Map.of("from", row.trainedFrom().toString(),
                "to", row.trainedTo().toString()));
        body.put("metrics", parse(row.metrics()));
        body.put("gates", parse(row.gates()));
        body.put("release_eligible", gatePolicy.publishable(row));
        return body;
    }

    private void requireGates(ModelRepository.Row row) {
        Map<String, Object> gates = parse(row.gates());
        if (Boolean.TRUE.equals(parse(row.metrics()).get("baseline"))) {
            // Persistence rows stay selectable for version-switch acceptance. Scoring and
            // query paths check ModelGatePolicy again and degrade when gates fail.
            return;
        }
        if (!gatePolicy.publishable(row)) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "模型发布闸门未通过或不完整",
                    Map.of("errors", List.of(Map.of("field", "gates",
                            "message", "该模型族缺少必填闸门或存在 FAIL"))));
        }
    }

    private Map<String, Object> parse(String json) {
        @SuppressWarnings("unchecked")
        Map<String, Object> value = (Map<String, Object>) objectMapper.readValue(json, Map.class);
        return value;
    }

    private static String requireReason(String reason) {
        if (reason == null || reason.trim().isEmpty()) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "切换理由不能为空",
                    Map.of("errors", List.of(Map.of("field", "reason",
                            "message", "理由不能为纯空白"))));
        }
        return reason.trim();
    }

    private static void requireIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "缺少 Idempotency-Key 请求头",
                    Map.of("errors", List.of(Map.of("field", "Idempotency-Key",
                            "message", "切换模型必须携带幂等键"))));
        }
        try {
            UUID.fromString(idempotencyKey);
        } catch (IllegalArgumentException exception) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "Idempotency-Key 必须是 UUID",
                    Map.of("errors", List.of(Map.of("field", "Idempotency-Key",
                            "message", "格式应为 UUID"))));
        }
    }
}

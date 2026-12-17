package com.seatwise.ops;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.seatwise.common.Auth;
import com.seatwise.common.ProblemException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** UC-15 operational flags. Only feature_flag is mutable here. */
@RestController
@RequestMapping("/api/v1/admin/flags")
public class FeatureFlagController {

    public record PatchRequest(
            @JsonProperty("feature_flag") Map<String, Object> featureFlag,
            @JsonProperty("reason") String reason,
            @JsonProperty("policy_version") Integer policyVersion,
            @JsonProperty("model_version") String modelVersion) {
    }

    private final FeatureFlagService service;

    public FeatureFlagController(FeatureFlagService service) {
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> get(HttpServletRequest request) {
        Auth.requireAdminOrOperator(request);
        FeatureFlagService.Snapshot snapshot = service.snapshot();
        return ResponseEntity.ok()
                .eTag("v" + snapshot.version())
                .body(service.view(snapshot));
    }

    @PatchMapping
    public ResponseEntity<Map<String, Object>> patch(
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody PatchRequest body, HttpServletRequest request) {
        Auth.CurrentUser user = Auth.requireRole(request, Auth.Role.OPERATOR);
        if (body == null || body.policyVersion() != null || body.modelVersion() != null) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "此接口只允许修改 feature_flag；政策与模型指针使用各自切换入口");
        }
        FeatureFlagService.Snapshot updated = service.update(
                body.featureFlag(), body.reason(), user.id(), parseIfMatch(ifMatch));
        return ResponseEntity.ok()
                .eTag("v" + updated.version())
                .body(service.view(updated));
    }

    private static Long parseIfMatch(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim();
        if (normalized.startsWith("W/")) {
            normalized = normalized.substring(2);
        }
        if (normalized.startsWith("\"") && normalized.endsWith("\"")
                && normalized.length() >= 2) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        if (normalized.startsWith("v")) {
            normalized = normalized.substring(1);
        }
        try {
            return Long.parseLong(normalized);
        } catch (NumberFormatException exception) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "If-Match 必须是开关版本号");
        }
    }
}

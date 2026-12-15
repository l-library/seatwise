package com.seatwise.prediction;

import com.seatwise.common.Auth;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** UC-15：运维查看模型版本并按族切换生效指针。 */
@RestController
@RequestMapping("/api/v1/admin/models")
public class AdminModelController {

    public record ActivateRequest(String reason, Boolean confirm) {
    }

    private final ModelService service;

    public AdminModelController(ModelService service) {
        this.service = service;
    }

    @GetMapping
    public Map<String, Object> list(HttpServletRequest request) {
        Auth.requireAdminOrOperator(request);
        return service.list();
    }

    @PostMapping("/{modelVersion}/activate")
    public ResponseEntity<Map<String, Object>> activate(@PathVariable String modelVersion,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody ActivateRequest body, HttpServletRequest request) {
        Auth.CurrentUser user = Auth.requireRole(request, Auth.Role.OPERATOR);
        ModelService.Activation activation = service.activate(
                modelVersion, body.confirm(), body.reason(), user.id(), idempotencyKey);
        ResponseEntity.BodyBuilder builder = ResponseEntity.ok();
        if (activation.replay()) {
            builder.header("Idempotent-Replay", "true");
        }
        return builder.body(activation.body());
    }
}

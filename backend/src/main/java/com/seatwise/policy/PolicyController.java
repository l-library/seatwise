package com.seatwise.policy;

import com.seatwise.common.Auth;
import com.seatwise.common.PageResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** UC-12：政策查看、草稿保存与生效（回滚 = 再生效旧版本）。 */
@RestController
@RequestMapping("/api/v1/policies")
public class PolicyController {

    public record DraftRequest(Map<String, Object> params, String reason) {
    }

    public record ActivateRequest(String reason, Boolean confirm) {
    }

    private final PolicyService service;

    public PolicyController(PolicyService service) {
        this.service = service;
    }

    @GetMapping("/current")
    public Map<String, Object> current(HttpServletRequest request) {
        return service.current(Auth.require(request));
    }

    @GetMapping
    public PageResponse<Map<String, Object>> list(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            HttpServletRequest request) {
        Auth.requireAdminOrOperator(request);
        return service.list(page, size);
    }

    @GetMapping("/{version}")
    public Map<String, Object> get(@PathVariable int version, HttpServletRequest request) {
        return service.get(version, Auth.requireAdminOrOperator(request));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(@RequestBody DraftRequest body, HttpServletRequest request) {
        Auth.CurrentUser user = Auth.requireRole(request, Auth.Role.ADMIN);
        return service.createDraft(body.params(), body.reason(), user.id());
    }

    @PostMapping("/{version}/activate")
    public ResponseEntity<Map<String, Object>> activate(@PathVariable int version,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody ActivateRequest body, HttpServletRequest request) {
        Auth.CurrentUser user = Auth.requireRole(request, Auth.Role.ADMIN);
        PolicyService.Activation activation = service.activate(
                version, body.confirm(), body.reason(), user.id(), idempotencyKey);
        ResponseEntity.BodyBuilder builder = ResponseEntity.ok();
        if (activation.replay()) {
            builder.header("Idempotent-Replay", "true");
        }
        return builder.body(activation.body());
    }
}

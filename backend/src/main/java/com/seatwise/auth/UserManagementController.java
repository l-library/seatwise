package com.seatwise.auth;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.seatwise.common.Auth;
import com.seatwise.common.ProblemException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 管理端用户列表、学生账号创建与启停。 */
@RestController
@RequestMapping("/api/v1/admin/users")
public class UserManagementController {

    public record CreateRequest(String username,
            @JsonProperty("display_name") String displayName, String password) {
    }

    public record EnabledRequest(Boolean enabled, String reason) {
    }

    private final UserManagementService service;

    public UserManagementController(UserManagementService service) {
        this.service = service;
    }

    @GetMapping
    public UserManagementService.UserPage list(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size, HttpServletRequest request) {
        Auth.requireRole(request, Auth.Role.ADMIN);
        return service.list(page, size);
    }

    @PostMapping
    public ResponseEntity<UserRepository.User> create(@RequestBody CreateRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            HttpServletRequest request) {
        Auth.CurrentUser actor = Auth.requireRole(request, Auth.Role.ADMIN);
        requireBody(body);
        return service.create(body.username(), body.displayName(), body.password(), actor.id(), key);
    }

    @PatchMapping("/{userId}")
    public ResponseEntity<UserRepository.User> setEnabled(@PathVariable String userId,
            @RequestBody EnabledRequest body,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            HttpServletRequest request) {
        Auth.CurrentUser actor = Auth.requireRole(request, Auth.Role.ADMIN);
        requireBody(body);
        return service.setEnabled(userId, body.enabled(), body.reason(), actor.id(), key);
    }

    private static void requireBody(Object body) {
        if (body == null) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "请求体不能为空");
        }
    }
}

package com.seatwise.auth;

import com.seatwise.audit.AuditWriter;
import com.seatwise.common.IdempotencyService;
import com.seatwise.common.ProblemException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/** 管理员创建学生账号及启停账号，不改动预约、候补或信用。 */
@Service
public class UserManagementService {

    public record UserPage(List<UserRepository.User> items, int page, int size, long total) {
    }

    private final UserRepository users;
    private final IdempotencyService idempotency;
    private final AuditWriter audit;
    private final ObjectMapper mapper;

    public UserManagementService(UserRepository users, IdempotencyService idempotency,
            AuditWriter audit, ObjectMapper mapper) {
        this.users = users;
        this.idempotency = idempotency;
        this.audit = audit;
        this.mapper = mapper;
    }

    public UserPage list(int page, int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw validation("页码须为非负整数，每页条数须为 1–100");
        }
        return new UserPage(users.list(page, size), page, size, users.count());
    }

    @Transactional
    public ResponseEntity<UserRepository.User> create(
            String username, String displayName, String password, String actor, String key) {
        requireKey(key);
        String name = requiredText(username, "账号", 64);
        if (!name.matches("[A-Za-z0-9_.-]+")) {
            throw validation("账号只能包含字母、数字、点、下划线或连字符");
        }
        name = name.toLowerCase(Locale.ROOT);
        String display = requiredText(displayName, "展示名", 100);
        if (password == null || password.isBlank() || password.length() < 12 || password.length() > 200) {
            throw validation("初始密码须为 12–200 字符，不能全为空白");
        }
        String op = "CREATE_USER";
        IdempotencyService.Replay replay = idempotency.claimClientKey(
                key, actor, op, "users", name, display).orElse(null);
        if (replay != null) {
            // Verify against the salted password hash, never persist a fast password fingerprint.
            if (!users.passwordMatches(replay.resultRef(), password)) {
                throw validation("同一 Idempotency-Key 的请求内容与首次请求不一致");
            }
            return replay(replay, op);
        }
        String id = "us_" + UUID.randomUUID().toString().replace("-", "");
        try {
            users.create(id, name, display, PasswordHasher.hash(password));
        } catch (DuplicateKeyException exception) {
            throw validation("该账号已存在，请使用其他账号");
        }
        UserRepository.User created = users.lock(id).orElseThrow();
        audit.record(actor, op, "USER", id, null,
                Map.of("username", name, "display_name", display, "role", "STUDENT"));
        return save(key, op, created, 201);
    }

    @Transactional
    public ResponseEntity<UserRepository.User> setEnabled(
            String id, Boolean enabled, String reason, String actor, String key) {
        requireKey(key);
        if (id == null || id.isBlank() || id.length() > 64 || enabled == null) {
            throw validation("用户 ID 与启停状态必填");
        }
        String safeReason = requiredText(reason, "操作理由", 500);
        String op = "SET_USER_ENABLED";
        IdempotencyService.Replay replay = idempotency.claimClientKey(
                key, actor, op, id, enabled.toString(), safeReason).orElse(null);
        if (replay != null) {
            return replay(replay, op);
        }
        // Serialize all administrator changes in a fixed order to preserve the last enabled admin.
        List<UserRepository.User> admins = users.lockAdmins();
        if (admins.stream().noneMatch(user -> user.id().equals(actor) && user.enabled())) {
            throw new ProblemException(HttpStatus.FORBIDDEN, "FORBIDDEN", "当前管理员账号不可用");
        }
        UserRepository.User current = users.lock(id).orElseThrow(() ->
                new ProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND", "用户不存在"));
        if (!enabled && (id.equals(actor) || current.role() == com.seatwise.common.Auth.Role.ADMIN
                && admins.stream().filter(UserRepository.User::enabled).count() <= 1)) {
            throw validation("不能停用自己或最后一个启用的管理员");
        }
        if (current.enabled() != enabled) {
            users.setEnabled(id, enabled);
            audit.record(actor, op, "USER", id, safeReason,
                    Map.of("before", current.enabled(), "after", enabled));
        }
        return save(key, op, users.lock(id).orElseThrow(), 200);
    }

    private ResponseEntity<UserRepository.User> save(
            String key, String op, UserRepository.User user, int status) {
        idempotency.recordClientKey(key, user.id(), op, key.replace("-", ""), user.id());
        idempotency.saveResponse(key, status, mapper.writeValueAsString(user));
        return ResponseEntity.status(status).body(user);
    }

    private ResponseEntity<UserRepository.User> replay(IdempotencyService.Replay replay, String op) {
        if (replay.legacyResponse() || !op.equals(replay.operation())) {
            throw validation("Idempotency-Key 已用于其他操作");
        }
        return ResponseEntity.status(replay.responseStatus()).header("Idempotent-Replay", "true")
                .body(mapper.readValue(replay.responseBody(), UserRepository.User.class));
    }

    private static void requireKey(String key) {
        try {
            if (key == null || !UUID.fromString(key).toString().equalsIgnoreCase(key)
                    || UUID.fromString(key).version() != 7) {
                throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException exception) {
            throw validation("Idempotency-Key 必须为 UUID v7");
        }
    }

    private static String requiredText(String value, String label, int max) {
        if (value == null || value.isBlank() || value.strip().length() > max) {
            throw validation(label + "须为 1–" + max + " 字符");
        }
        return value.strip();
    }

    private static ProblemException validation(String message) {
        return new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", message);
    }
}

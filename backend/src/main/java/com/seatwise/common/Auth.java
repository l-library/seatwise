package com.seatwise.common;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;

/**
 * 演示环境的临时身份解析：{@code Authorization: Bearer <ROLE>:<userId>}。
 * 统一认证接入后（UC-16）替换为真正的令牌校验；契约里的 401/403 语义保持不变。
 */
public final class Auth {

    public enum Role {
        STUDENT,
        ADMIN,
        OPERATOR
    }

    public record CurrentUser(String id, Role role) {
    }

    private Auth() {
    }

    public static CurrentUser require(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            throw new ProblemException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "缺少访问令牌");
        }
        String token = header.substring("Bearer ".length()).trim();
        int colon = token.indexOf(':');
        if (colon <= 0 || colon == token.length() - 1) {
            throw new ProblemException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "令牌格式无效");
        }
        Role role;
        try {
            role = Role.valueOf(token.substring(0, colon));
        } catch (IllegalArgumentException ex) {
            throw new ProblemException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "令牌角色无效");
        }
        return new CurrentUser(token.substring(colon + 1), role);
    }

    public static CurrentUser requireRole(HttpServletRequest request, Role expected) {
        CurrentUser user = require(request);
        if (user.role() != expected) {
            throw new ProblemException(HttpStatus.FORBIDDEN, "FORBIDDEN", "当前角色无权访问该资源");
        }
        return user;
    }

    public static CurrentUser requireAdminOrOperator(HttpServletRequest request) {
        CurrentUser user = require(request);
        if (user.role() != Role.ADMIN && user.role() != Role.OPERATOR) {
            throw new ProblemException(HttpStatus.FORBIDDEN, "FORBIDDEN", "当前角色无权访问该资源");
        }
        return user;
    }
}

package com.seatwise.common;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;

/**
 * 请求级身份解析。生产只接受 {@link com.seatwise.auth.AuthSessionFilter} 校验过的服务端会话；
 * 测试 profile 可显式开启旧的 {@code Bearer <ROLE>:<userId>} 兼容格式。
 */
public final class Auth {

    public static final String CURRENT_USER_ATTRIBUTE = Auth.class.getName() + ".currentUser";
    public static final String LEGACY_ENABLED_ATTRIBUTE = Auth.class.getName() + ".legacyEnabled";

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
        Object authenticated = request.getAttribute(CURRENT_USER_ATTRIBUTE);
        if (authenticated instanceof CurrentUser currentUser) {
            return currentUser;
        }
        if (!Boolean.TRUE.equals(request.getAttribute(LEGACY_ENABLED_ATTRIBUTE))) {
            throw new ProblemException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "令牌无效或已过期");
        }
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

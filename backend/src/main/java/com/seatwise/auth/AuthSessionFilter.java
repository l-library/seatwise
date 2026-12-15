package com.seatwise.auth;

import com.seatwise.common.Auth;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** 把有效 Bearer 令牌解析为请求级身份；不依赖线程本地状态，静态 Auth.require 继续可用。 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class AuthSessionFilter extends OncePerRequestFilter {

    private final AuthService authService;
    private final boolean legacyTokensEnabled;

    public AuthSessionFilter(
            AuthService authService,
            @Value("${seatwise.auth.legacy-token-enabled:false}") boolean legacyTokensEnabled) {
        this.authService = authService;
        this.legacyTokensEnabled = legacyTokensEnabled;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        request.setAttribute(Auth.LEGACY_ENABLED_ATTRIBUTE, legacyTokensEnabled);
        String token = bearerToken(request);
        if (token != null && !(legacyTokensEnabled && token.indexOf(':') > 0)) {
            authService.findSession(token).ifPresent(user ->
                    request.setAttribute(Auth.CURRENT_USER_ATTRIBUTE, user));
        }
        filterChain.doFilter(request, response);
    }

    private static String bearerToken(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            return null;
        }
        return header.substring("Bearer ".length()).trim();
    }
}

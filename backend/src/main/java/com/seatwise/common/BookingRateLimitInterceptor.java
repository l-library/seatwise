package com.seatwise.common;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 在参数解析、body 读取与任何业务写之前，对预约与签到执行 7.2.2 双维度限流。
 *
 * <p>来源地址只取 socket 的 {@code getRemoteAddr()}：仓库目前没有可信代理支持，部署是直连假设。
 * 若置于反向代理之后，所有用户会共享代理 socket IP 的桶；可信代理链需在部署前另行实现并验证
 * （当前未实现/未验证），届时才能读取并校验转发头。
 *
 * <p>未认证请求没有可信 userId，只按 IP 计数：前 10 次返回原有 401，第 11 次起 429。
 * 有效 token 先取得身份，再统一对 user+IP 两桶原子计数；角色 403 由 controller 判定时两桶已计数。
 * 异常交回统一 {@link ApiExceptionHandler} 输出 problem+json。
 */
@Component
public class BookingRateLimitInterceptor implements HandlerInterceptor {

    private final RateLimitService rateLimitService;

    public BookingRateLimitInterceptor(RateLimitService rateLimitService) {
        this.rateLimitService = rateLimitService;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!"POST".equals(request.getMethod())) {
            return true;
        }
        Auth.CurrentUser user;
        try {
            user = Auth.require(request);
        } catch (ProblemException authFailure) {
            RateLimitService.Decision anonymous = rateLimitService.consume(null, request.getRemoteAddr());
            if (anonymous.allowed()) {
                throw authFailure;
            }
            throw rateLimited(anonymous);
        }
        RateLimitService.Decision decision = rateLimitService.consume(user.id(), request.getRemoteAddr());
        if (!decision.allowed()) {
            throw rateLimited(decision);
        }
        return true;
    }

    private static ProblemException rateLimited(RateLimitService.Decision decision) {
        return new ProblemException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
                "请求过于频繁，请稍后再试",
                Map.of("retry_after_seconds", decision.retryAfterSeconds()));
    }
}

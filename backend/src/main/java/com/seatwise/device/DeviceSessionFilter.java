package com.seatwise.device;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** 解析 X-Device-Token 为设备请求属性；不会设置用户身份，用户端点仍只认 Authorization。 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 19)
public class DeviceSessionFilter extends OncePerRequestFilter {

    private final DeviceService deviceService;

    public DeviceSessionFilter(DeviceService deviceService) {
        this.deviceService = deviceService;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String token = request.getHeader(DeviceAuth.DEVICE_TOKEN_HEADER);
        if (token != null && !token.isBlank()) {
            deviceService.findSession(token.trim()).ifPresent(device ->
                    request.setAttribute(DeviceAuth.CURRENT_DEVICE_ATTRIBUTE, device));
        }
        filterChain.doFilter(request, response);
    }
}

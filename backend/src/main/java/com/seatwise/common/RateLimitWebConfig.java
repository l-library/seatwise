package com.seatwise.common;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** 只给 7.2.2 覆盖的两个 POST 端点挂限流拦截器；GET /bookings 等读接口不受影响。 */
@Configuration
public class RateLimitWebConfig implements WebMvcConfigurer {

    private final BookingRateLimitInterceptor interceptor;

    public RateLimitWebConfig(BookingRateLimitInterceptor interceptor) {
        this.interceptor = interceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(interceptor)
                .addPathPatterns("/api/v1/bookings", "/api/v1/bookings/*/check-in");
    }
}

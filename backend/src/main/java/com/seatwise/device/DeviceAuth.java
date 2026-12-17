package com.seatwise.device;

import com.seatwise.common.ProblemException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;

/** 签到设备请求级身份；只认 X-Device-Token，与用户 Bearer 会话完全隔离。 */
public final class DeviceAuth {

    public static final String DEVICE_TOKEN_HEADER = "X-Device-Token";
    public static final String CURRENT_DEVICE_ATTRIBUTE = DeviceAuth.class.getName() + ".currentDevice";

    public record CurrentDevice(String id, String deviceCode, String zoneId, String zoneName) {
    }

    private DeviceAuth() {
    }

    public static CurrentDevice require(HttpServletRequest request) {
        rejectUserSession(request);
        Object current = request.getAttribute(CURRENT_DEVICE_ATTRIBUTE);
        if (current instanceof CurrentDevice device) {
            return device;
        }
        throw new ProblemException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED",
                "设备认证失败，请重新登录");
    }

    /** 用户会话（Bearer）不得登录设备、登出设备或签发设备二维码。 */
    public static void rejectUserSession(HttpServletRequest request) {
        String authorization = request.getHeader("Authorization");
        if (authorization != null && !authorization.isBlank()) {
            throw new ProblemException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED",
                    "设备接口不接受用户登录态");
        }
    }
}

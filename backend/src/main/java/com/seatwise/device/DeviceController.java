package com.seatwise.device;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.seatwise.common.ProblemException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** 签到设备终端接口：设备登录、登出与绑定区域的短时二维码签发。 */
@RestController
@RequestMapping("/api/v1/device")
public class DeviceController {

    public record LoginRequest(
            @JsonProperty("device_code") String deviceCode,
            String secret) {
    }

    private final DeviceService service;

    public DeviceController(DeviceService service) {
        this.service = service;
    }

    @PostMapping("/auth/login")
    public DeviceService.SessionView login(
            @RequestBody(required = false) LoginRequest body,
            HttpServletRequest request) {
        DeviceAuth.rejectUserSession(request);
        if (body == null) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "请求体不能为空");
        }
        return service.login(body.deviceCode(), body.secret(), request.getRemoteAddr());
    }

    @PostMapping("/auth/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(HttpServletRequest request) {
        DeviceAuth.CurrentDevice device = DeviceAuth.require(request);
        service.logout(request.getHeader(DeviceAuth.DEVICE_TOKEN_HEADER), device);
    }

    @PostMapping("/qr-token")
    public DeviceService.QrTokenView issueQrToken(HttpServletRequest request) {
        DeviceAuth.CurrentDevice device = DeviceAuth.require(request);
        return service.issueQrToken(device);
    }
}

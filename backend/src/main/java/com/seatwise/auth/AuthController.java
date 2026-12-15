package com.seatwise.auth;

import com.seatwise.common.Auth;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** UC-16：登录、登出与当前身份。 */
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    public record LoginRequest(String username, String password) {
    }

    private final AuthService service;

    public AuthController(AuthService service) {
        this.service = service;
    }

    @PostMapping("/login")
    public AuthService.SessionView login(@RequestBody LoginRequest body,
            HttpServletRequest request) {
        if (body == null) {
            throw new com.seatwise.common.ProblemException(HttpStatus.BAD_REQUEST,
                    "VALIDATION_FAILED", "请求体不能为空");
        }
        return service.login(body.username(), body.password(), request.getRemoteAddr());
    }

    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(HttpServletRequest request) {
        Auth.CurrentUser user = Auth.require(request);
        String header = request.getHeader("Authorization");
        service.logout(header.substring("Bearer ".length()).trim(), user);
    }

    @GetMapping("/me")
    public AuthService.MeView me(HttpServletRequest request) {
        return service.me(Auth.require(request));
    }
}

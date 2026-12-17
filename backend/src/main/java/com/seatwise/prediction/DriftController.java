package com.seatwise.prediction;

import com.seatwise.common.Auth;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Operational drift and external-port health endpoint (SRS 7.3.6). */
@RestController
@RequestMapping("/api/v1/admin/drift")
public class DriftController {

    private final DriftService service;

    public DriftController(DriftService service) {
        this.service = service;
    }

    @GetMapping
    public Map<String, Object> get(HttpServletRequest request) {
        Auth.requireRole(request, Auth.Role.OPERATOR);
        return service.report();
    }
}

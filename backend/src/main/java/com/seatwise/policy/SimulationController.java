package com.seatwise.policy;

import com.seatwise.common.Auth;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** UC-14 policy simulation and available history. */
@RestController
@RequestMapping("/api/v1/admin/simulations")
public class SimulationController {

    private final SimulationService service;

    public SimulationController(SimulationService service) {
        this.service = service;
    }

    @GetMapping("/window")
    public Map<String, Object> historyWindow(HttpServletRequest request) {
        Auth.requireRole(request, Auth.Role.ADMIN);
        return service.historyWindow();
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(
            @RequestBody SimulationService.CreateRequest body,
            HttpServletRequest request) {
        Auth.CurrentUser user = Auth.requireRole(request, Auth.Role.ADMIN);
        SimulationService.Accepted accepted = service.create(body, user.id());
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .header("Location", "/api/v1/admin/simulations/" + accepted.simulationId())
                .body(Map.of(
                        "simulation_id", accepted.simulationId(),
                        "status", accepted.status(),
                        "poll_after_seconds", accepted.pollAfterSeconds()));
    }

    @GetMapping("/{simulationId}")
    public Map<String, Object> get(@PathVariable String simulationId,
            HttpServletRequest request) {
        Auth.requireRole(request, Auth.Role.ADMIN);
        return service.get(simulationId);
    }
}

package com.seatwise.prediction;

import com.seatwise.common.Auth;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** UC-01 / UC-09: six-field probabilities, alternatives and D1 occupancy timeline. */
@RestController
@RequestMapping("/api/v1/zones")
public class PredictionController {

    private final PredictionQueryService service;

    public PredictionController(PredictionQueryService service) {
        this.service = service;
    }

    @GetMapping("/{zoneId}/find-seat-probability")
    public Map<String, Object> findSeat(@PathVariable String zoneId,
            @RequestParam("slot_start") String slotStart,
            @RequestParam("duration_minutes") int durationMinutes,
            HttpServletRequest request) {
        Auth.require(request);
        return service.findSeat(zoneId, slotStart, durationMinutes);
    }

    @GetMapping("/{zoneId}/alternatives")
    public Map<String, Object> alternatives(@PathVariable String zoneId,
            @RequestParam("slot_start") String slotStart,
            @RequestParam("duration_minutes") int durationMinutes,
            @RequestParam(defaultValue = "3") int limit,
            HttpServletRequest request) {
        Auth.require(request);
        return service.alternatives(zoneId, slotStart, durationMinutes, limit);
    }

    @GetMapping("/{zoneId}/occupancy-timeline")
    public Map<String, Object> timeline(@PathVariable String zoneId,
            @RequestParam String from, @RequestParam String to,
            HttpServletRequest request) {
        Auth.require(request);
        return service.timeline(zoneId, from, to);
    }
}

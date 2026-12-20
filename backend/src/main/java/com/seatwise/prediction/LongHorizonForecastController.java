package com.seatwise.prediction;

import com.seatwise.common.Auth;
import com.seatwise.common.ProblemException;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Long-horizon v1 forecast: B3 7-day ratio × recorded 28-day presence baseline × D2 mapping. */
@RestController
@RequestMapping("/api/v1/zones")
public class LongHorizonForecastController {

    private final LongHorizonForecastService service;

    public LongHorizonForecastController(LongHorizonForecastService service) {
        this.service = service;
    }

    @GetMapping("/{zoneId}/long-horizon-forecast")
    public Map<String, Object> forecast(
            @PathVariable String zoneId,
            @RequestParam(required = false) String from,
            @RequestParam(defaultValue = "7") int days,
            @RequestParam(defaultValue = "hour") String granularity,
            HttpServletRequest request) {
        Auth.require(request);
        if (!"hour".equalsIgnoreCase(granularity)) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "granularity 当前只支持 hour");
        }
        return service.forecast(zoneId, date(from), days);
    }

    private static LocalDate date(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value);
        } catch (RuntimeException exception) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "from 必须是 ISO 日期");
        }
    }
}

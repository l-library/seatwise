package com.seatwise.policy;

import com.seatwise.common.Auth;
import com.seatwise.common.ProblemException;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** C1 advisory quota recommendation. It never changes policy or quota. */
@RestController
@RequestMapping("/api/v1/admin/quota-advice")
public class QuotaAdviceController {

    private final QuotaAdviceService service;

    public QuotaAdviceController(QuotaAdviceService service) {
        this.service = service;
    }

    @GetMapping
    public Map<String, Object> advice(
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            HttpServletRequest request) {
        Auth.requireAdminOrOperator(request);
        return service.advice(date(from), date(to));
    }

    private static LocalDate date(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value);
        } catch (RuntimeException exception) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED",
                    "日期必须是 ISO 日期");
        }
    }
}

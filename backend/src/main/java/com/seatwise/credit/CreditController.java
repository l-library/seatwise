package com.seatwise.credit;

import com.seatwise.common.Auth;
import com.seatwise.common.PageResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** UC-07：信用账户、账本与规则（只读，没有写入口）。 */
@RestController
@RequestMapping("/api/v1/credit")
public class CreditController {

    private final CreditService service;

    public CreditController(CreditService service) {
        this.service = service;
    }

    @GetMapping("/account")
    public CreditAccount account(HttpServletRequest request) {
        return service.account(Auth.require(request).id());
    }

    @GetMapping("/ledger")
    public PageResponse<LedgerEntry> ledger(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            HttpServletRequest request) {
        return service.ledger(Auth.require(request).id(), page, size);
    }

    @GetMapping("/rules")
    public Map<String, Object> rules(HttpServletRequest request) {
        Auth.require(request);
        return service.rules();
    }
}

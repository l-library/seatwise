package com.seatwise.credit;

import com.seatwise.common.Auth;
import com.seatwise.common.PageResponse;
import com.seatwise.common.PublicIds;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** UC-13：管理员处理申诉工单。 */
@RestController
@RequestMapping("/api/v1/admin/appeals")
public class AdminAppealController {

    private final AppealService service;

    public AdminAppealController(AppealService service) {
        this.service = service;
    }

    @GetMapping
    public PageResponse<Appeal> list(
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            HttpServletRequest request) {
        Auth.requireRole(request, Auth.Role.ADMIN);
        return service.listForAdmin(status, page, size);
    }

    @PostMapping("/{appealId}/decision")
    public Appeal decide(@PathVariable String appealId,
            @RequestBody AppealService.DecideAppealCommand body, HttpServletRequest request) {
        Auth.CurrentUser admin = Auth.requireRole(request, Auth.Role.ADMIN);
        return service.decide(admin.id(), PublicIds.parseAppeal(appealId), body);
    }
}

package com.seatwise.credit;

import com.seatwise.common.Auth;
import com.seatwise.common.PageResponse;
import com.seatwise.common.PublicIds;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** UC-07：学生提交与查看申诉。 */
@RestController
@RequestMapping("/api/v1/appeals")
public class AppealController {

    private final AppealService service;

    public AppealController(AppealService service) {
        this.service = service;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Appeal create(@RequestBody AppealService.CreateAppealCommand body,
            HttpServletRequest request) {
        Auth.CurrentUser user = Auth.requireRole(request, Auth.Role.STUDENT);
        return service.create(user.id(), body);
    }

    @GetMapping
    public PageResponse<Appeal> list(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            HttpServletRequest request) {
        return service.listForUser(Auth.requireRole(request, Auth.Role.STUDENT).id(), page, size);
    }

    @GetMapping("/{appealId}")
    public Appeal get(@PathVariable String appealId, HttpServletRequest request) {
        Auth.CurrentUser user = Auth.require(request);
        if (user.role() == Auth.Role.ADMIN) {
            return service.getForAdmin(PublicIds.parseAppeal(appealId));
        }
        return service.getForUser(Auth.requireRole(request, Auth.Role.STUDENT).id(),
                PublicIds.parseAppeal(appealId));
    }
}

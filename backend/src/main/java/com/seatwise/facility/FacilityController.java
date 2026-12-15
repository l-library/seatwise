package com.seatwise.facility;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.seatwise.common.Auth;
import com.seatwise.common.ProblemException;
import jakarta.servlet.http.HttpServletRequest;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** UC-10：管理端维护区域、座位和临时闭馆。 */
@RestController
@RequestMapping("/api/v1/admin")
public class FacilityController {

    public record ZoneCreateRequest(
            String name,
            Integer capacity,
            @JsonProperty("open_from") String openFrom,
            @JsonProperty("open_to") String openTo,
            String reason) {
    }

    public record ZonePatchRequest(
            String name,
            Integer capacity,
            @JsonProperty("open_from") String openFrom,
            @JsonProperty("open_to") String openTo,
            String status,
            String reason) {
    }

    public record SeatList(List<FacilityService.ManagedSeatView> items) {
    }

    public record SeatPatchRequest(String status, String reason) {
    }

    public record ClosureRequest(
            OffsetDateTime from, OffsetDateTime to, String reason) {
    }

    private final FacilityService service;

    public FacilityController(FacilityService service) {
        this.service = service;
    }

    @PostMapping("/zones")
    public org.springframework.http.ResponseEntity<FacilityService.ZoneView> createZone(
            @RequestBody ZoneCreateRequest body, HttpServletRequest request) {
        Auth.CurrentUser user = Auth.requireRole(request, Auth.Role.ADMIN);
        if (body == null) {
            throw validation("请求体不能为空");
        }
        FacilityService.ZoneView zone = service.createZone(
                body.name(), body.capacity(), body.openFrom(), body.openTo(), body.reason(), user.id());
        return org.springframework.http.ResponseEntity.status(HttpStatus.CREATED).body(zone);
    }

    @PatchMapping("/zones/{zoneId}")
    public FacilityService.ZoneView updateZone(
            @PathVariable String zoneId,
            @RequestBody ZonePatchRequest body,
            HttpServletRequest request) {
        Auth.CurrentUser user = Auth.requireRole(request, Auth.Role.ADMIN);
        if (body == null) {
            throw validation("请求体不能为空");
        }
        return service.updateZone(zoneId, body.name(), body.capacity(), body.openFrom(),
                body.openTo(), body.status(), body.reason(), user.id());
    }

    @GetMapping("/zones/{zoneId}/seats")
    public SeatList listSeats(@PathVariable String zoneId, HttpServletRequest request) {
        Auth.requireRole(request, Auth.Role.ADMIN);
        return new SeatList(service.listSeats(zoneId));
    }

    @PatchMapping("/seats/{seatId}")
    public FacilityService.ManagedSeatView updateSeat(
            @PathVariable String seatId,
            @RequestBody SeatPatchRequest body,
            HttpServletRequest request) {
        Auth.CurrentUser user = Auth.requireRole(request, Auth.Role.ADMIN);
        if (body == null) {
            throw validation("请求体不能为空");
        }
        long id = com.seatwise.common.PublicIds.parseSeat(seatId);
        return service.updateSeat(id, body.status(), body.reason(), user.id());
    }

    @PostMapping("/zones/{zoneId}/seats/import")
    public FacilityService.SeatImportView importSeats(
            @PathVariable String zoneId,
            @RequestParam("file") MultipartFile file,
            @RequestParam("reason") String reason,
            HttpServletRequest request) {
        Auth.CurrentUser user = Auth.requireRole(request, Auth.Role.ADMIN);
        return service.importSeats(zoneId, file, reason, user.id());
    }

    @PostMapping("/zones/{zoneId}/closures")
    public org.springframework.http.ResponseEntity<FacilityService.ClosureView> createClosure(
            @PathVariable String zoneId,
            @RequestBody ClosureRequest body,
            HttpServletRequest request) {
        Auth.CurrentUser user = Auth.requireRole(request, Auth.Role.ADMIN);
        if (body == null) {
            throw validation("请求体不能为空");
        }
        FacilityService.ClosureView closure = service.createClosure(
                zoneId, body.from(), body.to(), body.reason(), user.id());
        return org.springframework.http.ResponseEntity.status(HttpStatus.CREATED).body(closure);
    }

    private static ProblemException validation(String message) {
        return new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", message);
    }
}

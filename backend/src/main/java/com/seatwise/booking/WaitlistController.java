package com.seatwise.booking;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.seatwise.common.Auth;
import com.seatwise.common.PageResponse;
import com.seatwise.common.PublicIds;
import jakarta.servlet.http.HttpServletRequest;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** UC-18 student waitlist operations. */
@RestController
@RequestMapping("/api/v1/waitlist")
public class WaitlistController {

    public record CreateRequest(
            @JsonProperty("zone_id") String zoneId,
            @JsonProperty("slot_start") OffsetDateTime slotStart,
            @JsonProperty("duration_minutes") int durationMinutes) {
    }

    private final WaitlistService service;
    private final BookingResponseWriter responseWriter;

    public WaitlistController(WaitlistService service, BookingResponseWriter responseWriter) {
        this.service = service;
        this.responseWriter = responseWriter;
    }

    @GetMapping
    public PageResponse<Map<String, Object>> list(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            HttpServletRequest request) {
        String userId = Auth.requireRole(request, Auth.Role.STUDENT).id();
        PageResponse<WaitlistService.WaitlistEntry> entries = service.listForUser(userId, page, size);
        return new PageResponse<>(
                entries.items().stream().map(service::toView).map(WaitlistController::view).toList(),
                entries.page(),
                entries.size(),
                entries.total());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> join(
            @RequestBody CreateRequest body,
            HttpServletRequest request) {
        String userId = Auth.requireRole(request, Auth.Role.STUDENT).id();
        if (body.zoneId() == null || body.slotStart() == null) {
            throw BookingController.validation("zone_id and slot_start are required");
        }
        return view(service.toView(service.join(
                userId,
                body.zoneId(),
                body.slotStart(),
                body.durationMinutes())));
    }

    @DeleteMapping("/{entryId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void leave(@PathVariable String entryId, HttpServletRequest request) {
        String userId = Auth.requireRole(request, Auth.Role.STUDENT).id();
        service.leave(PublicIds.parseWaitlist(entryId), userId);
    }

    @PostMapping("/{entryId}/confirm")
    @Transactional
    public ResponseEntity<BookingController.BookingView> confirm(
            @PathVariable String entryId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            HttpServletRequest request) {
        String userId = Auth.requireRole(request, Auth.Role.STUDENT).id();
        BookingEngineService.BookingResult result = service.confirmWithReplay(
                PublicIds.parseWaitlist(entryId),
                userId,
                idempotencyKey);
        return responseWriter.respond(result, HttpStatus.OK, idempotencyKey);
    }

    private static Map<String, Object> view(WaitlistService.MapView entry) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", entry.id());
        view.put("zone", Map.of("id", entry.zoneId(), "name", entry.zoneName()));
        view.put("slot", Map.of("start", entry.slotStart(), "end", entry.slotEnd()));
        view.put("priority", entry.priority());
        view.put("enqueued_at", entry.enqueuedAt());
        view.put("status", entry.status());
        view.put("expires_at", entry.expiresAt());
        return view;
    }
}

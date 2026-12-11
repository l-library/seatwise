package com.seatwise.booking;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.seatwise.common.Auth;
import com.seatwise.common.PageResponse;
import com.seatwise.common.ProblemException;
import com.seatwise.common.PublicIds;
import com.seatwise.common.Times;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** UC-02 through UC-06 booking operations. */
@RestController
@RequestMapping("/api/v1")
public class BookingController {

    public record CreateRequest(
            @JsonProperty("seat_id") String seatId,
            @JsonProperty("slot_start") OffsetDateTime slotStart,
            @JsonProperty("duration_minutes") int durationMinutes) {
    }

    public record CheckInRequest(@JsonProperty("seat_code") String seatCode) {
    }

    public record ForceReleaseRequest(String reason, Boolean confirm) {
    }

    public record ZoneView(String id, String name) {
    }

    public record ZoneListItem(
            String id,
            String name,
            @JsonProperty("open_from") String openFrom,
            @JsonProperty("open_to") String openTo,
            @JsonProperty("seat_total") int seatTotal,
            @JsonProperty("seat_available") int seatAvailable) {
    }

    public record ZoneListView(List<ZoneListItem> items) {
    }

    public record SeatView(String id, String label) {
    }

    public record SeatMapItemView(String id, String label, String status) {
    }

    public record SlotView(String start, String end) {
    }

    public record SeatMapView(ZoneView zone, SlotView slot, double quota, List<SeatMapItemView> seats) {
    }

    public record ActionsView(
            @JsonProperty("can_check_in") boolean canCheckIn,
            @JsonProperty("can_away") boolean canAway,
            @JsonProperty("can_release") boolean canRelease,
            @JsonProperty("can_cancel") boolean canCancel) {
    }

    public record BookingView(
            String id,
            ZoneView zone,
            SeatView seat,
            SlotView slot,
            BookingState state,
            @JsonProperty("settle_reason") SettleReason settleReason,
            @JsonProperty("grace_period_minutes") int gracePeriodMinutes,
            @JsonProperty("check_in_deadline") String checkInDeadline,
            @JsonProperty("policy_version") int policyVersion,
            @JsonProperty("created_at") String createdAt,
            ActionsView actions) {
    }

    private final BookingEngineService service;

    public BookingController(BookingEngineService service) {
        this.service = service;
    }

    @GetMapping("/zones")
    public ZoneListView listZones(
            @RequestParam(required = false) LocalDate date,
            HttpServletRequest request) {
        Auth.require(request);
        List<ZoneListItem> items = service.listZones(date).stream()
                .map(zone -> new ZoneListItem(
                        zone.id(),
                        zone.name(),
                        zone.openFrom(),
                        zone.openTo(),
                        zone.seatTotal(),
                        zone.seatAvailable()))
                .toList();
        return new ZoneListView(items);
    }

    @GetMapping("/zones/{zoneId}/seats")
    public SeatMapView listSeats(
            @PathVariable String zoneId,
            @RequestParam("slot_start") OffsetDateTime slotStart,
            @RequestParam("duration_minutes") int durationMinutes,
            HttpServletRequest request) {
        Auth.require(request);
        BookingEngineService.SeatMap seatMap = service.seatMap(zoneId, slotStart, durationMinutes);
        return new SeatMapView(
                new ZoneView(seatMap.zone().id(), seatMap.zone().name()),
                new SlotView(seatMap.slotStart(), seatMap.slotEnd()),
                seatMap.quota(),
                seatMap.seats().stream()
                        .map(seat -> new SeatMapItemView(seat.id(), seat.label(), seat.status()))
                        .toList());
    }

    @GetMapping("/bookings")
    public PageResponse<BookingView> list(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            HttpServletRequest request) {
        String userId = Auth.requireRole(request, Auth.Role.STUDENT).id();
        PageResponse<BookingEngineService.BookingRecord> bookings = service.listForUser(userId, page, size);
        return new PageResponse<>(
                bookings.items().stream().map(BookingController::view).toList(),
                bookings.page(),
                bookings.size(),
                bookings.total());
    }

    @PostMapping("/bookings")
    @ResponseStatus(HttpStatus.CREATED)
    public BookingView create(
            @RequestBody CreateRequest body,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            HttpServletRequest request) {
        String userId = Auth.requireRole(request, Auth.Role.STUDENT).id();
        if (body.seatId() == null || body.slotStart() == null) {
            throw validation("seat_id and slot_start are required");
        }
        BookingEngineService.BookingRecord booking = service.create(
                userId,
                PublicIds.parseSeat(body.seatId()),
                body.slotStart(),
                body.durationMinutes(),
                idempotencyKey);
        return view(booking);
    }

    @GetMapping("/bookings/{bookingId}")
    public BookingView get(@PathVariable String bookingId, HttpServletRequest request) {
        Auth.CurrentUser user = Auth.require(request);
        long id = PublicIds.parseBooking(bookingId);
        BookingEngineService.BookingRecord booking = user.role() == Auth.Role.ADMIN
                ? service.getBooking(id)
                : service.getForUser(id, user.id());
        return view(booking);
    }

    @PostMapping("/bookings/{bookingId}/check-in")
    public BookingView checkIn(
            @PathVariable String bookingId,
            @RequestBody CheckInRequest body,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            HttpServletRequest request) {
        String userId = Auth.requireRole(request, Auth.Role.STUDENT).id();
        if (body.seatCode() == null || body.seatCode().isBlank()) {
            throw validation("seat_code is required");
        }
        return view(service.checkIn(
                PublicIds.parseBooking(bookingId),
                userId,
                body.seatCode(),
                idempotencyKey));
    }

    @PostMapping("/bookings/{bookingId}/away")
    public BookingView away(
            @PathVariable String bookingId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            HttpServletRequest request) {
        String userId = Auth.requireRole(request, Auth.Role.STUDENT).id();
        return view(service.startAway(PublicIds.parseBooking(bookingId), userId, idempotencyKey));
    }

    @PostMapping("/bookings/{bookingId}/return")
    public BookingView returnToSeat(
            @PathVariable String bookingId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            HttpServletRequest request) {
        String userId = Auth.requireRole(request, Auth.Role.STUDENT).id();
        return view(service.returnFromAway(PublicIds.parseBooking(bookingId), userId, idempotencyKey));
    }

    @PostMapping("/bookings/{bookingId}/release")
    public BookingView release(
            @PathVariable String bookingId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            HttpServletRequest request) {
        String userId = Auth.requireRole(request, Auth.Role.STUDENT).id();
        return view(service.release(PublicIds.parseBooking(bookingId), userId, idempotencyKey));
    }

    @PostMapping("/bookings/{bookingId}/cancel")
    public BookingView cancel(
            @PathVariable String bookingId,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            HttpServletRequest request) {
        String userId = Auth.requireRole(request, Auth.Role.STUDENT).id();
        return view(service.cancel(PublicIds.parseBooking(bookingId), userId, idempotencyKey));
    }

    @PostMapping("/admin/bookings/{bookingId}/force-release")
    public BookingView forceRelease(
            @PathVariable String bookingId,
            @RequestBody ForceReleaseRequest body,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            HttpServletRequest request) {
        Auth.CurrentUser user = Auth.requireRole(request, Auth.Role.ADMIN);
        if (!Boolean.TRUE.equals(body.confirm())) {
            throw new ProblemException(
                    HttpStatus.BAD_REQUEST,
                    "CONFIRMATION_REQUIRED",
                    "强制释放需要二次确认");
        }
        return view(service.forceRelease(
                PublicIds.parseBooking(bookingId),
                user.id(),
                body.reason(),
                idempotencyKey));
    }

    static BookingView view(BookingEngineService.BookingRecord booking) {
        boolean pending = booking.state() == BookingState.PENDING_CHECKIN;
        boolean inUse = booking.state() == BookingState.IN_USE;
        boolean away = booking.state() == BookingState.AWAY;
        return new BookingView(
                PublicIds.booking(booking.id()),
                new ZoneView(booking.zoneId(), booking.zoneName()),
                new SeatView(PublicIds.seat(booking.seatId()), booking.seatLabel()),
                new SlotView(Times.utc(booking.slotStart()), Times.utc(booking.slotEnd())),
                booking.state(),
                booking.settleReason(),
                booking.gracePeriodMinutes(),
                Times.utc(booking.checkInDeadline()),
                booking.policyVersion(),
                Times.utc(booking.createdAt()),
                new ActionsView(pending, inUse, inUse || away, pending));
    }

    static ProblemException validation(String detail) {
        return new ProblemException(
                HttpStatus.BAD_REQUEST,
                "VALIDATION_FAILED",
                detail,
                Map.of("errors", List.of(Map.of("field", "request", "message", detail))));
    }
}

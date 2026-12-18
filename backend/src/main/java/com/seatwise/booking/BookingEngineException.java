package com.seatwise.booking;

import com.seatwise.common.ProblemException;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;

public class BookingEngineException extends ProblemException {

    private final List<BookingEngineService.SeatAlternative> alternatives;

    public BookingEngineException(String code, String message) {
        this(code, message, List.of(), Map.of());
    }

    public BookingEngineException(
            String code,
            String message,
            List<BookingEngineService.SeatAlternative> alternatives) {
        this(code, message, alternatives, Map.of("alternatives", alternatives));
    }

    public BookingEngineException(String code, String message, Map<String, Object> extras) {
        this(code, message, List.of(), extras);
    }

    private BookingEngineException(
            String code,
            String message,
            List<BookingEngineService.SeatAlternative> alternatives,
            Map<String, Object> extras) {
        super(statusFor(code), code, message, extras);
        this.alternatives = List.copyOf(alternatives);
    }

    public List<BookingEngineService.SeatAlternative> alternatives() {
        return alternatives;
    }

    private static HttpStatus statusFor(String code) {
        return switch (code) {
            case "VALIDATION_FAILED" -> HttpStatus.BAD_REQUEST;
            case "FORBIDDEN" -> HttpStatus.FORBIDDEN;
            case "NOT_FOUND" -> HttpStatus.NOT_FOUND;
            case "SEAT_TAKEN", "BOOKING_STATE_CONFLICT", "CHECK_IN_TOO_EARLY", "RULE_VIOLATION",
                    "SEAT_CODE_INVALID", "QR_TOKEN_INVALID", "QR_TOKEN_EXPIRED",
                    "QR_TOKEN_ZONE_MISMATCH", "WAITLIST_FULL", "WAITLIST_ALREADY_JOINED",
                    "IDEMPOTENCY_RESULT_UNAVAILABLE" -> HttpStatus.CONFLICT;
            default -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
    }
}

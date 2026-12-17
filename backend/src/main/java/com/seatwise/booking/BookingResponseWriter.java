package com.seatwise.booking;

import com.seatwise.common.IdempotencyService;
import com.seatwise.common.ProblemException;
import com.seatwise.credit.BookingCreditEntry;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** Writes the first HTTP response snapshot and serves it on replay. */
@Component
public class BookingResponseWriter {

    private final IdempotencyService idempotencyService;
    private final ObjectMapper objectMapper;
    private final BookingEngineService bookingService;

    public BookingResponseWriter(
            IdempotencyService idempotencyService,
            ObjectMapper objectMapper,
            BookingEngineService bookingService) {
        this.idempotencyService = idempotencyService;
        this.objectMapper = objectMapper;
        this.bookingService = bookingService;
    }

    public ResponseEntity<BookingController.BookingView> respond(
            BookingEngineService.BookingResult result,
            HttpStatus firstStatus,
            String idempotencyKey) {
        IdempotencyService.Replay replay = result.replay();
        if (replay != null) {
            if (replay.responseStatus() == null || replay.responseBody() == null) {
                if (replay.legacyResponse()) {
                    throw new ProblemException(HttpStatus.CONFLICT, "IDEMPOTENCY_RESULT_UNAVAILABLE",
                            "该幂等键对应迁移前的历史请求，首次响应未保存，原操作可能已执行");
                }
                throw new IllegalStateException(
                        "Idempotency result snapshot is missing for non-legacy row: key="
                                + idempotencyKey + ", op=" + replay.operation()
                                + ", business_key=" + replay.businessKey());
            }
            BookingController.BookingView body = objectMapper.readValue(
                    replay.responseBody(), BookingController.BookingView.class);
            idempotencyService.bindClientKey(idempotencyKey, replay);
            return ResponseEntity.status(replay.responseStatus())
                    .header("Idempotent-Replay", "true")
                    .body(body);
        }
        BookingEngineService.BookingRecord booking = result.booking();
        Map<Long, List<BookingCreditEntry>> creditEntries = bookingService
                .creditEntriesForBookings(booking.userId(), List.of(booking.id()));
        BookingController.BookingView body = BookingController.view(
                booking, creditEntries.getOrDefault(booking.id(), List.of()));
        idempotencyService.saveResponse(
                idempotencyKey,
                firstStatus.value(),
                objectMapper.writeValueAsString(body));
        return ResponseEntity.status(firstStatus).body(body);
    }
}

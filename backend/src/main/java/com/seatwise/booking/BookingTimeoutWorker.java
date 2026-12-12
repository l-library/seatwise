package com.seatwise.booking;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "seatwise.booking.worker.enabled", havingValue = "true")
public class BookingTimeoutWorker {

    private final BookingEngineService bookingEngineService;
    private final WaitlistService waitlistService;

    public BookingTimeoutWorker(
            BookingEngineService bookingEngineService,
            WaitlistService waitlistService) {
        this.bookingEngineService = bookingEngineService;
        this.waitlistService = waitlistService;
    }

    @Scheduled(fixedDelayString = "${seatwise.booking.worker.interval-ms:15000}")
    public void releaseExpiredBookings() {
        Instant now = Instant.now();
        bookingEngineService.releaseExpiredBookings(200, now);
        LocalDateTime utcNow = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
        waitlistService.expireOffers(200, utcNow);
        waitlistService.processAvailableWaitlists(200, utcNow);
    }
}

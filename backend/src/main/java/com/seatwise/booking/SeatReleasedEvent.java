package com.seatwise.booking;

import java.time.LocalDateTime;

public record SeatReleasedEvent(
        String zoneId,
        long seatId,
        LocalDateTime slotStart,
        LocalDateTime slotEnd) {
}

package com.seatwise.booking;

import java.util.List;

public class BookingEngineException extends RuntimeException {

    private final String code;
    private final List<Long> alternatives;

    public BookingEngineException(String code, String message) {
        this(code, message, List.of());
    }

    public BookingEngineException(String code, String message, List<Long> alternatives) {
        super(message);
        this.code = code;
        this.alternatives = List.copyOf(alternatives);
    }

    public String code() {
        return code;
    }

    public List<Long> alternatives() {
        return alternatives;
    }
}

package com.seatwise.booking;

import java.util.Map;
import java.util.Objects;

public final class BookingStateMachine {

    private static final Map<BookingState, Map<BookingAction, BookingState>> ACTION_TRANSITIONS = Map.of(
            BookingState.PENDING_CHECKIN, Map.of(
                    BookingAction.CHECK_IN, BookingState.IN_USE),
            BookingState.IN_USE, Map.of(
                    BookingAction.START_AWAY, BookingState.AWAY),
            BookingState.AWAY, Map.of(
                    BookingAction.RETURN_FROM_AWAY, BookingState.IN_USE));

    private static final Map<BookingState, Map<SettleReason, BookingState>> SETTLEMENT_TRANSITIONS = Map.of(
            BookingState.PENDING_CHECKIN, Map.of(
                    SettleReason.NO_SHOW, BookingState.NO_SHOW,
                    SettleReason.USER_CANCEL, BookingState.CANCELLED,
                    SettleReason.FORCED_RELEASE, BookingState.FINISHED),
            BookingState.IN_USE, Map.of(
                    SettleReason.CHECK_OUT, BookingState.FINISHED,
                    SettleReason.SESSION_END, BookingState.FINISHED,
                    SettleReason.FORCED_RELEASE, BookingState.FINISHED),
            BookingState.AWAY, Map.of(
                    SettleReason.AWAY_TIMEOUT, BookingState.FINISHED,
                    SettleReason.SESSION_END, BookingState.FINISHED,
                    SettleReason.CHECK_OUT, BookingState.FINISHED,
                    SettleReason.FORCED_RELEASE, BookingState.FINISHED));

    private BookingStateMachine() {
    }

    public static BookingState transition(BookingState current, BookingAction action) {
        Objects.requireNonNull(current, "current state is required");
        Objects.requireNonNull(action, "action is required");

        BookingState next = ACTION_TRANSITIONS.getOrDefault(current, Map.of()).get(action);
        if (next == null) {
            throw new IllegalStateException("Illegal booking action " + action + " from " + current);
        }
        return next;
    }

    public static BookingState settle(BookingState current, SettleReason reason) {
        Objects.requireNonNull(current, "current state is required");
        Objects.requireNonNull(reason, "settlement reason is required");

        BookingState next = SETTLEMENT_TRANSITIONS.getOrDefault(current, Map.of()).get(reason);
        if (next == null) {
            throw new IllegalStateException("Illegal settlement reason " + reason + " from " + current);
        }
        return next;
    }

    public static boolean canSettle(BookingState current, SettleReason reason) {
        Objects.requireNonNull(current, "current state is required");
        Objects.requireNonNull(reason, "settlement reason is required");
        return SETTLEMENT_TRANSITIONS.getOrDefault(current, Map.of()).containsKey(reason);
    }
}

package com.seatwise.booking;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import org.junit.jupiter.api.Test;

class BookingStateMachineTests {

    @Test
    void settlementTransitionsCoverEveryStateAndReasonPair() {
        Map<Settlement, BookingState> expected = Map.of(
                new Settlement(BookingState.PENDING_CHECKIN, SettleReason.NO_SHOW),
                BookingState.NO_SHOW,
                new Settlement(BookingState.PENDING_CHECKIN, SettleReason.USER_CANCEL),
                BookingState.CANCELLED,
                new Settlement(BookingState.PENDING_CHECKIN, SettleReason.FORCED_RELEASE),
                BookingState.FINISHED,
                new Settlement(BookingState.IN_USE, SettleReason.CHECK_OUT),
                BookingState.FINISHED,
                new Settlement(BookingState.IN_USE, SettleReason.SESSION_END),
                BookingState.FINISHED,
                new Settlement(BookingState.IN_USE, SettleReason.FORCED_RELEASE),
                BookingState.FINISHED,
                new Settlement(BookingState.AWAY, SettleReason.CHECK_OUT),
                BookingState.FINISHED,
                new Settlement(BookingState.AWAY, SettleReason.AWAY_TIMEOUT),
                BookingState.FINISHED,
                new Settlement(BookingState.AWAY, SettleReason.SESSION_END),
                BookingState.FINISHED,
                new Settlement(BookingState.AWAY, SettleReason.FORCED_RELEASE),
                BookingState.FINISHED);

        for (BookingState state : BookingState.values()) {
            for (SettleReason reason : SettleReason.values()) {
                Settlement settlement = new Settlement(state, reason);
                if (expected.containsKey(settlement)) {
                    assertEquals(expected.get(settlement), BookingStateMachine.settle(state, reason));
                } else {
                    assertThrows(
                            IllegalStateException.class,
                            () -> BookingStateMachine.settle(state, reason));
                }
            }
        }
    }

    @Test
    void lifecycleActionsAllowOnlyDefinedStateChanges() {
        assertEquals(
                BookingState.IN_USE,
                BookingStateMachine.transition(BookingState.PENDING_CHECKIN, BookingAction.CHECK_IN));
        assertEquals(
                BookingState.AWAY,
                BookingStateMachine.transition(BookingState.IN_USE, BookingAction.START_AWAY));
        assertEquals(
                BookingState.IN_USE,
                BookingStateMachine.transition(BookingState.AWAY, BookingAction.RETURN_FROM_AWAY));
        assertThrows(
                IllegalStateException.class,
                () -> BookingStateMachine.transition(BookingState.FINISHED, BookingAction.CHECK_IN));
    }

    private record Settlement(BookingState state, SettleReason reason) {
    }
}

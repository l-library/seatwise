package com.seatwise.credit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class AppealEligibilityTest {

    @Test
    void eligibleEntryCanBeAppealed() {
        assertNull(AppealService.eligibilityProblem(null, false, true));
    }

    @Test
    void reversalEntryCannotBeAppealedAgain() {
        assertEquals("冲正条目不能再次申诉",
                AppealService.eligibilityProblem(42L, false, true));
    }

    @Test
    void alreadyReversedEntryCannotBeAppealedTwice() {
        assertEquals("该账本条目已被撤销，不能重复申诉",
                AppealService.eligibilityProblem(null, true, true));
    }

    @Test
    void nonAppealableRuleIsRejectedFirst() {
        assertEquals("该账本条目不可申诉",
                AppealService.eligibilityProblem(42L, true, false));
    }
}

package com.seatwise.credit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.seatwise.policy.PolicyService;
import com.seatwise.policy.PolicyService.BookingPolicy;
import com.seatwise.policy.PolicyService.CreditPriorityTier;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Tier and next-tier are derived from the active policy, not from constants. */
class CreditServiceTierTest {

    private final CreditLedgerRepository ledger = mock(CreditLedgerRepository.class);
    private final PolicyService policy = mock(PolicyService.class);
    private final CreditRuleService rules = mock(CreditRuleService.class);
    private final CreditService service = new CreditService(ledger, policy, rules);

    CreditServiceTierTest() {
        when(policy.bookingPolicy()).thenReturn(new BookingPolicy(
                1, 15, 30, 240, 480, 60, 0.05, 20, 10,
                List.of(new CreditPriorityTier(95, 72), new CreditPriorityTier(85, 48)),
                Map.of()));
        when(ledger.lastAt("u")).thenReturn(Optional.empty());
    }

    @Test
    void scoreBelowTopTierIsNormalWithNextTier95() {
        when(ledger.score("u", 180)).thenReturn(92);
        CreditAccount account = service.account("u");
        assertEquals("NORMAL", account.tier());
        assertEquals(95, account.nextTierScore());
    }

    @Test
    void scoreAtTopTierIsPriorityWithoutNextTier() {
        when(ledger.score("u", 180)).thenReturn(95);
        CreditAccount account = service.account("u");
        assertEquals("PRIORITY", account.tier());
        assertNull(account.nextTierScore());
    }

    @Test
    void scoreBelowCreditThresholdIsRestricted() {
        when(ledger.score("u", 180)).thenReturn(50);
        CreditAccount account = service.account("u");
        assertEquals("RESTRICTED", account.tier());
        assertEquals(95, account.nextTierScore());
    }
}

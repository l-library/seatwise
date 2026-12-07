package com.seatwise.credit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CreditRulesTest {

    @Test
    void defaultsExposeFiveConfigurableRules() {
        List<CreditRule> rules = CreditRules.resolve(Map.of());

        assertEquals(5, rules.size());
        assertEquals("R_NO_SHOW", rules.get(0).code());
        assertEquals(-5, rules.get(0).delta());
        assertTrue(rules.get(0).appealable());
    }

    @Test
    void policyDeltasOverrideDefaultValues() {
        CreditRule rule = CreditRules.resolveOne("R_NO_SHOW", Map.of("R_NO_SHOW", -8));

        assertEquals(-8, rule.delta());
        assertEquals("超过宽限期未签到", rule.description());
    }

    @Test
    void onlyNoShowAndAwayTimeoutAreAppealable() {
        assertTrue(CreditRules.appealable("R_NO_SHOW"));
        assertTrue(CreditRules.appealable("R_AWAY_TIMEOUT"));
        assertFalse(CreditRules.appealable("R_CHECK_OUT"));
        assertFalse(CreditRules.appealable("R_USER_CANCEL"));
    }
}

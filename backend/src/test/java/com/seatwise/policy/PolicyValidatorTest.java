package com.seatwise.policy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PolicyValidatorTest {

    private static Map<String, Object> baseline() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("grace_period_minutes", 15);
        params.put("away_timeout_minutes", 30);
        params.put("max_booking_minutes", Map.of("single", 240, "daily", 480));
        params.put("credit_threshold", 60);
        params.put("oversell_ratio_max", 0.05);
        params.put("waitlist_capacity_per_slot", 20);
        params.put("waitlist_confirm_timeout_minutes", 10);
        params.put("credit_priority_tiers", List.of(
                Map.of("min_score", 95, "advance_booking_hours", 72),
                Map.of("min_score", 85, "advance_booking_hours", 48)));
        params.put("peak_rotation_interval_minutes", 120);
        params.put("credit_rule_deltas", Map.of("R_NO_SHOW", -5, "R_CHECK_OUT", 1));
        return params;
    }

    @Test
    void baselinePassesValidation() {
        assertTrue(PolicyValidator.validate(baseline()).isEmpty());
    }

    @Test
    void gracePeriodOutsideRangeIsRejected() {
        Map<String, Object> params = baseline();
        params.put("grace_period_minutes", 61);

        List<Map<String, String>> errors = PolicyValidator.validate(params);

        assertEquals(List.of(Map.of("field", "grace_period_minutes",
                "message", "必须在 5 到 60 之间")), errors);
    }

    @Test
    void sixtyMinuteGraceIsAccepted() {
        Map<String, Object> params = baseline();
        params.put("grace_period_minutes", 60);

        assertTrue(PolicyValidator.validate(params).isEmpty());
    }

    @Test
    void awayTimeoutOutsideRangeIsRejected() {
        Map<String, Object> params = baseline();
        params.put("away_timeout_minutes", 61);

        List<Map<String, String>> errors = PolicyValidator.validate(params);

        assertTrue(errors.contains(Map.of(
                "field", "away_timeout_minutes",
                "message", "必须在 5 到 60 之间")));
    }

    @Test
    void tiersMustDescendByScore() {
        Map<String, Object> params = baseline();
        params.put("credit_priority_tiers", List.of(
                Map.of("min_score", 85, "advance_booking_hours", 48),
                Map.of("min_score", 95, "advance_booking_hours", 72)));

        List<Map<String, String>> errors = PolicyValidator.validate(params);

        assertEquals(1, errors.size());
        assertEquals("credit_priority_tiers", errors.get(0).get("field"));
    }

    @Test
    void unknownCreditRuleCodeIsRejected() {
        Map<String, Object> params = baseline();
        params.put("credit_rule_deltas", Map.of("R_NOT_A_RULE", -3));

        List<Map<String, String>> errors = PolicyValidator.validate(params);

        assertEquals(1, errors.size());
        assertEquals("credit_rule_deltas.R_NOT_A_RULE", errors.get(0).get("field"));
    }
}

package com.seatwise.policy;

import com.seatwise.credit.CreditRules;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** UC-12 参数取值域校验；返回空列表表示合法。 */
public final class PolicyValidator {

    private PolicyValidator() {
    }

    public static List<Map<String, String>> validate(Map<String, Object> params) {
        List<Map<String, String>> errors = new ArrayList<>();

        intIn(params, "grace_period_minutes", 5, 30, errors);
        intIn(params, "away_timeout_minutes", 5, 60, errors);
        intIn(params, "credit_threshold", 0, 100, errors);
        intIn(params, "waitlist_capacity_per_slot", 0, 200, errors);
        intIn(params, "waitlist_confirm_timeout_minutes", 1, 60, errors);
        intIn(params, "peak_rotation_interval_minutes", 30, 240, errors);
        ratioIn(params, "oversell_ratio_max", errors);
        validateLimits(params, errors);
        validateTiers(params, errors);
        validateRuleDeltas(params, errors);
        return errors;
    }

    private static void validateLimits(Map<String, Object> params, List<Map<String, String>> errors) {
        Object value = params.get("max_booking_minutes");
        if (!(value instanceof Map<?, ?> limits)) {
            errors.add(error("max_booking_minutes", "必须是包含 single 与 daily 的对象"));
            return;
        }
        intIn(limits, "single", 30, 240, errors);
        intIn(limits, "daily", 60, 720, errors);
    }

    private static void validateTiers(Map<String, Object> params, List<Map<String, String>> errors) {
        Object value = params.get("credit_priority_tiers");
        if (!(value instanceof List<?> tiers)) {
            errors.add(error("credit_priority_tiers", "必须是数组"));
            return;
        }
        if (tiers.size() > 3) {
            errors.add(error("credit_priority_tiers", "最多 3 档"));
        }
        Set<Integer> seen = new HashSet<>();
        Integer previous = null;
        for (Object tier : tiers) {
            if (!(tier instanceof Map<?, ?> entry)) {
                errors.add(error("credit_priority_tiers", "每档必须是对象"));
                continue;
            }
            Integer minScore = intIn(entry, "min_score", 0, 100, errors);
            intIn(entry, "advance_booking_hours", 0, 168, errors);
            if (minScore != null) {
                if (!seen.add(minScore)) {
                    errors.add(error("credit_priority_tiers.min_score", "分值不能重复"));
                }
                if (previous != null && minScore >= previous) {
                    errors.add(error("credit_priority_tiers", "必须按分值从高到低排列"));
                }
                previous = minScore;
            }
        }
    }

    private static void validateRuleDeltas(Map<String, Object> params,
            List<Map<String, String>> errors) {
        Object value = params.get("credit_rule_deltas");
        if (value == null) {
            return;
        }
        if (!(value instanceof Map<?, ?> deltas)) {
            errors.add(error("credit_rule_deltas", "必须是 code 到整数的对象"));
            return;
        }
        Set<String> known = new HashSet<>(CreditRules.codes());
        for (Map.Entry<?, ?> entry : deltas.entrySet()) {
            String code = String.valueOf(entry.getKey());
            if (!known.contains(code)) {
                errors.add(error("credit_rule_deltas." + code, "未知计分规则"));
                continue;
            }
            if (!(entry.getValue() instanceof Number number)) {
                errors.add(error("credit_rule_deltas." + code, "分值必须是整数"));
                continue;
            }
            int delta = number.intValue();
            if (delta < -20 || delta > 5) {
                errors.add(error("credit_rule_deltas." + code, "分值必须在 -20 到 5 之间"));
            }
        }
    }

    private static Integer intIn(Map<?, ?> source, String field, int min, int max,
            List<Map<String, String>> errors) {
        Object value = source.get(field);
        if (!(value instanceof Number number)) {
            errors.add(error(field, "必须是整数"));
            return null;
        }
        int parsed = number.intValue();
        if (parsed < min || parsed > max) {
            errors.add(error(field, "必须在 " + min + " 到 " + max + " 之间"));
            return null;
        }
        return parsed;
    }

    private static void ratioIn(Map<String, Object> params, String field,
            List<Map<String, String>> errors) {
        Object value = params.get(field);
        if (!(value instanceof Number number)) {
            errors.add(error(field, "必须是数字"));
            return;
        }
        double parsed = number.doubleValue();
        if (parsed < 0 || parsed > 0.2) {
            errors.add(error(field, "必须在 0 到 0.2 之间"));
        }
    }

    private static Map<String, String> error(String field, String message) {
        Map<String, String> error = new HashMap<>();
        error.put("field", field);
        error.put("message", message);
        return error;
    }
}

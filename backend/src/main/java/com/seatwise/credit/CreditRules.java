package com.seatwise.credit;

import java.util.List;
import java.util.Map;

/**
 * 五条计分规则的默认值（SRS 5.7）。分值可由政策参数 {@code credit_rule_deltas} 覆盖，
 * 但规则集合本身固定在这五条，新增规则要同时改契约与这里。
 */
public final class CreditRules {

    private record Definition(String code, String description, int delta, boolean appealable) {
    }

    private static final int WINDOW_DAYS = 180;

    private static final List<Definition> DEFAULTS = List.of(
            new Definition("R_NO_SHOW", "超过宽限期未签到", -5, true),
            new Definition("R_AWAY_TIMEOUT", "暂离超时未返回", -2, true),
            new Definition("R_CHECK_OUT", "主动离座释放", 1, false),
            new Definition("R_SESSION_END", "时段结束正常结算", 0, false),
            new Definition("R_USER_CANCEL", "取消预约", 0, false));

    private CreditRules() {
    }

    public static List<CreditRule> resolve(Map<String, Integer> deltas) {
        return DEFAULTS.stream()
                .map(def -> new CreditRule(def.code(), def.description(),
                        deltas.getOrDefault(def.code(), def.delta()), WINDOW_DAYS, def.appealable()))
                .toList();
    }

    public static List<String> codes() {
        return DEFAULTS.stream().map(Definition::code).toList();
    }

    public static boolean appealable(String code) {
        return DEFAULTS.stream().anyMatch(def -> def.code().equals(code) && def.appealable());
    }

    public static CreditRule resolveOne(String code, Map<String, Integer> deltas) {
        return resolve(deltas).stream()
                .filter(rule -> rule.code().equals(code))
                .findFirst()
                .orElse(new CreditRule(code, "未知规则", 0, WINDOW_DAYS, false));
    }
}

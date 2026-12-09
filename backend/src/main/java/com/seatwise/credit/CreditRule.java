package com.seatwise.credit;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** 计分规则（GET /credit/rules）：分值是当前生效政策里 credit_rule_deltas 的值。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CreditRule(
        String code,
        String description,
        int delta,
        @JsonProperty("window_days") Integer windowDays,
        Boolean appealable) {
}

package com.seatwise.credit;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** 申诉事实回填（AppealEvidence）：账本条目当时的事实与规则快照。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AppealEvidence(
        @JsonProperty("occurred_at") String occurredAt,
        @JsonProperty("reason_code") String reasonCode,
        int delta,
        @JsonProperty("policy_version") Integer policyVersion,
        String description,
        @JsonProperty("rule_snapshot") CreditRule ruleSnapshot) {
}

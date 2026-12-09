package com.seatwise.credit;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** 账本条目（GET /credit/ledger）：score_after 是窗口内到该条目的累计分。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record LedgerEntry(
        String id,
        @JsonProperty("occurred_at") String occurredAt,
        @JsonProperty("rule_code") String ruleCode,
        @JsonProperty("reason_code") String reasonCode,
        int delta,
        @JsonProperty("score_after") int scoreAfter,
        @JsonProperty("booking_id") String bookingId,
        @JsonProperty("policy_version") Integer policyVersion,
        String description,
        @JsonProperty("reversal_of") String reversalOf,
        boolean appealable) {
}

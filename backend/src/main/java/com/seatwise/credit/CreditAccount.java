package com.seatwise.credit;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** 信用账户视图：score 由账本派生，没有写入口（SRS 7.2.6）。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CreditAccount(
        int score,
        String tier,
        @JsonProperty("window_days") int windowDays,
        @JsonProperty("next_tier_score") Integer nextTierScore,
        @JsonProperty("updated_at") String updatedAt) {
}

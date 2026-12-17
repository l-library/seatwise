package com.seatwise.credit;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 预约卡片上的有效计分结果：只保留学生需要的信息，不包含 policy_version。
 * 冲正条目合并回原条目：reversed=true 表示最终净分为 0，delta 仍是原始记账值。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record BookingCreditEntry(
        String id,
        @JsonProperty("occurred_at") String occurredAt,
        @JsonProperty("reason_code") String reasonCode,
        int delta,
        String description,
        boolean reversed,
        boolean appealable,
        @JsonProperty("appeal_status") String appealStatus) {
}

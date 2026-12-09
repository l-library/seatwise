package com.seatwise.credit;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/** 申诉工单（UC-07/13）；列表不带 evidence，详情才回填。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Appeal(
        String id,
        @JsonProperty("ledger_entry_id") String ledgerEntryId,
        String status,
        @JsonProperty("reason_type") String reasonType,
        String description,
        @JsonProperty("created_at") String createdAt,
        String decision,
        String reply,
        @JsonProperty("decided_by") String decidedBy,
        @JsonProperty("decided_at") String decidedAt,
        AppealEvidence evidence) {
}

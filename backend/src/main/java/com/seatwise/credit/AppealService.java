package com.seatwise.credit;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.seatwise.audit.AuditWriter;
import com.seatwise.common.PageResponse;
import com.seatwise.common.ProblemException;
import com.seatwise.common.PublicIds;
import com.seatwise.common.Times;
import com.seatwise.policy.PolicyService;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 申诉闭环（UC-07/13）：提交、查询、裁决；裁决撤销只追加冲正条目。 */
@Service
public class AppealService {

    public record CreateAppealCommand(
            @JsonProperty("ledger_entry_id") String ledgerEntryId,
            @JsonProperty("reason_type") String reasonType,
            String description) {
    }

    public record DecideAppealCommand(String decision, String reply, Boolean confirm) {
    }

    private static final int MAX_PAGE_SIZE = 100;

    private final AppealRepository appeals;
    private final CreditLedgerRepository ledger;
    private final PolicyService policyService;
    private final AuditWriter audit;

    public AppealService(AppealRepository appeals, CreditLedgerRepository ledger,
            PolicyService policyService, AuditWriter audit) {
        this.appeals = appeals;
        this.ledger = ledger;
        this.policyService = policyService;
        this.audit = audit;
    }

    @Transactional
    public Appeal create(String userId, CreateAppealCommand command) {
        AppealReasonType reasonType = parseReasonType(command.reasonType());
        if (command.description() == null || command.description().isBlank()) {
            throw validation("description", "必须填写申诉说明");
        }
        long entryId = PublicIds.parseLedger(command.ledgerEntryId());
        CreditLedgerRepository.Row entry = ledger.findById(entryId)
                .orElseThrow(() -> new ProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND",
                        "账本条目不存在"));
        if (!entry.userId().equals(userId)) {
            throw new ProblemException(HttpStatus.FORBIDDEN, "FORBIDDEN", "只能申诉本人的账本条目");
        }
        String eligibilityProblem = eligibilityProblem(entry.reversalOf(),
                ledger.existsReversalOf(entry.id()), CreditRules.appealable(entry.ruleCode()));
        if (eligibilityProblem != null) {
            throw validation("ledger_entry_id", eligibilityProblem);
        }
        Optional<Long> open = appeals.findOpenId(entry.id());
        if (open.isPresent()) {
            throw alreadyOpen(open.get());
        }
        long appealId;
        try {
            appealId = appeals.insert(entry.id(), userId, reasonType.name(), command.description());
        } catch (DuplicateKeyException ex) {
            throw alreadyOpen(appeals.findOpenId(entry.id()).orElse(-1L));
        }
        audit.record(userId, "CREATE_APPEAL", "APPEAL", PublicIds.appeal(appealId),
                command.description(), Map.of("ledger_entry_id", PublicIds.ledger(entry.id())));
        return getForUser(userId, appealId);
    }

    /**
     * 申诉资格（评审 P0-1）：冲正条目本身不可申诉，已撤销的条目不可重复申诉，
     * 只有爽约与暂离超时可申诉。返回 null 表示允许。
     */
    static String eligibilityProblem(Long reversalOf, boolean alreadyReversed,
            boolean ruleAppealable) {
        if (!ruleAppealable) {
            return "该账本条目不可申诉";
        }
        if (reversalOf != null) {
            return "冲正条目不能再次申诉";
        }
        if (alreadyReversed) {
            return "该账本条目已被撤销，不能重复申诉";
        }
        return null;
    }

    public PageResponse<Appeal> listForUser(String userId, int page, int size) {
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        int safePage = Math.max(page, 0);
        List<Appeal> items = appeals.pageByUser(userId, safeSize, safePage * safeSize).stream()
                .map(row -> toAppeal(row, false))
                .toList();
        return new PageResponse<>(items, safePage, safeSize, appeals.countByUser(userId));
    }

    public Appeal getForUser(String userId, long appealId) {
        AppealRepository.Row row = findRow(appealId);
        if (!row.userId().equals(userId)) {
            throw new ProblemException(HttpStatus.FORBIDDEN, "FORBIDDEN", "只能查看本人的申诉");
        }
        return toAppeal(row, true);
    }

    public Appeal getForAdmin(long appealId) {
        return toAppeal(findRow(appealId), true);
    }

    public PageResponse<Appeal> listForAdmin(String status, int page, int size) {
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        int safePage = Math.max(page, 0);
        String normalized = status == null || status.isBlank() ? null : status.toUpperCase();
        List<Appeal> items = appeals.adminPage(normalized, safeSize, safePage * safeSize).stream()
                .map(row -> toAppeal(row, false))
                .toList();
        return new PageResponse<>(items, safePage, safeSize, appeals.adminCount(normalized));
    }

    @Transactional
    public Appeal decide(String adminId, long appealId, DecideAppealCommand command) {
        if (!Boolean.TRUE.equals(command.confirm())) {
            throw new ProblemException(HttpStatus.BAD_REQUEST, "CONFIRMATION_REQUIRED",
                    "裁决需要二次确认");
        }
        String decision = command.decision() == null ? "" : command.decision().toUpperCase();
        if (!"REVERSE".equals(decision) && !"REJECT".equals(decision)) {
            throw validation("decision", "裁决结果只能是 REVERSE 或 REJECT");
        }
        if (command.reply() == null || command.reply().isBlank()) {
            throw validation("reply", "必须填写回复");
        }
        AppealRepository.Row row = findRow(appealId);
        if (!"OPEN".equals(row.status())) {
            throw new ProblemException(HttpStatus.CONFLICT, "BOOKING_STATE_CONFLICT",
                    "工单已结案", Map.of("current_state", row.status()));
        }
        if ("REVERSE".equals(decision)) {
            CreditLedgerRepository.Row entry = ledger.findById(row.ledgerEntryId())
                    .orElseThrow(() -> new ProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND",
                            "被申诉的账本条目不存在"));
            boolean inserted = ledger.insert(entry.userId(), entry.reason(), entry.ruleCode(),
                    entry.bookingId(), entry.policyVersion(), -entry.delta(), entry.id(),
                    "申诉撤销：" + command.reply(), "appeal-" + appealId + "-reverse");
            if (!inserted) {
                throw new ProblemException(HttpStatus.CONFLICT, "BOOKING_STATE_CONFLICT",
                        "该账本条目已被冲正", Map.of("current_state", row.status()));
            }
        }
        String status = "REVERSE".equals(decision) ? AppealStatus.REVERSED.name()
                : AppealStatus.REJECTED.name();
        if (appeals.decide(appealId, status, decision, command.reply(), adminId) == 0) {
            throw new ProblemException(HttpStatus.CONFLICT, "BOOKING_STATE_CONFLICT",
                    "工单状态已被其他操作修改", Map.of("current_state", row.status()));
        }
        audit.record(adminId, "DECIDE_APPEAL", "APPEAL", PublicIds.appeal(appealId),
                command.reply(), Map.of("decision", decision));
        return toAppeal(findRow(appealId), true);
    }

    private AppealRepository.Row findRow(long appealId) {
        return appeals.findById(appealId)
                .orElseThrow(() -> new ProblemException(HttpStatus.NOT_FOUND, "NOT_FOUND",
                        "申诉工单不存在"));
    }

    private Appeal toAppeal(AppealRepository.Row row, boolean withEvidence) {
        AppealEvidence evidence = withEvidence ? evidence(row) : null;
        return new Appeal(
                PublicIds.appeal(row.id()),
                PublicIds.ledger(row.ledgerEntryId()),
                row.status(),
                row.reasonType(),
                row.description(),
                Times.utc(row.createdAt()),
                row.decision(),
                row.reply(),
                row.decidedBy(),
                Times.utc(row.decidedAt()),
                evidence);
    }

    private AppealEvidence evidence(AppealRepository.Row row) {
        return ledger.findById(row.ledgerEntryId())
                .map(entry -> new AppealEvidence(
                        Times.utc(entry.at()),
                        entry.reason(),
                        entry.delta(),
                        entry.policyVersion(),
                        entry.description(),
                        ruleSnapshot(entry)))
                .orElse(null);
    }

    /** 事件时规则快照（评审 P0-2）：按账本记录的 policy_version 取历史版本，缺失则返回 null。 */
    private CreditRule ruleSnapshot(CreditLedgerRepository.Row entry) {
        if (entry.policyVersion() == null) {
            return null;
        }
        return policyService.ruleDeltasForVersion(entry.policyVersion())
                .map(deltas -> CreditRules.resolveOne(entry.ruleCode(), deltas))
                .orElse(null);
    }

    private static AppealReasonType parseReasonType(String value) {
        try {
            return AppealReasonType.valueOf(value == null ? "" : value.toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw validation("reason_type", "申诉原因类型无效");
        }
    }

    private static ProblemException alreadyOpen(long appealId) {
        return new ProblemException(HttpStatus.CONFLICT, "APPEAL_ALREADY_OPEN",
                "同一账本条目已有未结申诉", Map.of("appeal_id", PublicIds.appeal(appealId)));
    }

    private static ProblemException validation(String field, String message) {
        return new ProblemException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", message,
                Map.of("errors", List.of(Map.of("field", field, "message", message))));
    }
}

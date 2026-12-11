package com.seatwise.credit;

import com.seatwise.common.PageResponse;
import com.seatwise.common.PublicIds;
import com.seatwise.common.Times;
import com.seatwise.policy.PolicyService;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/** 信用读侧：账户、账本分页、计分规则（规则分值来自当前生效政策）。 */
@Service
public class CreditService {

    private static final int WINDOW_DAYS = 180;
    private static final int MAX_PAGE_SIZE = 100;
    private static final int PRIORITY_THRESHOLD = 90;
    private static final int RESTRICTED_THRESHOLD = 60;

    private final CreditLedgerRepository ledgerRepository;
    private final PolicyService policyService;
    private final CreditRuleService creditRuleService;

    public CreditService(CreditLedgerRepository ledgerRepository, PolicyService policyService,
            CreditRuleService creditRuleService) {
        this.ledgerRepository = ledgerRepository;
        this.policyService = policyService;
        this.creditRuleService = creditRuleService;
    }

    public CreditAccount account(String userId) {
        int score = ledgerRepository.score(userId, WINDOW_DAYS);
        String tier = tierOf(score);
        Integer nextTierScore = score >= PRIORITY_THRESHOLD ? null : PRIORITY_THRESHOLD;
        // 契约要求 updated_at 必填；没有账本记录时给派生视图的计算时间。
        String updatedAt = ledgerRepository.lastAt(userId)
                .map(Times::utc)
                .orElseGet(() -> Times.utc(LocalDateTime.now(ZoneOffset.UTC).withNano(0)));
        return new CreditAccount(score, tier, WINDOW_DAYS, nextTierScore, updatedAt);
    }

    public PageResponse<LedgerEntry> ledger(String userId, int page, int size) {
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        int safePage = Math.max(page, 0);
        List<LedgerEntry> items = ledgerRepository.page(userId, safeSize, safePage * safeSize)
                .stream()
                .map(this::toEntry)
                .toList();
        return new PageResponse<>(items, safePage, safeSize, ledgerRepository.count(userId));
    }

    public Map<String, Object> rules() {
        return Map.of("items", creditRuleService.resolve(policyService.activeRuleDeltas()));
    }

    private static String tierOf(int score) {
        if (score >= PRIORITY_THRESHOLD) {
            return "PRIORITY";
        }
        return score < RESTRICTED_THRESHOLD ? "RESTRICTED" : "NORMAL";
    }

    private LedgerEntry toEntry(CreditLedgerRepository.Row row) {
        return new LedgerEntry(
                PublicIds.ledger(row.id()),
                Times.utc(row.at()),
                row.ruleCode(),
                row.reason(),
                row.delta(),
                row.scoreAfter(),
                row.bookingId(),
                row.policyVersion(),
                row.description(),
                row.reversalOf() == null ? null : PublicIds.ledger(row.reversalOf()),
                CreditRules.appealable(row.ruleCode()));
    }
}

package com.seatwise.credit;

import com.seatwise.common.PageResponse;
import com.seatwise.common.PublicIds;
import com.seatwise.common.Times;
import com.seatwise.policy.PolicyService;
import com.seatwise.policy.PolicyService.BookingPolicy;
import com.seatwise.policy.PolicyService.CreditPriorityTier;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/** 信用读侧：账户、账本分页、计分规则（规则与档位来自当前生效政策）。 */
@Service
public class CreditService {

    private static final int WINDOW_DAYS = 180;
    private static final int MAX_PAGE_SIZE = 100;

    private final CreditLedgerRepository ledgerRepository;
    private final AppealRepository appealRepository;
    private final PolicyService policyService;
    private final CreditRuleService creditRuleService;

    public CreditService(CreditLedgerRepository ledgerRepository, AppealRepository appealRepository,
            PolicyService policyService, CreditRuleService creditRuleService) {
        this.ledgerRepository = ledgerRepository;
        this.appealRepository = appealRepository;
        this.policyService = policyService;
        this.creditRuleService = creditRuleService;
    }

    public CreditAccount account(String userId) {
        int score = ledgerRepository.score(userId, WINDOW_DAYS);
        BookingPolicy policy = policyService.bookingPolicy();
        // 没有配置优先档位时不存在“下一档”，不能用旧常量伪造一个阈值。
        Integer priorityFloor = policy.creditPriorityTiers().stream()
                .map(CreditPriorityTier::minimumScore)
                .max(Integer::compare)
                .orElse(null);
        // next_tier_score 是“下一个更高的优先档位”，不是固定指向最高档。
        Integer nextTierScore = policy.creditPriorityTiers().stream()
                .map(CreditPriorityTier::minimumScore)
                .filter(minimumScore -> minimumScore > score)
                .min(Integer::compare)
                .orElse(null);
        String tier = score < policy.creditThreshold() ? "RESTRICTED"
                : priorityFloor != null && score >= priorityFloor ? "PRIORITY" : "NORMAL";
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

    /**
     * 预约卡片计分结果（批量）：每页预约只查一次账本、一次申诉，按请求学生隔离。
     * 冲正只追加在账本里，这里把冲正行合并回被冲正的原条目并标记 reversed，
     * 不把冲正行单列为一条新计分；没有计分的预约映射为空列表。
     */
    public Map<Long, List<BookingCreditEntry>> bookingCreditEntries(
            String userId, Collection<Long> bookingIds) {
        if (bookingIds == null || bookingIds.isEmpty()) {
            return Map.of();
        }
        List<Long> ids = bookingIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> bookingIdByKey = new LinkedHashMap<>();
        for (Long id : ids) {
            bookingIdByKey.put(Long.toString(id), id);
        }
        List<CreditLedgerRepository.Row> rows = ledgerRepository
                .findByUserIdAndBookingIds(userId, bookingIdByKey.keySet());
        Set<Long> reversedIds = rows.stream()
                .map(CreditLedgerRepository.Row::reversalOf)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        List<CreditLedgerRepository.Row> originals = rows.stream()
                .filter(row -> row.reversalOf() == null)
                .toList();
        Map<Long, String> appealStatusByEntry = new LinkedHashMap<>();
        appealRepository.findByUserIdAndLedgerEntryIds(userId,
                        originals.stream().map(CreditLedgerRepository.Row::id).toList())
                .forEach(row -> appealStatusByEntry.putIfAbsent(row.ledgerEntryId(), row.status()));
        Map<Long, List<BookingCreditEntry>> result = new LinkedHashMap<>();
        for (Long bookingId : ids) {
            result.put(bookingId, new ArrayList<>());
        }
        for (CreditLedgerRepository.Row row : originals) {
            Long bookingId = bookingIdByKey.get(row.bookingId());
            if (bookingId == null) {
                continue;
            }
            boolean reversed = reversedIds.contains(row.id());
            result.get(bookingId).add(new BookingCreditEntry(
                    PublicIds.ledger(row.id()),
                    Times.utc(row.at()),
                    row.reason(),
                    row.delta(),
                    row.description(),
                    reversed,
                    CreditRules.appealable(row.ruleCode()) && !reversed,
                    appealStatusByEntry.get(row.id())));
        }
        return result;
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

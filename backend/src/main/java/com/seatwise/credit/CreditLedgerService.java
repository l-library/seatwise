package com.seatwise.credit;

import org.springframework.stereotype.Service;

/**
 * 账本写入口：只追加，调用方（预约释放、worker 扣分等）通过幂等键去重。
 * 幂等键口径见 docs/API.md 1.6：{@code (业务键, op, policy_version)} 的字符串形式。
 */
@Service
public class CreditLedgerService {

    public record AppendCommand(String userId, String reasonCode, String ruleCode, String bookingId,
            Integer policyVersion, int delta, String description, String idempotencyKey) {
    }

    private final CreditLedgerRepository repository;

    public CreditLedgerService(CreditLedgerRepository repository) {
        this.repository = repository;
    }

    /** @return true 表示新写入，false 表示命中幂等键、未重复记账。 */
    public boolean append(AppendCommand command) {
        return repository.insert(
                command.userId(),
                command.reasonCode(),
                command.ruleCode(),
                command.bookingId(),
                command.policyVersion(),
                command.delta(),
                null,
                command.description(),
                command.idempotencyKey());
    }
}

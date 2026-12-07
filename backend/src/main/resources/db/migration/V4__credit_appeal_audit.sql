-- 信用账本扩展、申诉工单与审计（V4）。
--
-- 对应需求：
--   7.2.6        信用分由账本派生；更正只追加冲正条目，原条目不可改
--   UC-07/13     申诉只看账本条目，同一账本条目只允许一个未结工单
--   7.5.5        写操作与模型变更留痕，审计保留 180 天
--   API.md 3.5   CreditLedgerEntry 需要 rule_code / booking_id / policy_version / reversal_of / description
--   API.md 3.8   AppealEvidence 需要 occurred_at / reason_code / delta / policy_version / rule_snapshot
--
-- 现有 credit_ledger 的 reason 列即契约里的 reason_code（结算原因）；rule_code 是计分规则编号。

ALTER TABLE credit_ledger
    ADD COLUMN rule_code VARCHAR(32) NOT NULL DEFAULT 'LEGACY' COMMENT '计分规则编号（GET /credit/rules 的 code）' AFTER reason,
    ADD COLUMN booking_id VARCHAR(64) NULL COMMENT '关联预约，供证据回填使用' AFTER rule_code,
    ADD COLUMN policy_version INT UNSIGNED NULL COMMENT '记账时生效的政策版本' AFTER booking_id,
    ADD COLUMN reversal_of BIGINT UNSIGNED NULL COMMENT '冲正条目指向的被冲正条目' AFTER delta,
    ADD COLUMN description VARCHAR(500) NULL COMMENT '给人看的一句话说明' AFTER reversal_of,
    ADD KEY idx_credit_ledger_booking (booking_id);

CREATE TABLE appeal (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '工单主键',
    ledger_entry_id BIGINT UNSIGNED NOT NULL COMMENT '被申诉的账本条目',
    user_id VARCHAR(64) NOT NULL COMMENT '申诉人，取当前会话身份',
    reason_type ENUM('SYSTEM_ERROR', 'EXEMPTION', 'OTHER') NOT NULL COMMENT '申诉原因类型',
    description VARCHAR(1000) NOT NULL COMMENT '申诉说明',
    status ENUM('OPEN', 'REVERSED', 'REJECTED') NOT NULL DEFAULT 'OPEN' COMMENT '工单状态',
    decision ENUM('REVERSE', 'REJECT') NULL COMMENT '裁决结果',
    reply VARCHAR(1000) NULL COMMENT '给学生的回复',
    decided_by VARCHAR(64) NULL COMMENT '裁决操作者',
    decided_at DATETIME NULL COMMENT '裁决时间（UTC）',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '提交时间（UTC）',
    open_slot TINYINT GENERATED ALWAYS AS (
        CASE WHEN status = 'OPEN' THEN 1 ELSE NULL END
    ) STORED COMMENT '数据库约束：同一账本条目只允许一个未结工单',
    PRIMARY KEY (id),
    UNIQUE KEY uk_appeal_open_entry (ledger_entry_id, open_slot),
    KEY idx_appeal_user (user_id, created_at),
    KEY idx_appeal_status (status, created_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT = '申诉工单（UC-07/13）：只新增与裁决，不做物理删除';

CREATE TABLE audit (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '审计主键',
    actor VARCHAR(64) NOT NULL COMMENT '操作者',
    action VARCHAR(64) NOT NULL COMMENT '动作，如 APPEND_CREDIT / DECIDE_APPEAL / ACTIVATE_POLICY',
    target_type VARCHAR(32) NOT NULL COMMENT '对象类型，如 CREDIT_LEDGER / APPEAL / POLICY_VERSION',
    target_id VARCHAR(64) NOT NULL COMMENT '对象标识',
    reason VARCHAR(500) NULL COMMENT '操作理由',
    payload JSON NULL COMMENT '变更前后关键字段，便于追溯',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '发生时间（UTC）',
    PRIMARY KEY (id),
    KEY idx_audit_target (target_type, target_id, created_at),
    KEY idx_audit_actor (actor, created_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT = '审计日志（7.5.5）：只追加，保留 180 天';

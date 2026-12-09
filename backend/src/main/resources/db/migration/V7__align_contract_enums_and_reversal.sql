-- 对齐契约与评审意见（V7）。
--
-- 1) 政策状态词表与 docs/openapi.yaml 的 PolicyStatus 对齐：SUPERSEDED -> RETIRED。
--    先扩容枚举再改数据，最后收回旧值，避免严格模式下 Data truncated。
-- 2) 同一账本条目最多一条冲正记录，防止重复申诉导致重复退分（评审 P0-1）。
--    MySQL 唯一索引允许多个 NULL，未冲正的条目不受影响。

ALTER TABLE policy_version
    DROP INDEX uk_policy_single_active,
    DROP COLUMN active_slot;

ALTER TABLE policy_version
    MODIFY COLUMN status ENUM('DRAFT', 'ACTIVE', 'RETIRED', 'SUPERSEDED')
        NOT NULL DEFAULT 'DRAFT';

UPDATE policy_version SET status = 'RETIRED' WHERE status = 'SUPERSEDED';

ALTER TABLE policy_version
    MODIFY COLUMN status ENUM('DRAFT', 'ACTIVE', 'RETIRED') NOT NULL DEFAULT 'DRAFT'
        COMMENT '政策版本状态';

ALTER TABLE policy_version
    ADD COLUMN active_slot TINYINT GENERATED ALWAYS AS (
        CASE WHEN status = 'ACTIVE' THEN 1 ELSE NULL END
    ) STORED COMMENT '数据库约束唯一生效版本',
    ADD UNIQUE KEY uk_policy_single_active (active_slot);

ALTER TABLE credit_ledger
    ADD UNIQUE KEY uk_credit_ledger_reversal_of (reversal_of);

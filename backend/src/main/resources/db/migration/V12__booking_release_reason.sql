-- The admin force-release reason is shown on the student's booking. Other settlement paths leave it
-- NULL. Audit rows keep the operator-facing record and remain the source for the audit trail.
ALTER TABLE booking
    ADD COLUMN release_reason VARCHAR(500) NULL
        COMMENT '管理员强制释放理由；其他结算为 NULL' AFTER settle_reason;

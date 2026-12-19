-- 本地账号启停；已有账号保持启用，业务记录不受影响。
ALTER TABLE auth_user
    ADD COLUMN enabled TINYINT NOT NULL DEFAULT 1 COMMENT '1 启用，0 停用' AFTER role,
    ADD CONSTRAINT chk_auth_user_enabled CHECK (enabled IN (0, 1));

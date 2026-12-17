-- 签到设备身份与短时区域二维码（SRS 7.2.2）。
-- 设备凭证只用于登录与签发区域二维码，不替代学生的登录态、预约归属与签到校验。
-- 演示设备凭证由 scripts/demo.py 在部署时随机生成并写入 .env.demo，迁移不内置任何密钥。

CREATE TABLE device (
    id VARCHAR(64) NOT NULL COMMENT '设备标识',
    device_code VARCHAR(64) NOT NULL COMMENT '设备代码（登录名）',
    zone_id VARCHAR(32) NOT NULL COMMENT '绑定区域',
    secret_hash VARCHAR(255) NOT NULL COMMENT 'PBKDF2 设备密钥摘要',
    enabled TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否启用',
    failed_attempts INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '连续登录失败次数',
    locked_until DATETIME NULL COMMENT '锁定截止时间（UTC）',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_device_code (device_code),
    KEY idx_device_zone (zone_id),
    CONSTRAINT fk_device_zone FOREIGN KEY (zone_id) REFERENCES zone (id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '签到设备（绑定唯一区域）';

CREATE TABLE device_session (
    token_hash CHAR(64) NOT NULL COMMENT '不透明设备令牌的 SHA-256',
    device_id VARCHAR(64) NOT NULL COMMENT '设备标识',
    expires_at DATETIME NOT NULL COMMENT '会话截止时间（UTC）',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '签发时间（UTC）',
    PRIMARY KEY (token_hash),
    KEY idx_device_session_device (device_id),
    KEY idx_device_session_expires (expires_at),
    CONSTRAINT fk_device_session_device FOREIGN KEY (device_id) REFERENCES device (id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '签到设备服务端会话；只存令牌哈希，登出即删除';

GRANT SELECT, INSERT, UPDATE, DELETE ON seatwise.device TO 'seatwise_app'@'%';
GRANT SELECT, INSERT, DELETE ON seatwise.device_session TO 'seatwise_app'@'%';

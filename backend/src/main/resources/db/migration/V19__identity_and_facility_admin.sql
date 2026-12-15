-- 本地账号会话、区域配额与状态、临时闭馆（UC-16、UC-10、SRS 7.2.1/7.5.5）。

ALTER TABLE zone
    ADD COLUMN capacity INT UNSIGNED NULL COMMENT '区域时段预约配额；空值按启用座位数计算' AFTER open_to,
    ADD COLUMN status ENUM('ACTIVE', 'CLOSED') NOT NULL DEFAULT 'ACTIVE' COMMENT '区域状态' AFTER capacity;

CREATE TABLE auth_user (
    id VARCHAR(64) NOT NULL COMMENT '用户标识',
    username VARCHAR(64) NOT NULL COMMENT '登录名',
    display_name VARCHAR(100) NOT NULL COMMENT '展示名',
    role ENUM('STUDENT', 'ADMIN', 'OPERATOR') NOT NULL COMMENT '角色',
    password_hash VARCHAR(255) NOT NULL COMMENT 'PBKDF2 密码摘要',
    failed_attempts INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '连续失败次数',
    locked_until DATETIME NULL COMMENT '锁定截止时间（UTC）',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_auth_user_username (username)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '本地账号（UC-16）';

CREATE TABLE auth_session (
    token_hash CHAR(64) NOT NULL COMMENT '不透明令牌的 SHA-256',
    user_id VARCHAR(64) NOT NULL COMMENT '用户标识',
    expires_at DATETIME NOT NULL COMMENT '会话截止时间（UTC）',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '签发时间（UTC）',
    PRIMARY KEY (token_hash),
    KEY idx_auth_session_user (user_id),
    KEY idx_auth_session_expires (expires_at),
    CONSTRAINT fk_auth_session_user FOREIGN KEY (user_id) REFERENCES auth_user (id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '服务端会话；只存令牌哈希，登出即删除';

CREATE TABLE zone_closure (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '闭馆区间代理主键',
    zone_id VARCHAR(32) NOT NULL COMMENT '区域',
    from_at DATETIME NOT NULL COMMENT '闭馆起点（UTC）',
    to_at DATETIME NOT NULL COMMENT '闭馆终点（UTC）',
    reason VARCHAR(500) NOT NULL COMMENT '闭馆理由',
    created_by VARCHAR(64) NOT NULL COMMENT '操作者',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（UTC）',
    PRIMARY KEY (id),
    KEY idx_zone_closure_zone_period (zone_id, from_at, to_at),
    CONSTRAINT fk_zone_closure_zone FOREIGN KEY (zone_id) REFERENCES zone (id),
    CONSTRAINT chk_zone_closure_period CHECK (from_at < to_at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '临时闭馆区间（UC-10）';

-- 演示账号，密码均为 demo；生产部署必须替换（SRS 7.2.1）。
INSERT INTO auth_user (id, username, display_name, role, password_hash)
VALUES
    ('us_1001', 'student', '李同学', 'STUDENT',
     'pbkdf2$210000$PqXI2iFk8N9Pbif7bEx29Q==$506UIdn5OP6wWRYJBdmEkGedG8GlbV3EobltckKaCgM='),
    ('us_1002', 'student2', '王同学', 'STUDENT',
     'pbkdf2$210000$76P9GZuDiB9VtgqmbqTXww==$MzeB2SXEzPmeyCYCaethTkFcLdHMZTX59HiIy2Md+oQ='),
    ('us_2001', 'admin', '管理员', 'ADMIN',
     'pbkdf2$210000$4zkn16nCGGLRdbnq1GoF0g==$CpOHU3c/hVCEkmhhlaueDtbUf7idckN/hO/VsJXowWw='),
    ('us_3001', 'operator', '运营员', 'OPERATOR',
     'pbkdf2$210000$ysvNTldphWJ+nwQIxV7btA==$8xNvR6Ed8zL/ASS5YzmfnVypMY9g5k0PAdUB+MEixPc=');

GRANT SELECT, INSERT, UPDATE, DELETE ON seatwise.auth_user TO 'seatwise_app'@'%';
GRANT SELECT, INSERT, DELETE ON seatwise.auth_session TO 'seatwise_app'@'%';
GRANT SELECT, INSERT ON seatwise.zone_closure TO 'seatwise_app'@'%';

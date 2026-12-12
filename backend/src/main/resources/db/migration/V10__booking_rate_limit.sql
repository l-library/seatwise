-- 7.2.2：预约与签到接口按“用户 + IP”独立限流（默认 10 次/分钟）。
--
-- 固定窗口计数桶：window_start 为 epoch 秒按 60 秒对齐的窗口起点，
-- bucket_key 是维度与主体的 SHA-256（不落原始 userId / IP，长度固定）。
-- 两个维度各占一行；计数与判定在应用层完成，MySQL 行锁保证多进程共享原子性。

CREATE TABLE booking_rate_limit_bucket (
    bucket_key CHAR(64) NOT NULL COMMENT '维度+主体的 SHA-256 十六进制',
    window_start BIGINT NOT NULL COMMENT '固定窗口起点（epoch 秒，60 秒对齐）',
    hits INT UNSIGNED NOT NULL COMMENT '窗口内已记录的命中次数',
    expires_at BIGINT NOT NULL COMMENT '窗口结束（epoch 秒），供过期清理',
    PRIMARY KEY (bucket_key, window_start),
    KEY idx_booking_rate_limit_expires (expires_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '预约/签到固定窗口限流计数';

GRANT SELECT, INSERT, UPDATE, DELETE ON seatwise.booking_rate_limit_bucket TO 'seatwise_app'@'%';

-- 看板物化汇总与初始政策基线（V6）。
--
-- 对应需求：
--   7.4.4 / UC-11  看板与报表读分钟级物化汇总表，口径与 BG1–BG5 一致，≤ 2 秒
--   UC-12          没有生效政策时信用规则无处继承，这里落一版默认参数作为基线
--
-- zone_slot_metrics 由 SummaryAggregationJob 周期刷新（区域 × 30 分钟 × 日）。

CREATE TABLE zone_slot_metrics (
    zone_id VARCHAR(32) NOT NULL COMMENT '区域标识',
    slot_start DATETIME NOT NULL COMMENT '时段起点（UTC）',
    duration_minutes SMALLINT UNSIGNED NOT NULL COMMENT '时段长度（分钟）',
    booked_count INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '该时段预约数',
    used_count INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '正常结束（FINISHED）的预约数',
    no_show_count INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '爽约数',
    cancelled_count INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '取消数',
    violation_count INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '违规数（爽约 + 暂离超时）',
    computed_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '汇总时间（UTC）',
    PRIMARY KEY (zone_id, slot_start, duration_minutes),
    KEY idx_zone_slot_metrics_slot (slot_start)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT = '分钟级物化汇总：看板与报表的唯一读取来源';

GRANT SELECT, INSERT, UPDATE, DELETE ON seatwise.zone_slot_metrics TO 'seatwise_app'@'%';

-- UC-12 基线：默认 8 项参数 + 5 条计分规则分值；后续版本从这一版继承。
INSERT INTO policy_version (version, params, status, effective_at, operator, reason)
VALUES (1, '{
  "grace_period_minutes": 15,
  "max_booking_minutes": {"single": 240, "daily": 480},
  "credit_threshold": 60,
  "oversell_ratio_max": 0.05,
  "waitlist_capacity_per_slot": 20,
  "waitlist_confirm_timeout_minutes": 10,
  "credit_priority_tiers": [
    {"min_score": 95, "advance_booking_hours": 72},
    {"min_score": 85, "advance_booking_hours": 48}
  ],
  "peak_rotation_interval_minutes": 120,
  "credit_rule_deltas": {
    "R_NO_SHOW": -5,
    "R_AWAY_TIMEOUT": -2,
    "R_CHECK_OUT": 1,
    "R_SESSION_END": 0,
    "R_USER_CANCEL": 0
  }
}', 'ACTIVE', UTC_TIMESTAMP(), 'system', '初始基线：默认 8 项参数与 5 条计分规则');

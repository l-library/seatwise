-- Operational feature flags and a KTH-backed simulation history table.
-- The KTH rows are demo log data, not observed system booking logs.

CREATE TABLE feature_flag (
    id TINYINT UNSIGNED NOT NULL,
    prediction BOOLEAN NOT NULL,
    waitlist BOOLEAN NOT NULL,
    oversell BOOLEAN NOT NULL,
    llm BOOLEAN NOT NULL,
    version BIGINT UNSIGNED NOT NULL,
    reason VARCHAR(500) NOT NULL,
    updated_by VARCHAR(64) NOT NULL,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT = '运行时功能开关；单行 id=1';

INSERT INTO feature_flag
    (id, prediction, waitlist, oversell, llm, version, reason, updated_by)
VALUES (1, TRUE, TRUE, FALSE, FALSE, 1, '初始开关', 'system');

GRANT SELECT, INSERT, UPDATE ON seatwise.feature_flag TO 'seatwise_app'@'%';
GRANT SELECT ON seatwise.feature_flag TO 'seatwise_ro'@'%';

CREATE TABLE simulation_history_log (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    slot_start DATETIME NOT NULL,
    zone_id VARCHAR(32) NOT NULL,
    capacity DECIMAL(8, 2) NOT NULL,
    occupied DECIMAL(8, 2) NOT NULL,
    sample_count INT UNSIGNED NOT NULL,
    source VARCHAR(32) NOT NULL,
    PRIMARY KEY (id),
    KEY idx_simulation_history_window (slot_start, zone_id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT = 'KTH 演示日志（非真实系统预约日志）';

GRANT SELECT ON seatwise.simulation_history_log TO 'seatwise_app'@'%';
GRANT SELECT ON seatwise.simulation_history_log TO 'seatwise_ro'@'%';

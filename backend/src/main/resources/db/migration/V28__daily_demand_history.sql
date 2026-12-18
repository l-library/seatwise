-- Daily demand history used by the B3 7-day ratio forecast.
-- Values are a trade-off proxy; they are not concurrent occupancy.

CREATE TABLE daily_demand_history (
    demand_date DATE NOT NULL,
    demand DOUBLE NOT NULL,
    source VARCHAR(32) NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (demand_date)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT = 'B3 日需求历史（共享的日需求背景，非实时占用）';

GRANT SELECT ON seatwise.daily_demand_history TO 'seatwise_app'@'%';
GRANT SELECT ON seatwise.daily_demand_history TO 'seatwise_ro'@'%';

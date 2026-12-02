-- Core booking schema for SRS 7.3.1/7.3.2, ADR-3, ADR-4, and ADR-5.

-- SRS 5.1 and 7.3.2: stable region identifiers support atomic seat allocation.
CREATE TABLE zone (
    id VARCHAR(32) NOT NULL COMMENT '区域编码',
    name VARCHAR(100) NOT NULL COMMENT '区域名称',
    open_from TIME NOT NULL COMMENT '每日开放起始时间',
    open_to TIME NOT NULL COMMENT '每日开放结束时间',
    PRIMARY KEY (id),
    CONSTRAINT chk_zone_open_hours CHECK (open_from < open_to)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '座位区域';

-- SRS 5.1 and 7.3.2: seat ownership is constrained to one existing zone.
CREATE TABLE seat (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '座位代理主键',
    zone_id VARCHAR(32) NOT NULL COMMENT '所属区域',
    label VARCHAR(32) NOT NULL COMMENT '区域内座位标签',
    status ENUM('ACTIVE', 'DISABLED') NOT NULL DEFAULT 'ACTIVE' COMMENT '座位可用状态',
    PRIMARY KEY (id),
    UNIQUE KEY uk_seat_zone_label (zone_id, label),
    KEY idx_seat_zone_status (zone_id, status),
    CONSTRAINT fk_seat_zone FOREIGN KEY (zone_id) REFERENCES zone (id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '区域座位';

-- SRS 5.6/5.7 and 7.3.2: unique seat/start key is the database overbooking guard.
CREATE TABLE booking (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '预约代理主键',
    user_id VARCHAR(64) NOT NULL COMMENT '预约用户标识',
    seat_id BIGINT UNSIGNED NOT NULL COMMENT '预约座位',
    slot_start DATETIME NOT NULL COMMENT '预约开始时间（UTC）',
    slot_end DATETIME NOT NULL COMMENT '预约结束时间（UTC）',
    state ENUM(
        'PENDING_CHECKIN',
        'IN_USE',
        'AWAY',
        'NO_SHOW',
        'CANCELLED',
        'FINISHED'
    ) NOT NULL COMMENT '预约状态机状态',
    settle_reason ENUM(
        'CHECK_OUT',
        'SESSION_END',
        'AWAY_TIMEOUT',
        'NO_SHOW',
        'FORCED_RELEASE',
        'USER_CANCEL'
    ) NULL COMMENT '预约结束原因；未结算时为空',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（UTC）',
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
        COMMENT '更新时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_booking_seat_slot_start (seat_id, slot_start),
    KEY idx_booking_user_state_start (user_id, state, slot_start),
    KEY idx_booking_state_slot_start (state, slot_start),
    CONSTRAINT chk_booking_slot CHECK (slot_end > slot_start),
    CONSTRAINT fk_booking_seat FOREIGN KEY (seat_id) REFERENCES seat (id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '座位预约';

-- SRS 5.4 UC-06 and 7.5.5: events retain actor and timestamp for auditability.
CREATE TABLE booking_event (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '事件代理主键',
    booking_id BIGINT UNSIGNED NOT NULL COMMENT '关联预约',
    event VARCHAR(32) NOT NULL COMMENT '状态或业务事件代码',
    actor VARCHAR(64) NOT NULL COMMENT '触发事件的用户或系统标识',
    at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '事件时间（UTC）',
    PRIMARY KEY (id),
    KEY idx_booking_event_booking_at (booking_id, at),
    CONSTRAINT fk_booking_event_booking FOREIGN KEY (booking_id) REFERENCES booking (id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '预约事件审计记录';

-- SRS 7.2.6: credit changes are append-only and idempotent.
CREATE TABLE credit_ledger (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '账本代理主键',
    user_id VARCHAR(64) NOT NULL COMMENT '信用账户用户标识',
    reason VARCHAR(32) NOT NULL COMMENT '信用变更原因代码',
    delta SMALLINT NOT NULL COMMENT '本次信用分变动',
    idempotency_key VARCHAR(128) NOT NULL COMMENT '防止重复记账的幂等键',
    at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '记账时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_credit_ledger_idempotency (idempotency_key),
    KEY idx_credit_ledger_user_at (user_id, at)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '只追加的信用账本';

-- SRS 5.7 and 7.2.6: policy revisions are immutable; one active version is enforced.
CREATE TABLE policy_version (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '政策版本代理主键',
    version INT UNSIGNED NOT NULL COMMENT '单调递增的政策版本号',
    params JSON NOT NULL COMMENT '完整政策参数快照',
    status ENUM('DRAFT', 'ACTIVE', 'SUPERSEDED') NOT NULL DEFAULT 'DRAFT' COMMENT '政策版本状态',
    active_slot TINYINT GENERATED ALWAYS AS (
        CASE WHEN status = 'ACTIVE' THEN 1 ELSE NULL END
    ) STORED COMMENT '用于数据库约束唯一生效版本',
    effective_at DATETIME NULL COMMENT '生效时间（UTC）',
    operator VARCHAR(64) NOT NULL COMMENT '创建或发布操作者',
    reason VARCHAR(500) NOT NULL COMMENT '版本变更理由',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_policy_version_number (version),
    UNIQUE KEY uk_policy_single_active (active_slot)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '不可变的治理政策版本';

-- DESIGN 4.3 / SRS 5.3 UC-18: queue positions are stable per user, zone, and slot.
CREATE TABLE waiting_list_entry (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '候补记录代理主键',
    zone_id VARCHAR(32) NOT NULL COMMENT '候补区域',
    slot_start DATETIME NOT NULL COMMENT '候补时段起点（UTC）',
    user_id VARCHAR(64) NOT NULL COMMENT '候补用户标识',
    priority INT NOT NULL DEFAULT 0 COMMENT '候补排序优先级',
    enqueued_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '入队时间（UTC）',
    status ENUM('WAITING', 'OFFERED', 'ACCEPTED', 'EXPIRED', 'CANCELLED')
        NOT NULL DEFAULT 'WAITING' COMMENT '候补状态',
    PRIMARY KEY (id),
    UNIQUE KEY uk_waiting_list_user_slot (zone_id, slot_start, user_id),
    KEY idx_waiting_list_order (zone_id, slot_start, status, priority, enqueued_at),
    CONSTRAINT fk_waiting_list_zone FOREIGN KEY (zone_id) REFERENCES zone (id)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '区域时段候补队列';

-- SRS 7.3.1: unique business/op/version key makes write retries idempotent.
CREATE TABLE idempotency (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '幂等记录代理主键',
    business_key VARCHAR(128) NOT NULL COMMENT '业务对象键',
    op VARCHAR(32) NOT NULL COMMENT '写操作代码',
    version VARCHAR(32) NOT NULL COMMENT '操作所依据的业务版本',
    result_ref VARCHAR(128) NULL COMMENT '首次执行结果引用',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '首次执行时间（UTC）',
    PRIMARY KEY (id),
    UNIQUE KEY uk_idempotency_business_op_version (business_key, op, version)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '幂等请求记录';

-- SRS 7.2.5/7.6.4 and ADR-4: prediction reads zone/time aggregates, never user or seat records.
CREATE SQL SECURITY DEFINER VIEW v_prediction_booking_activity AS
SELECT
    s.zone_id,
    b.slot_start,
    COUNT(*) AS booking_count,
    SUM(CASE WHEN b.state = 'PENDING_CHECKIN' THEN 1 ELSE 0 END) AS pending_checkin_count,
    SUM(CASE WHEN b.state = 'IN_USE' THEN 1 ELSE 0 END) AS in_use_count,
    SUM(CASE WHEN b.state = 'AWAY' THEN 1 ELSE 0 END) AS away_count,
    SUM(CASE WHEN b.state = 'NO_SHOW' THEN 1 ELSE 0 END) AS no_show_count,
    SUM(CASE WHEN b.state = 'CANCELLED' THEN 1 ELSE 0 END) AS cancelled_count,
    SUM(CASE WHEN b.state = 'FINISHED' THEN 1 ELSE 0 END) AS finished_count
FROM booking AS b
JOIN seat AS s ON s.id = b.seat_id
GROUP BY s.zone_id, b.slot_start
HAVING COUNT(DISTINCT b.user_id) >= 5;

-- SRS 7.2.5 and ADR-4: capacity is exposed as a zone-level aggregate.
CREATE SQL SECURITY DEFINER VIEW v_prediction_zone_capacity AS
SELECT
    zone_id,
    COUNT(*) AS active_seat_count
FROM seat
WHERE status = 'ACTIVE'
GROUP BY zone_id;

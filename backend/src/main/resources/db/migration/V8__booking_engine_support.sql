-- V6's baseline intentionally omits away_timeout_minutes; PolicyService reads 30 by default.
-- Historical policy snapshots are immutable and must not be backfilled by migrations.

ALTER TABLE booking
    ADD COLUMN policy_version INT UNSIGNED NULL COMMENT '预约创建时的政策版本',
    ADD COLUMN grace_period_minutes SMALLINT UNSIGNED NULL COMMENT '预约时生效的签到宽限期',
    ADD COLUMN check_in_deadline DATETIME NULL COMMENT '签到截止时间（UTC）',
    ADD COLUMN away_started_at DATETIME NULL COMMENT '开始暂离时间（UTC）';

UPDATE booking AS b
JOIN policy_version AS p ON p.status = 'ACTIVE'
SET b.policy_version = p.version,
    b.grace_period_minutes = COALESCE(
        CAST(JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.grace_period_minutes')) AS UNSIGNED),
        15
    ),
    b.check_in_deadline = DATE_ADD(
        b.slot_start,
        INTERVAL COALESCE(
            CAST(JSON_UNQUOTE(JSON_EXTRACT(p.params, '$.grace_period_minutes')) AS UNSIGNED),
            15
        ) MINUTE
    );

ALTER TABLE booking
    MODIFY COLUMN policy_version INT UNSIGNED NOT NULL COMMENT '预约创建时的政策版本',
    MODIFY COLUMN grace_period_minutes SMALLINT UNSIGNED NOT NULL COMMENT '预约时生效的签到宽限期',
    MODIFY COLUMN check_in_deadline DATETIME NOT NULL COMMENT '签到截止时间（UTC）',
    ADD CONSTRAINT fk_booking_policy_version
        FOREIGN KEY (policy_version) REFERENCES policy_version (version),
    DROP INDEX uk_booking_seat_slot_start,
    ADD COLUMN active_seat_id BIGINT UNSIGNED GENERATED ALWAYS AS (
        CASE WHEN state IN ('PENDING_CHECKIN', 'IN_USE', 'AWAY') THEN seat_id ELSE NULL END
    ) STORED COMMENT '活动预约座位键',
    ADD COLUMN active_slot_start DATETIME GENERATED ALWAYS AS (
        CASE WHEN state IN ('PENDING_CHECKIN', 'IN_USE', 'AWAY') THEN slot_start ELSE NULL END
    ) STORED COMMENT '活动预约时段键',
    ADD COLUMN active_user_id VARCHAR(64) GENERATED ALWAYS AS (
        CASE WHEN state IN ('PENDING_CHECKIN', 'IN_USE', 'AWAY') THEN user_id ELSE NULL END
    ) STORED COMMENT '活动预约用户键',
    ADD UNIQUE KEY uk_booking_active_seat_slot (active_seat_id, active_slot_start),
    ADD UNIQUE KEY uk_booking_one_active_per_user (active_user_id),
    ADD KEY idx_booking_seat_slot (seat_id, slot_start, slot_end);

ALTER TABLE idempotency
    ADD COLUMN client_key CHAR(36) NULL COMMENT '客户端重试幂等键',
    ADD UNIQUE KEY uk_idempotency_client_key (client_key);

ALTER TABLE waiting_list_entry
    ADD COLUMN slot_end DATETIME NULL COMMENT '候补时段终点（UTC）',
    ADD COLUMN offered_booking_id BIGINT UNSIGNED NULL COMMENT '待确认补位预约',
    ADD COLUMN expires_at DATETIME NULL COMMENT '补位确认截止时间（UTC）',
    MODIFY COLUMN status ENUM('WAITING', 'OFFERED', 'CONFIRMED', 'ACCEPTED', 'EXPIRED', 'CANCELLED')
        NOT NULL DEFAULT 'WAITING' COMMENT '候补状态',
    ADD CONSTRAINT fk_waiting_list_offered_booking
        FOREIGN KEY (offered_booking_id) REFERENCES booking (id);

UPDATE waiting_list_entry
SET status = 'CONFIRMED'
WHERE status = 'ACCEPTED';

UPDATE waiting_list_entry
SET slot_end = DATE_ADD(slot_start, INTERVAL 30 MINUTE)
WHERE slot_end IS NULL;

ALTER TABLE waiting_list_entry
    MODIFY COLUMN slot_end DATETIME NOT NULL COMMENT '候补时段终点（UTC）',
    MODIFY COLUMN status ENUM('WAITING', 'OFFERED', 'CONFIRMED', 'EXPIRED', 'CANCELLED')
        NOT NULL DEFAULT 'WAITING' COMMENT '候补状态';

-- Cycle-scoped AWAY/RETURN idempotency versions look up the preceding state event under the
-- booking row lock; this index keeps that locking read on one (booking_id, event) range.
ALTER TABLE booking_event
    ADD KEY idx_booking_event_booking_event_id (booking_id, event, id);

-- The anchor read locks the preceding state event; MySQL requires UPDATE privilege for locking
-- reads even though this table only receives INSERTs. Existing SELECT, INSERT grants stay intact.
GRANT UPDATE ON seatwise.booking_event TO 'seatwise_app'@'%';

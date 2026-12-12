-- UC-18 / DESIGN 4.3: keep one active waitlist entry per user, zone and slot.
--
-- V1's uk_waiting_list_user_slot covered every status, so a user who left or
-- expired could never rejoin the same slot: the historical row still occupied
-- the key. Replace it with a generated-column unique key that only sees active
-- entries (WAITING, OFFERED). CONFIRMED, EXPIRED and CANCELLED rows stay in the
-- table as history and never revive or block a fresh enqueue.
ALTER TABLE waiting_list_entry
    DROP INDEX uk_waiting_list_user_slot;

ALTER TABLE waiting_list_entry
    ADD COLUMN active_zone_id VARCHAR(32) GENERATED ALWAYS AS (
        CASE WHEN status IN ('WAITING', 'OFFERED') THEN zone_id ELSE NULL END
    ) STORED COMMENT '活跃候补区域键',
    ADD COLUMN active_slot_start DATETIME GENERATED ALWAYS AS (
        CASE WHEN status IN ('WAITING', 'OFFERED') THEN slot_start ELSE NULL END
    ) STORED COMMENT '活跃候补时段键',
    ADD COLUMN active_user_id VARCHAR(64) GENERATED ALWAYS AS (
        CASE WHEN status IN ('WAITING', 'OFFERED') THEN user_id ELSE NULL END
    ) STORED COMMENT '活跃候补用户键';

ALTER TABLE waiting_list_entry
    ADD UNIQUE KEY uk_waiting_list_active_user_slot
        (active_zone_id, active_slot_start, active_user_id);

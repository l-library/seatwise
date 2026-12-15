USE seatwise;

CREATE USER IF NOT EXISTS 'seatwise_ro'@'%' IDENTIFIED BY 'seatwise_ro';
GRANT SELECT ON seatwise.* TO 'seatwise_ro'@'%';

CREATE TABLE IF NOT EXISTS booking (
    user_id VARCHAR(64),
    seat_id BIGINT,
    slot_start DATETIME,
    slot_end DATETIME,
    state VARCHAR(32)
);
CREATE TABLE IF NOT EXISTS credit_ledger (
    user_id VARCHAR(64),
    reason VARCHAR(32),
    delta INT
);
CREATE TABLE IF NOT EXISTS policy_version (
    version INT,
    params TEXT,
    status VARCHAR(16),
    operator VARCHAR(64),
    reason VARCHAR(500)
);
CREATE TABLE IF NOT EXISTS model_version (
    model_version VARCHAR(32),
    status VARCHAR(16)
);

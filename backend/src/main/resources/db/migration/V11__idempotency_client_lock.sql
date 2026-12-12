-- Serializes concurrent requests by client key and by (business key, op, version). The lock row is
-- also the replay mapping: the first request writes the result reference and response snapshot into
-- it, and a waiting request reads those values with a locking read after the winner commits.
CREATE TABLE idempotency_lock (
    lock_key VARCHAR(255) NOT NULL COMMENT '幂等串行化锁键',
    op VARCHAR(32) NULL COMMENT '首次操作',
    business_key VARCHAR(128) NULL COMMENT '首次业务键',
    version VARCHAR(32) NULL COMMENT '首次业务版本',
    result_ref VARCHAR(128) NULL COMMENT '首次结果引用',
    response_status SMALLINT NULL COMMENT '首次响应 HTTP 状态码',
    response_body MEDIUMTEXT NULL COMMENT '首次响应 JSON 快照',
    legacy_response BOOLEAN NOT NULL DEFAULT FALSE COMMENT '迁移前旧请求，首次响应快照缺失',
    request_actor VARCHAR(64) NULL COMMENT '首次请求 actor（仅 client alias）',
    request_fingerprint CHAR(64) NULL COMMENT '首次请求 SHA-256 指纹（仅 client alias）',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '首次加锁时间（UTC）',
    PRIMARY KEY (lock_key)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci
  COMMENT = '幂等请求串行化锁与重放映射';

-- The first successful HTTP response is stored on the idempotency row so a replay returns the
-- original status and body even after later state changes. Both are written in the same
-- transaction as the business side effects.
ALTER TABLE idempotency
    ADD COLUMN response_status SMALLINT NULL COMMENT '首次响应 HTTP 状态码' AFTER result_ref,
    ADD COLUMN response_body MEDIUMTEXT NULL COMMENT '首次响应 JSON 快照' AFTER response_status,
    ADD COLUMN legacy_response BOOLEAN NOT NULL DEFAULT FALSE
        COMMENT '迁移前旧请求，首次响应快照缺失' AFTER response_body;

-- Only rows that already existed when this migration ran can be legacy. They predate response
-- snapshots, so their missing status/body is reported as unavailable instead of being invented.
-- Rows inserted later keep the default false.
UPDATE idempotency
SET legacy_response = TRUE
WHERE response_status IS NULL OR response_body IS NULL;

-- Before V8 policy activation stored only the business key, and the business key of an ACTIVATE
-- request is its Idempotency-Key. Reuse it as the client key so an old retry replays instead of
-- colliding with the old row. This is deliberately conditional: if another row already owns that
-- client key, leave the legacy row unaliased rather than create a second owner. If the same key
-- was recorded for several versions, only the earliest row is aliased. Old rows have no response
-- snapshot; that limitation is reported, not filled with an invented body.
UPDATE idempotency legacy
JOIN (
    SELECT business_key, MIN(id) AS id
    FROM idempotency
    WHERE op = 'ACTIVATE' AND client_key IS NULL
    GROUP BY business_key
) first_row ON first_row.id = legacy.id
LEFT JOIN idempotency occupied ON occupied.client_key = legacy.business_key
SET legacy.client_key = legacy.business_key
WHERE occupied.id IS NULL;

-- Existing rows predate the lock mapping. Backfill both aliases. Their response snapshot stays
-- NULL because the first body was never persisted; the HTTP layer reports that limitation
-- explicitly instead of inventing a new "first" response.
INSERT INTO idempotency_lock
    (lock_key, op, business_key, version, result_ref, response_status, response_body, legacy_response)
SELECT CONCAT('client:', client_key), op, business_key, version, result_ref,
       response_status, response_body, legacy_response
FROM idempotency
WHERE client_key IS NOT NULL
ON DUPLICATE KEY UPDATE
    op = VALUES(op),
    business_key = VALUES(business_key),
    version = VALUES(version),
    result_ref = VALUES(result_ref),
    response_status = VALUES(response_status),
    response_body = VALUES(response_body),
    legacy_response = VALUES(legacy_response);

INSERT INTO idempotency_lock
    (lock_key, op, business_key, version, result_ref, response_status, response_body, legacy_response)
SELECT CONCAT('business:', CHAR_LENGTH(business_key), ':', business_key, ':', op, ':', version),
       op, business_key, version, result_ref, response_status, response_body, legacy_response
FROM idempotency
ON DUPLICATE KEY UPDATE
    op = VALUES(op),
    business_key = VALUES(business_key),
    version = VALUES(version),
    result_ref = VALUES(result_ref),
    response_status = VALUES(response_status),
    response_body = VALUES(response_body),
    legacy_response = VALUES(legacy_response);

-- Runtime calls only select/insert/update the lock row; no delete is needed in production.
GRANT SELECT, INSERT, UPDATE ON seatwise.idempotency_lock TO 'seatwise_app'@'%';

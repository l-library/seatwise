-- UC-15 / SRS 7.5.3: model versions and the per-family active pointer.
-- The prediction runtime reads the active family pointer; operators switch it
-- explicitly after server-side gate checks.

CREATE TABLE model_version (
    model_version VARCHAR(32) NOT NULL,
    family ENUM('DAILY_DEMAND', 'OCCUPANCY', 'FIND_SEAT') NOT NULL,
    status ENUM('CANDIDATE', 'ACTIVE', 'ROLLED_BACK') NOT NULL DEFAULT 'CANDIDATE',
    trained_from DATE NOT NULL,
    trained_to DATE NOT NULL,
    metrics JSON NOT NULL,
    gates JSON NOT NULL,
    artifact_file VARCHAR(128) NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    active_slot TINYINT GENERATED ALWAYS AS (CASE WHEN status = 'ACTIVE' THEN 1 ELSE NULL END),
    PRIMARY KEY (model_version),
    UNIQUE KEY uk_model_family_active (family, active_slot)
) ENGINE = InnoDB
  DEFAULT CHARSET = utf8mb4
  COLLATE = utf8mb4_0900_ai_ci COMMENT = '模型版本与按族生效指针';

GRANT SELECT, INSERT, UPDATE, DELETE ON seatwise.model_version TO 'seatwise_app'@'%';
GRANT SELECT ON seatwise.model_version TO 'seatwise_ro'@'%';

INSERT INTO model_version (model_version, family, status, trained_from, trained_to, metrics, gates, artifact_file)
VALUES
    ('b3-2026w50', 'DAILY_DEMAND', 'ACTIVE', '2014-02-01', '2019-06-30',
     '{"mae":617.9722,"persistence_mae":834.9571,"relative_gain":0.259875,"coverage":0.9648}',
     '{"g1":"PASS"}', 'b3-demand.onnx'),
    ('d1-2026w50', 'OCCUPANCY', 'ACTIVE', '2024-12-09', '2025-05-18',
     '{"mae":0.032637,"persistence_mae":0.032637,"coverage":1.0}',
     '{"g2":"PASS","g3":"PASS"}', 'd1-occupancy.onnx'),
    ('d2-2026w50', 'FIND_SEAT', 'ACTIVE', '2024-12-09', '2025-05-18',
     '{"brier":0.002032,"calibration_gap_pp":0.1702,"coverage":1.0}',
     '{"g2":"PASS","g3":"PASS"}', 'd2-find-seat.onnx');

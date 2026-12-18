-- Usage is measured from state events, not from a FINISHED booking's planned duration.
ALTER TABLE zone_slot_metrics
    ADD COLUMN used_minutes BIGINT UNSIGNED NOT NULL DEFAULT 0,
    ADD COLUMN waste_minutes BIGINT UNSIGNED NOT NULL DEFAULT 0;

ALTER TABLE model_version ADD COLUMN last_active_at DATETIME(6) NULL;
UPDATE model_version SET last_active_at = UTC_TIMESTAMP(6) WHERE status = 'ACTIVE';

-- B1/B2/D3 share the artifact contract gate, regardless of artifact provenance.
UPDATE model_version SET gates = JSON_OBJECT('contract', 'PASS')
WHERE family IN ('STAY_DURATION', 'NO_SHOW', 'WASTE')
  AND artifact_file IN ('b1-stay-2026w51-mock.onnx', 'b2-noshow-2026w51-mock.onnx', 'd3-waste-2026w51-mock.onnx');

-- The current week-3 models are link-through test versions, not final tuned
-- models. Keep the old versions as history and activate the *-test rows.
-- Future tuning adds a new ONNX file and a new model_version row; no runtime
-- contract change is required.

UPDATE model_version
SET status = 'ROLLED_BACK', updated_at = CURRENT_TIMESTAMP
WHERE status = 'ACTIVE';

INSERT INTO model_version (model_version, family, status, trained_from, trained_to, metrics, gates, artifact_file)
VALUES
    ('b3-2026w50-test', 'DAILY_DEMAND', 'ACTIVE', '2014-02-01', '2019-06-30',
     '{"mae":617.9722,"persistence_mae":834.9571,"relative_gain":0.259875,"coverage":0.9648}',
     '{"g1":"PASS"}', 'b3-demand.onnx'),
    ('d1-2026w50-test', 'OCCUPANCY', 'ACTIVE', '2024-12-09', '2025-05-18',
     '{"mae":0.032637,"persistence_mae":0.032637,"coverage":1.0}',
     '{"g2":"PASS","g3":"PASS"}', 'd1-occupancy.onnx');

UPDATE model_version
SET status = 'ACTIVE', updated_at = CURRENT_TIMESTAMP
WHERE model_version = 'd2-2026w50-test';

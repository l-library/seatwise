-- W3 tuned candidates and explicit persistence baselines for version switching.
-- Persistence rows carry metrics.baseline=true; ModelService permits them as
-- comparison/rollback artifacts while candidate release gates remain strict.

UPDATE model_version
SET status = 'ROLLED_BACK', updated_at = CURRENT_TIMESTAMP
WHERE status = 'ACTIVE';

INSERT INTO model_version
    (model_version, family, status, trained_from, trained_to, metrics, gates, artifact_file)
VALUES
    ('b3-2026w51', 'DAILY_DEMAND', 'ACTIVE', '2014-02-01', '2018-08-31',
     '{"p50_mae":336.7433,"persistence_mae":834.9571,"relative_gain":0.596694,"p50_coverage":0.4752,"p90_coverage":0.9109,"coverage":0.9648}',
     '{"g1":"PASS"}', 'b3-demand-2026w51.onnx'),
    ('b3-2026w51-persistence', 'DAILY_DEMAND', 'CANDIDATE', '2014-02-01', '2018-08-31',
     '{"p50_mae":834.9571,"persistence_mae":834.9571,"relative_gain":0.0,"p90_coverage":0.6205,"baseline":true}',
     '{"g1":"FAIL"}', 'b3-demand-persistence.onnx'),
    ('d1-2026w51', 'OCCUPANCY', 'ACTIVE', '2024-12-09', '2025-05-18',
     '{"mae":0.020385,"persistence_mae":0.029924,"relative_gain":0.318788,"p50_coverage":0.8041,"p90_coverage":0.9542,"coverage":0.9648}',
     '{"g2":"PASS","g3":"PASS"}', 'd1-occupancy-2026w51.onnx'),
    ('d1-2026w51-persistence', 'OCCUPANCY', 'CANDIDATE', '2024-12-09', '2025-05-18',
     '{"mae":0.029924,"persistence_mae":0.029924,"relative_gain":0.0,"p90_coverage":0.7885,"baseline":true}',
     '{"g2":"PASS","g3":"PASS"}', 'd1-occupancy-persistence.onnx'),
    ('d2-2026w51', 'FIND_SEAT', 'ACTIVE', '2024-12-09', '2025-05-18',
     '{"brier":0.015036,"brier_constant":0.040617,"calibration_gap_pp":0.8515,"coverage":0.9648,"auc":0.9901}',
     '{"g2":"PASS","g3":"PASS"}', 'd2-find-seat-2026w51.onnx'),
    ('d2-2026w51-persistence', 'FIND_SEAT', 'CANDIDATE', '2024-12-09', '2025-05-18',
     '{"brier":0.040622,"brier_constant":0.040617,"baseline":true}',
     '{"g2":"FAIL","g3":"PASS"}', 'd2-find-seat-persistence.onnx');

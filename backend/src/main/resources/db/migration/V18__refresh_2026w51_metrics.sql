-- Refresh 2026w51 metrics after the full GPU retrain with leak-free D1 split,
-- D2 per-zone calibration and region-level calibration gate.

UPDATE model_version
SET metrics = '{"mae":0.019710,"persistence_mae":0.029924,"relative_gain":0.341331,"p50_coverage":0.7786,"p90_coverage":0.9136,"coverage":0.9648}',
    gates = '{"g2":"PASS","g3":"PASS"}',
    updated_at = CURRENT_TIMESTAMP
WHERE model_version = 'd1-2026w51';

UPDATE model_version
SET metrics = '{"brier":0.014837,"brier_constant":0.040617,"calibration_gap_pp":1.3599,"coverage":0.9648,"auc":0.9874,"by_zone_calibration_gap_pp":{"KTH Library":3.46,"Newton":1.64,"North Gallery":2.02,"South Gallery":0.87,"South-East Gallery":3.65,"Ångdomen":0.90}}',
    gates = '{"g2":"PASS","g3":"PASS"}',
    updated_at = CURRENT_TIMESTAMP
WHERE model_version = 'd2-2026w51';

UPDATE model_version
SET metrics = '{"brier":0.040621,"brier_constant":0.040617,"baseline":true}',
    gates = '{"g2":"FAIL","g3":"PASS"}',
    updated_at = CURRENT_TIMESTAMP
WHERE model_version = 'd2-2026w51-persistence';

-- Replace the default v2 pointer while preserving an operator-selected active version.
START TRANSACTION;

UPDATE model_version
SET status = 'ROLLED_BACK', updated_at = CURRENT_TIMESTAMP
WHERE family = 'ZONE_FORECAST_7D' AND model_version = 'zone-7d-v2' AND status = 'ACTIVE';

INSERT INTO model_version
    (model_version, family, status, trained_from, trained_to, metrics, gates, artifact_file)
VALUES
    ('zone-7d-v3', 'ZONE_FORECAST_7D', IF(ROW_COUNT() = 1, 'ACTIVE', 'CANDIDATE'),
     '2024-12-09', '2025-04-15', '{"feature_contract":"hourly_7d_v2","zones":["KTH Library","Newton","North Gallery","South Gallery","South-East Gallery","Ångdomen"],"occupancy_method":"direct_hourly_transformer","probability_source_version":"zone-7d-v2","threshold":0.8,"calibration_method":"regional_monotone_beta_log_loss","test_rows":22131,"baseline":"past_28_days_same_hour_mean","mae":0.11975223,"baseline_mae":0.12597504,"p50_coverage":0.88694591,"p90_coverage":0.95657675,"p90_pinball":0.0215014,"brier":0.02057533,"constant_brier":0.02289606,"calibration_error":0.02138019,"max_zone_or_horizon_calibration_error":0.04139212,"onnx_max_abs_error":2.384185791015625e-07}', '{"g2":"PASS","g3":"PASS"}', 'zone-forecast-7d-v3.onnx');

COMMIT;

-- Keep the hourly history baseline when the occupancy residual is zero.
UPDATE model_version
SET status = 'ROLLED_BACK', updated_at = CURRENT_TIMESTAMP
WHERE family = 'ZONE_FORECAST_7D' AND status = 'ACTIVE';

INSERT INTO model_version
    (model_version, family, status, trained_from, trained_to, metrics, gates, artifact_file)
VALUES
    ('zone-7d-v2', 'ZONE_FORECAST_7D', 'ACTIVE', '2024-12-09', '2025-06-29',
     '{"feature_contract":"hourly_7d_v1","zones":["KTH Library","Newton","North Gallery","South Gallery","South-East Gallery","Ångdomen"],"occupancy_method":"weekday_hour_mean_plus_quantile_residual","threshold":0.8,"calibration_method":"regional_monotone_beta_log_loss","test_rows":22131,"mae":0.126389,"baseline_mae":0.129930,"brier":0.020575,"constant_brier":0.022896,"calibration_error":0.021380,"p50_coverage":0.891284,"p90_coverage":0.969183,"onnx_max_abs_error":0.000001}',
     '{"g2":"PASS","g3":"PASS"}', 'zone-forecast-7d-v2.onnx');

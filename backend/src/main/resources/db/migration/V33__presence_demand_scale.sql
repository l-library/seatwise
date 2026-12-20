-- Keep the ONNX artifact immutable; version the presence-input transform separately.
-- Reference and held-out gates are reproduced by scripts/check_weekly_demand_scale.py.
SET @activate_presence_demand = (
    SELECT COUNT(*) FROM model_version
    WHERE model_version = 'b3-7d-2026w51' AND status = 'ACTIVE'
);

UPDATE model_version
SET status = 'ROLLED_BACK', updated_at = CURRENT_TIMESTAMP
WHERE model_version = 'b3-7d-2026w51' AND status = 'ACTIVE';

INSERT INTO model_version
    (model_version, family, status, trained_from, trained_to, metrics, gates, artifact_file)
VALUES
    ('b3-7d-presence-v1', 'DAILY_DEMAND_7D',
     IF(@activate_presence_demand = 1, 'ACTIVE', 'CANDIDATE'), '2014-02-01', '2018-08-31',
     '{"input_transform":"mean_normalize","input_reference_demand":3188.109375,"p50_mae_ratio":0.375294,"persistence_mae_ratio":0.524968,"relative_gain":0.241166,"p50_coverage":0.683502,"p90_coverage":0.801347,"test_rows":297}',
     '{"g1":"PASS"}', 'b3-demand-7d-2026w51.onnx');

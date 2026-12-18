-- Week 5: B3-7D is a separate family because its output contract is [7, 2] ratios
-- rather than the legacy one-day [2] demand counts.

ALTER TABLE model_version
    MODIFY COLUMN family ENUM(
        'DAILY_DEMAND', 'DAILY_DEMAND_7D', 'OCCUPANCY', 'FIND_SEAT',
        'STAY_DURATION', 'NO_SHOW', 'WASTE'
    ) NOT NULL;

INSERT INTO model_version
    (model_version, family, status, trained_from, trained_to, metrics, gates, artifact_file)
VALUES
    ('b3-7d-2026w51', 'DAILY_DEMAND_7D', 'ACTIVE', '2014-02-01', '2018-08-31',
     '{"p50_mae_ratio":0.245524,"persistence_mae_ratio":0.524968,"relative_gain":0.505381,"relative_gain_weekly":0.332581,"p50_coverage":0.658009,"p90_coverage":0.878788,"h1_relative_gain":0.453277,"h7_relative_gain":0.223133}',
     '{"g1":"PASS"}', 'b3-demand-7d-2026w51.onnx');

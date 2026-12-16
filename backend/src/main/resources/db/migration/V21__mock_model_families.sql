-- Week 4 model-side contract. B1/B2/D3 are assumption/mock versions until labelled
-- booking data is available. The mock artifacts use the same input/output contract
-- as future trained versions.

ALTER TABLE model_version
    MODIFY COLUMN family ENUM(
        'DAILY_DEMAND', 'OCCUPANCY', 'FIND_SEAT',
        'STAY_DURATION', 'NO_SHOW', 'WASTE'
    ) NOT NULL;

INSERT INTO model_version
    (model_version, family, status, trained_from, trained_to, metrics, gates, artifact_file)
VALUES
    ('b1-stay-2026w51-mock', 'STAY_DURATION', 'ACTIVE', '2024-12-09', '2025-05-18',
     '{"assumption_only":true,"mock":true,"median_stay_minutes":73.5,"mean_stay_minutes":76.8}',
     '{}', 'b1-stay-2026w51-mock.onnx'),
    ('b2-noshow-2026w51-mock', 'NO_SHOW', 'ACTIVE', '2024-12-09', '2025-05-18',
     '{"assumption_only":true,"mock":true,"no_show_rate":0.12}',
     '{}', 'b2-noshow-2026w51-mock.onnx'),
    ('d3-waste-2026w51-mock', 'WASTE', 'ACTIVE', '2024-12-09', '2025-05-18',
     '{"assumption_only":true,"mock":true}',
     '{}', 'd3-waste-2026w51-mock.onnx'),
    ('b3-2026w51-mock', 'DAILY_DEMAND', 'CANDIDATE', '2014-02-01', '2018-08-31',
     '{"assumption_only":true,"mock":true}',
     '{}', 'b3-demand-2026w51-mock.onnx'),
    ('d1-2026w51-mock', 'OCCUPANCY', 'CANDIDATE', '2024-12-09', '2025-05-18',
     '{"assumption_only":true,"mock":true}',
     '{}', 'd1-occupancy-2026w51-mock.onnx'),
    ('d2-2026w51-mock', 'FIND_SEAT', 'CANDIDATE', '2024-12-09', '2025-05-18',
     '{"assumption_only":true,"mock":true}',
     '{}', 'd2-find-seat-2026w51-mock.onnx');

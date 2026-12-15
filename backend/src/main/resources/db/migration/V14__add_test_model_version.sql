-- A same-content candidate version used to verify that switching the active
-- FIND_SEAT pointer actually loads the artifact selected by the row.

INSERT INTO model_version (model_version, family, status, trained_from, trained_to, metrics, gates, artifact_file)
VALUES
    ('d2-2026w50-test', 'FIND_SEAT', 'CANDIDATE', '2024-12-09', '2025-05-18',
     '{"brier":0.002032,"calibration_gap_pp":0.1702,"coverage":1.0}',
     '{"g2":"PASS","g3":"PASS"}', 'd2-find-seat-test.onnx');

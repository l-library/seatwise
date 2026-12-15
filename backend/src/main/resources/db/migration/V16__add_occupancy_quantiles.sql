-- D1 occupancy outputs carry two quantiles; D2 rows keep the probability.
-- Rows are distinguishable by family through model_version and by which
-- columns are populated.
ALTER TABLE occupancy_prediction
    ADD COLUMN p50 DECIMAL(5, 4) NULL COMMENT 'D1 P50 利用率；D2 行为 NULL' AFTER probability,
    ADD COLUMN p90 DECIMAL(5, 4) NULL COMMENT 'D1 P90 利用率；D2 行为 NULL' AFTER p50;

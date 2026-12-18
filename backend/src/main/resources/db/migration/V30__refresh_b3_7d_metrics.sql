-- B3-7D eval-mode metrics after the review fix. V29 is intentionally left as
-- the original creation migration; metrics refreshes stay append-only.

UPDATE model_version
SET metrics = '{"p50_mae_ratio":0.296707,"persistence_mae_ratio":0.524968,"relative_gain":0.400296,"relative_gain_weekly":0.192068,"p50_coverage":0.671477,"p90_coverage":0.925445,"h1_relative_gain":0.384852,"h7_relative_gain":-0.001812}',
    updated_at = CURRENT_TIMESTAMP
WHERE model_version = 'b3-7d-2026w51';

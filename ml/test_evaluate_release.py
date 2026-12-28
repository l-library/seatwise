import numpy as np
import pandas as pd
import pytest

from evaluate_release import d2_inputs, describe, evaluate, score, weekly_infer
from pipeline import PipelineInputError


def sample():
    return pd.DataFrame({
        "target": [0., .5, 1.], "p50": [0., .4, .9], "p90": [0., .8, 1.],
        "probability": [.9, .8, .2], "probability_baseline": [.5, .5, .5],
        "baseline": [0., .5, 1.], "history_probability": [1., 1., 0.],
        "zone": ["East", "East", "East"], "horizon": [1, 1, 2],
        "origin": pd.to_datetime(["2025-05-20", "2025-05-20", "2025-05-21"]),
        "target_time": pd.to_datetime(["2025-05-20T08:00", "2025-05-20T12:00", "2025-05-20T12:00"]),
    })


def test_scores_use_fixed_baseline_and_distinguish_ties_from_coverage():
    result = score(sample())
    assert result["n"] == 3
    assert result["mae"] == pytest.approx(.2 / 3)
    assert result["baseline_mae"] == 0
    assert result["mae_relative_improvement"] is None
    assert result["brier"] == pytest.approx(.09 / 3)
    assert result["baseline_brier"] == .25
    assert result["test_prevalence_oracle_brier"] == pytest.approx(2 / 9)
    assert result["p50"]["strict_coverage"] == 0
    assert result["p50"]["inclusive_coverage"] == pytest.approx(1 / 3)
    assert result["p50"]["tie_fraction"] == pytest.approx(1 / 3)
    assert result["p90"]["pinball"] == pytest.approx(.03 / 3)
    assert sum(item["n"] for item in result["reliability"]) == 3
    assert result["history_baseline_brier"] == 0
    assert score(sample().iloc[:0]) == {"n": 0}


@pytest.mark.parametrize("column,value", [("probability", 1.1), ("p90", .1), ("target", np.nan)])
def test_invalid_model_or_data_values_fail_instead_of_reporting_metrics(column, value):
    frame = sample()
    frame.loc[2, column] = value
    with pytest.raises(PipelineInputError):
        score(frame)


def test_group_counts_and_target_overlap_are_not_reported_as_independent_samples():
    result = describe(sample(), np.array([True, True, False]))
    assert result["sampling"]["unique_origins"] == 2
    assert result["sampling"]["unique_zone_target_times"] == 2
    assert result["sampling"]["max_target_repeats"] == 2
    assert result["non_overlapping_targets"]["n"] == 2
    assert result["by_clock_period"]["08-12"]["n"] == 1
    assert result["by_clock_period"]["12-18"]["n"] == 2
    assert result["by_zone_horizon"]["East"]["2"]["n"] == 1
    assert result["by_actual_load"]["ge_0.8"]["free_proxy_rate"] == 0


def test_d2_heads_keep_horizon_major_alignment_capacity_and_full_paths():
    quantiles = np.array([[[.1, .2], [.3, .4]], [[.5, .6], [.7, .8]]], dtype=np.float32)
    target = np.arange(2 * 2 * 9, dtype=np.float32).reshape(2, 2, 9)
    zone = np.array([[1, 0, .5], [0, 1, 1.]], dtype=np.float32)
    raw_path = quantiles - .01
    inputs = d2_inputs(quantiles, target, zone, raw_path)
    np.testing.assert_allclose(inputs["d1_quantiles"], [[.1, .2], [.5, .6], [.3, .4], [.7, .8]])
    np.testing.assert_allclose(inputs["seat_context"][:, :3], [[50, 45, 40], [100, 50, 40],
                                                              [50, 35, 30], [100, 30, 20]], atol=1e-5)
    np.testing.assert_array_equal(inputs["target_features"], target[[0, 1, 0, 1], [0, 0, 1, 1]])
    np.testing.assert_array_equal(inputs["zone_features"], [[1, 0], [0, 1], [1, 0], [0, 1]])
    np.testing.assert_array_equal(inputs["d1_path"], raw_path[[0, 1, 0, 1]])


def test_weekly_batch_padding_retains_all_rows_including_incomplete_last_block():
    class RowScorer:
        def run(self, outputs, inputs):
            return [inputs["features"][:, :, :3]]

    features = np.arange(337 * 24, dtype=np.float32).reshape(337, 24)
    prediction = weekly_infer(RowScorer(), features)
    assert prediction.shape == (337, 3)
    np.testing.assert_array_equal(prediction, features[:, :3])


def test_evaluation_refuses_to_write_into_raw_data(tmp_path):
    with pytest.raises(PipelineInputError, match="outside artifacts and raw data"):
        evaluate(tmp_path, tmp_path / "reports")
    assert not (tmp_path / "reports").exists()

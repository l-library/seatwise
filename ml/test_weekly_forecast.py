import json
from pathlib import Path

import numpy as np
import pandas as pd
import pytest

from pipeline import PipelineInputError
from weekly_forecast import ARTIFACT, calibrated_probability, export, features

ROOT = Path(__file__).resolve().parent


def test_python_java_feature_contract_is_identical():
    fixture = json.loads((ROOT.parent / "backend/src/test/resources/weekly-feature-parity.json").read_text())
    history = np.asarray([[(day * 24 + hour) % 101 / 100 for hour in range(24)] for day in range(28)])
    for day, hour in fixture["missing"]:
        history[day, hour] = np.nan
    result = features(history, pd.Timestamp(fixture["start"]), fixture["zone"], fixture["zones"])
    for index, expected in fixture["rows"].items():
        np.testing.assert_allclose(result[int(index)], expected, atol=1e-6, rtol=0)
    assert result.shape == (168, 24)


def test_missing_is_not_zero_but_observed_zero_is_valid():
    with pytest.raises(PipelineInputError):
        features(np.full((28, 24), np.nan), pd.Timestamp("2025-01-01"), "Newton", ["Newton"])
    result = features(np.zeros((28, 24)), pd.Timestamp("2025-01-01"), "Newton", ["Newton"])
    assert np.isfinite(result).all()
    np.testing.assert_array_equal(result[:, 13:15], 1)
    np.testing.assert_array_equal(result[:, :7], 0)


def test_closed_mask_excludes_only_known_closed_cells_not_unobserved_gaps():
    history = np.full((28, 24), .4)
    expected = np.ones_like(history, dtype=bool)
    history[::7] = np.nan
    expected[::7] = False
    result = features(history, pd.Timestamp("2025-01-06"), "Newton", ["Newton"], expected)
    assert np.isfinite(result).all()
    assert np.any(result[:, 15] == 0)
    history[1:6] = np.nan
    with pytest.raises(PipelineInputError):
        features(history, pd.Timestamp("2025-01-06"), "Newton", ["Newton"], expected)


def test_zero_residual_keeps_busy_and_quiet_baselines_after_export(tmp_path):
    import onnxruntime as ort
    from sklearn.ensemble import GradientBoostingRegressor
    from sklearn.linear_model import LogisticRegression
    from sklearn.pipeline import make_pipeline

    history = np.full((28, 24), .15)
    history[:, 11:14] = .9
    inputs = features(history, pd.Timestamp("2026-11-22"), "KTH Library", ["KTH Library"])
    residual_model = GradientBoostingRegressor(n_estimators=1).fit(inputs, np.zeros(168))
    classifier = make_pipeline(LogisticRegression()).fit(inputs, inputs[:, 2] < .8)
    # A zero correction must preserve the time-of-week baseline, not collapse to a constant.
    export([residual_model, residual_model], [0, 0], classifier, np.array([[1, 1, 0], [1, 1, 0]]),
           inputs.shape[1], tmp_path / ARTIFACT)
    options = ort.SessionOptions()
    options.intra_op_num_threads = 1
    session = ort.InferenceSession(str(tmp_path / ARTIFACT), options)
    prediction = session.run(None, {"features": inputs[None]})[0][0]
    np.testing.assert_allclose(prediction[:, 0], inputs[:, 2], atol=1e-6)
    np.testing.assert_allclose(prediction[:, 1], inputs[:, 2], atol=1e-6)
    assert prediction[12, 0] > prediction[2, 0] + .5


def test_published_model_follows_nonzero_busy_history():
    root = ROOT / "artifacts"
    release = root / (root / "CURRENT_RELEASE").read_text().strip()
    report = json.loads((release / "weekly_metrics.json").read_text())
    import onnxruntime as ort
    history = np.full((28, 24), .15)
    history[:, 11:14] = .9
    inputs = features(history, pd.Timestamp("2026-11-22"), "KTH Library", report["zones"])
    options = ort.SessionOptions()
    options.intra_op_num_threads = 1
    session = ort.InferenceSession(str(release / ARTIFACT), options)
    prediction = session.run(None, {"features": inputs[None]})[0][0].reshape(7, 24, 3)
    assert prediction[:, 11:14, 0].mean() > .5
    assert prediction[:, 11:14, 0].mean() > prediction[:, 2:5, 0].mean() + .3
    assert np.all(prediction[:, :, 1] >= prediction[:, :, 0])


def test_calibration_is_monotone_continuous_and_numerically_stable():
    scores = np.linspace(-100, 100, 1001)
    values = calibrated_probability(scores, [0.7, 1.2, .3])
    assert np.isfinite(values).all()
    assert np.all(np.diff(values) >= 0)
    assert np.all((values >= 0) & (values <= 1))
    assert len(np.unique(values)) > 100

import json
from pathlib import Path

import numpy as np
import pandas as pd
import pytest

from pipeline import PipelineInputError
from weekly_forecast import calibrated_probability, features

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


def test_calibration_is_monotone_continuous_and_numerically_stable():
    scores = np.linspace(-100, 100, 1001)
    values = calibrated_probability(scores, [0.7, 1.2, .3])
    assert np.isfinite(values).all()
    assert np.all(np.diff(values) >= 0)
    assert np.all((values >= 0) & (values <= 1))
    assert len(np.unique(values)) > 100

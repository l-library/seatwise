from pathlib import Path

import numpy as np
import onnxruntime as ort
import pandas as pd

import weekly_forecast
import weekly_transformer

ROOT = Path(__file__).resolve().parent


def test_published_transformer_uses_history_and_preserves_v2_probabilities():
    artifacts = ROOT / "artifacts"
    release = artifacts / (artifacts / "CURRENT_RELEASE").read_text(encoding="utf-8").strip()
    options = ort.SessionOptions()
    options.intra_op_num_threads = 1
    current = ort.InferenceSession(str(release / weekly_transformer.ARTIFACT), options)
    previous = ort.InferenceSession(str(release / weekly_forecast.ARTIFACT), options)

    history = np.full((28, 24), .2)
    history[:, 10:14] = .8
    history[0, 10] = np.nan
    expected = np.ones_like(history, dtype=bool)
    zones = ["KTH Library", "Newton", "North Gallery", "South Gallery", "South-East Gallery", "Ångdomen"]
    features = weekly_forecast.features(history, pd.Timestamp("2025-05-22"), "Newton", zones)
    packed = weekly_transformer.history_tensor(history, expected)
    histories = np.stack([packed, packed.copy()])
    histories[1, -7:, 10:14, 0] = .4
    inputs = {"features": np.stack([features, features]), "history": histories}
    prediction = current.run(["forecast"], inputs)[0]
    legacy = previous.run(["forecast"], {"features": inputs["features"]})[0]

    assert prediction.shape == (2, 168, 3)
    assert np.isfinite(prediction).all()
    assert np.all((prediction >= 0) & (prediction <= 1))
    assert np.all(prediction[..., 0] <= prediction[..., 1])
    assert np.max(np.abs(prediction[0, :, :2] - prediction[1, :, :2])) > 1e-4
    np.testing.assert_array_equal(prediction[..., 2], legacy[..., 2])
    single = current.run(["forecast"], {name: values[:1] for name, values in inputs.items()})[0]
    np.testing.assert_allclose(single, prediction[:1], atol=1e-6)

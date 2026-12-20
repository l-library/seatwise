"""Check the presence-input scale adapter against the B3-7D held-out window.

Run ml/experiments/b3_7d_quantile_data.py first, then run this with ml/.venv/bin/python.
"""

from pathlib import Path
import hashlib
import json

import numpy as np
import onnxruntime as ort

ROOT = Path(__file__).resolve().parents[1]


def normalize(sequence, reference):
    result = sequence.copy()
    demand = np.expm1(result[:, :, 0].astype(np.float64))
    result[:, :, 0] = np.log1p(demand / demand.mean(axis=1, keepdims=True) * reference)
    return result


def main():
    data = np.load(ROOT / "ml/artifacts/b3-7d-experiments/data.npz")
    dates = data["target_dates"]
    train = dates[:, -1] < np.datetime64("2018-09-01")
    test = ((dates[:, 0] >= np.datetime64("2018-09-01"))
            & (dates[:, -1] < np.datetime64("2019-07-01")))
    reference = float(data["anchor_mean"][train].mean())
    artifacts = ROOT / "ml/artifacts"
    release = artifacts / (artifacts / "CURRENT_RELEASE").read_text().strip()
    artifact = release / "b3-demand-7d-2026w51.onnx"
    options = ort.SessionOptions()
    options.intra_op_num_threads = 1
    session = ort.InferenceSession(str(artifact), options, providers=["CPUExecutionProvider"])
    sequence = data["sequence_features"][test].astype(np.float32)
    target = data["target_features"][test].astype(np.float32)

    def predict(history):
        return session.run(None, {
            "sequence": normalize(history, reference),
            "target_features": target,
            "timetable_context": np.zeros((len(history), 7), dtype=np.float32),
            "holiday_context": np.zeros((len(history), 2), dtype=np.float32),
        })[0]

    predicted = predict(sequence)
    assert predicted.shape == (len(sequence), 7, 2)
    assert np.isfinite(predicted).all()
    assert (predicted[:, :, 1] >= predicted[:, :, 0]).all()
    # Counts with the same shape but different units must produce the same ratios.
    for scale in (0.01, 0.1, 10.0, 100.0):
        scaled = sequence.copy()
        scaled[:, :, 0] = np.log1p(np.expm1(sequence[:, :, 0]) * scale)
        np.testing.assert_allclose(predict(scaled), predicted, atol=2e-5, rtol=2e-5)
    actual = data["target_ratios"][test]
    mae = np.abs(actual - predicted[:, :, 0]).mean(axis=0)
    persistence_mae = np.abs(actual - data["persistence_flat"][test]).mean(axis=0)
    relative_gain = float((1 - mae / persistence_mae).mean())
    report = {
        "model_version": "b3-7d-presence-v1",
        "artifact_file": artifact.name,
        "artifact_sha256": hashlib.sha256(artifact.read_bytes()).hexdigest(),
        "input_reference_demand": reference,
        "input_transform": "mean_normalize",
        "p50_mae_ratio": float(mae.mean()),
        "persistence_mae_ratio": float(persistence_mae.mean()),
        "relative_gain": relative_gain,
        "p50_coverage": float((actual <= predicted[:, :, 0]).mean()),
        "p90_coverage": float((actual <= predicted[:, :, 1]).mean()),
        "test_rows": int(test.sum()),
        "test_window": ["2018-09-01", "2019-06-30"],
        "horizon_relative_gain": (1 - mae / persistence_mae).tolist(),
        "scale_invariance": "PASS",
        "g1": "PASS" if relative_gain >= 0.20 else "FAIL",
    }
    print(json.dumps(report, indent=2))
    assert report["g1"] == "PASS"


if __name__ == "__main__":
    main()

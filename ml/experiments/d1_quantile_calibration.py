"""Validation-set calibration for the selected D1 autoregressive model."""

from __future__ import annotations

import json
from pathlib import Path

import numpy as np

ROOT = Path(__file__).resolve().parents[1]
OUTPUT = ROOT / "artifacts" / "d1-experiments"


def pinball(y: np.ndarray, prediction: np.ndarray, q: float) -> float:
    error = y - prediction
    return float(np.mean(np.maximum(q * error, (q - 1) * error)))


def evaluate(y: np.ndarray, p50: np.ndarray, p90: np.ndarray) -> dict:
    result = {}
    for h in range(y.shape[1]):
        result[f"h{h + 1}"] = {
            "p50_mae": float(np.mean(np.abs(y[:, h] - p50[:, h]))),
            "p50_pinball": pinball(y[:, h], p50[:, h], 0.5),
            "p90_pinball": pinball(y[:, h], p90[:, h], 0.9),
            "p50_coverage": float(np.mean(y[:, h] <= p50[:, h])),
            "p90_coverage": float(np.mean(y[:, h] <= p90[:, h])),
        }
    return result


def main() -> None:
    data = np.load(OUTPUT / "d1_ar.npz")
    val_y = data["validation_target"]
    test_y = data["test_target"]
    val_p50 = data["validation_p50"]
    val_p90 = data["validation_p90"]
    test_p50 = data["test_p50"]
    test_p90 = data["test_p90"]
    shifts_50 = np.quantile(val_y - val_p50, 0.5, axis=0)
    shifts_90 = np.quantile(val_y - val_p90, 0.9, axis=0)
    result = {
        "uncalibrated_validation": evaluate(val_y, val_p50, val_p90),
        "uncalibrated_test": evaluate(test_y, test_p50, test_p90),
        "shifts_p50": shifts_50.tolist(),
        "shifts_p90": shifts_90.tolist(),
        "calibrated_validation": evaluate(
            val_y, val_p50 + shifts_50, val_p90 + shifts_90),
        "calibrated_test": evaluate(
            test_y, test_p50 + shifts_50, test_p90 + shifts_90),
    }
    (OUTPUT / "calibration.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()

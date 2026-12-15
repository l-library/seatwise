"""Fit the selected D2 class-weighted logistic model from D1 final predictions."""

from __future__ import annotations

import json
import sys
from pathlib import Path

import numpy as np
from sklearn.linear_model import LogisticRegression
from sklearn.metrics import brier_score_loss, log_loss, roc_auc_score
from sklearn.model_selection import StratifiedKFold
from sklearn.preprocessing import StandardScaler

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))
from pipeline import _max_calibration_error

OUTPUT = ROOT / "artifacts" / "d1-experiments"
THRESHOLD = 0.80


def features(d1, prefix):
    p50 = d1[f"{prefix}_p50"]
    p90 = d1[f"{prefix}_p90"]
    target = d1[f"{prefix}_target"]
    target_features = d1[f"{prefix}_target_features"][:, :, :9]
    zone = d1[f"{prefix}_zone_features"]
    capacity = zone[:, -1] * 100.0
    rows = []
    labels = []
    for h in range(4):
        p50_h = p50[:, h]
        p90_h = p90[:, h]
        available_p50 = capacity * (1.0 - p50_h)
        available_p90 = capacity * (1.0 - p90_h)
        rows.append(np.column_stack([
            p50_h, p90_h, capacity, available_p50, available_p90, p90_h - p50_h,
            target_features[:, h, :], zone[:, :-1],
        ]))
        labels.append((target[:, h] < THRESHOLD).astype(int))
    return np.vstack(rows).astype(np.float64), np.concatenate(labels)


def metrics(labels, probability):
    probability = np.clip(probability, 1e-6, 1 - 1e-6)
    return {
        "n": int(len(labels)),
        "positive_rate": float(labels.mean()),
        "brier": float(brier_score_loss(labels, probability)),
        "brier_constant": float(labels.mean() * (1 - labels.mean())),
        "log_loss": float(log_loss(labels, probability)),
        "auc": float(roc_auc_score(labels, probability)),
        "calibration_gap_pp": float(_max_calibration_error(probability, labels) * 100),
        "mean_probability": float(probability.mean()),
    }


def main() -> None:
    d1 = np.load(OUTPUT / "final_predictions.npz")
    x_val, y_val = features(d1, "validation")
    x_test, y_test = features(d1, "test")
    scaler = StandardScaler().fit(x_val)
    scaled_val = scaler.transform(x_val)
    scaled_test = scaler.transform(x_test)
    model = LogisticRegression(class_weight={0: 1.5, 1: 1}, max_iter=2000).fit(
        scaled_val, y_val)
    # Out-of-fold scores are used to fit a one-dimensional Platt calibrator;
    # the exported graph applies the same sigmoid after the weighted logistic
    # decision function.
    oof_score = np.zeros(len(y_val))
    folds = StratifiedKFold(n_splits=5, shuffle=True, random_state=0)
    for fit_index, calibration_index in folds.split(scaled_val, y_val):
        fold_model = LogisticRegression(class_weight={0: 1.5, 1: 1}, max_iter=2000).fit(
            scaled_val[fit_index], y_val[fit_index])
        oof_score[calibration_index] = fold_model.decision_function(
            scaled_val[calibration_index])
    calibrator = LogisticRegression().fit(oof_score[:, None], y_val)
    test_score = model.decision_function(scaled_test)
    test_probability = 1.0 / (1.0 + np.exp(
        -(calibrator.coef_[0][0] * test_score + calibrator.intercept_[0])))
    result = {
        "threshold": THRESHOLD,
        "class_weight": {"0": 1.5, "1": 1},
        "validation": metrics(
            y_val, 1.0 / (1.0 + np.exp(-(calibrator.coef_[0][0] * oof_score
                                          + calibrator.intercept_[0])))),
        "test": metrics(y_test, test_probability),
        "calibration": {
            "method": "sigmoid",
            "slope": float(calibrator.coef_[0][0]),
            "intercept": float(calibrator.intercept_[0]),
        },
        "feature_names": [
            "d1_p50", "d1_p90", "capacity", "available_p50", "available_p90",
            "uncertainty", "hour_sin", "hour_cos",
            *[f"weekday_{day}" for day in range(7)],
            *[f"zone_{index}" for index in range(6)],
        ],
    }
    (OUTPUT / "d2_final_metrics.json").write_text(
        json.dumps(result, indent=2) + "\n", encoding="utf-8")
    (OUTPUT / "d2_coefficients.json").write_text(json.dumps({
        "coef": model.coef_[0].tolist(),
        "intercept": float(model.intercept_[0]),
        "mean": scaler.mean_.tolist(),
        "scale": scaler.scale_.tolist(),
        "positive_prior": float(y_val.mean()),
        "calibration_slope": float(calibrator.coef_[0][0]),
        "calibration_intercept": float(calibrator.intercept_[0]),
    }, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()

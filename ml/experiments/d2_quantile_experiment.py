"""D2 experiment: classify find-seat success from D1 quantiles and capacity."""

from __future__ import annotations

import json
from pathlib import Path

import numpy as np
from sklearn.calibration import CalibratedClassifierCV, calibration_curve
from sklearn.ensemble import HistGradientBoostingClassifier
from sklearn.linear_model import LogisticRegression
from sklearn.metrics import (
    accuracy_score,
    brier_score_loss,
    log_loss,
    roc_auc_score,
)
from sklearn.preprocessing import StandardScaler

ROOT = Path(__file__).resolve().parents[1]
OUTPUT = ROOT / "artifacts" / "d1-experiments"
THRESHOLD = 0.80


def build_xy(path: Path, split: str) -> tuple[np.ndarray, np.ndarray]:
    d1 = np.load(OUTPUT / "d1_ar_no_external.npz")
    prefix = "validation" if split == "validation" else "test"
    p50 = d1[f"{prefix}_p50"][:, 0]
    p90 = d1[f"{prefix}_p90"][:, 0]
    target = d1[f"{prefix}_target"][:, 0]
    zone = d1[f"{prefix}_zone_features"]
    capacity = zone[:, -1] * 100.0
    available_p50 = capacity * (1.0 - p50)
    available_p90 = capacity * (1.0 - p90)
    target_features = d1[f"{prefix}_target_features"]
    features = np.column_stack([
        p50, p90, capacity, available_p50, available_p90, p90 - p50,
        target_features, zone[:, :-1],
    ])
    labels = (target < THRESHOLD).astype(int)
    return features.astype(np.float64), labels


def calibration_error(y: np.ndarray, probability: np.ndarray) -> float:
    true, predicted = calibration_curve(y, probability, n_bins=10, strategy="uniform")
    return float(np.mean(np.abs(true - predicted)))


def evaluate(y: np.ndarray, probability: np.ndarray) -> dict:
    probability = np.clip(probability, 1e-6, 1 - 1e-6)
    return {
        "n": int(len(y)),
        "positive_rate": float(y.mean()),
        "brier": float(brier_score_loss(y, probability)),
        "brier_constant": float(np.mean(y) * (1 - np.mean(y))),
        "log_loss": float(log_loss(y, probability)),
        "auc": float(roc_auc_score(y, probability)),
        "accuracy_0_5": float(accuracy_score(y, probability >= 0.5)),
        "calibration_error": calibration_error(y, probability),
        "mean_probability": float(probability.mean()),
    }


def main() -> None:
    x_val, y_val = build_xy(OUTPUT / "d1_ar.npz", "validation")
    x_test, y_test = build_xy(OUTPUT / "d1_ar.npz", "test")
    scaler = StandardScaler().fit(x_val)
    x_val_scaled = scaler.transform(x_val)
    x_test_scaled = scaler.transform(x_test)
    results = {}

    weighted_logistic = LogisticRegression(
        class_weight="balanced", max_iter=2000, solver="lbfgs")
    weighted_logistic.fit(x_val_scaled, y_val)
    results["weighted_logistic"] = {
        "validation": evaluate(y_val, weighted_logistic.predict_proba(x_val_scaled)[:, 1]),
        "test": evaluate(y_test, weighted_logistic.predict_proba(x_test_scaled)[:, 1]),
    }

    calibrated = CalibratedClassifierCV(
        LogisticRegression(class_weight="balanced", max_iter=2000, solver="lbfgs"),
        method="sigmoid", cv=5)
    calibrated.fit(x_val_scaled, y_val)
    results["weighted_logistic_calibrated"] = {
        "validation": evaluate(y_val, calibrated.predict_proba(x_val_scaled)[:, 1]),
        "test": evaluate(y_test, calibrated.predict_proba(x_test_scaled)[:, 1]),
    }

    gbm = HistGradientBoostingClassifier(
        class_weight="balanced", max_iter=300, learning_rate=0.05,
        max_leaf_nodes=15, min_samples_leaf=20, l2_regularization=1.0,
        random_state=0)
    gbm.fit(x_val, y_val)
    results["weighted_gbm"] = {
        "validation": evaluate(y_val, gbm.predict_proba(x_val)[:, 1]),
        "test": evaluate(y_test, gbm.predict_proba(x_test)[:, 1]),
    }

    selected = LogisticRegression(
        class_weight={0: 1.5, 1: 1}, max_iter=2000, solver="lbfgs")
    selected.fit(x_val_scaled, y_val)
    results["selected_weight_1_5"] = {
        "validation": evaluate(y_val, selected.predict_proba(x_val_scaled)[:, 1]),
        "test": evaluate(y_test, selected.predict_proba(x_test_scaled)[:, 1]),
    }
    results["label"] = {
        "threshold": THRESHOLD,
        "definition": "find_seat_success = future_utilization < threshold",
        "class_weight": "swept; selected {0: 1.5, 1: 1}",
        "selection_basis": "validation Brier / calibration; balanced weights tested separately",
    }
    (OUTPUT / "d2_metrics.json").write_text(
        json.dumps(results, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(results, indent=2))


if __name__ == "__main__":
    main()

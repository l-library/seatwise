"""Fit the selected D2 class-weighted logistic model from D1 final predictions."""

from __future__ import annotations

import json
import sys
from pathlib import Path

import numpy as np
from sklearn.isotonic import IsotonicRegression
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
PLATT_VALIDATION_GAP_PP = 0.2


def features(d1, prefix):
    p50 = d1[f"{prefix}_p50"]
    p90 = d1[f"{prefix}_p90"]
    target = d1[f"{prefix}_target"]
    target_features = d1[f"{prefix}_target_features"][:, :, :9]
    zone = d1[f"{prefix}_zone_features"]
    capacity = zone[:, -1] * 100.0
    rows = []
    labels = []
    zone_indices = []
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
        zone_indices.append(np.argmax(zone[:, :-1], axis=1))
    return (
        np.vstack(rows).astype(np.float64),
        np.concatenate(labels),
        np.concatenate(zone_indices),
    )


def metrics(labels, probability):
    probability = np.clip(probability, 1e-6, 1 - 1e-6)
    has_both_classes = len(np.unique(labels)) > 1
    return {
        "n": int(len(labels)),
        "positive_rate": float(labels.mean()),
        "brier": float(brier_score_loss(labels, probability)),
        "brier_constant": float(labels.mean() * (1 - labels.mean())),
        "log_loss": float(log_loss(labels, probability)) if has_both_classes else None,
        "auc": float(roc_auc_score(labels, probability)) if has_both_classes else None,
        "calibration_gap_pp": float(_max_calibration_error(probability, labels) * 100),
        "mean_probability": float(probability.mean()),
    }


def metrics_by_zone(labels, probability, zone_indices, zone_names):
    result = {}
    for index, name in enumerate(zone_names):
        mask = zone_indices == index
        if mask.any():
            result[name] = metrics(labels[mask], probability[mask])
    return result


def calibrator_probability(score, calibrator):
    if calibrator["method"] == "isotonic":
        return calibrator["isotonic"].predict(score)
    return 1.0 / (1.0 + np.exp(
        -(calibrator["slope"] * score + calibrator["intercept"])))


def calibrated_probability(score, zone_indices, zone_names, global_calibrator, by_zone):
    result = np.empty(len(score))
    fallback = calibrator_probability(score, global_calibrator)
    for index, name in enumerate(zone_names):
        mask = zone_indices == index
        if mask.any():
            result[mask] = calibrator_probability(
                score[mask], by_zone.get(name, global_calibrator))
    missing = ~np.isin(zone_indices, np.arange(len(zone_names)))
    result[missing] = fallback[missing]
    return result


def calibration_table(calibrator, grid):
    return calibrator_probability(grid, calibrator).tolist()


def main() -> None:
    d1 = np.load(OUTPUT / "final_predictions.npz")
    zone_names = json.loads(
        (OUTPUT / "features.json").read_text(encoding="utf-8"))["zones"]
    x_val, y_val, zone_val = features(d1, "validation")
    x_test, y_test, zone_test = features(d1, "test")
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
    global_platt = LogisticRegression().fit(oof_score[:, None], y_val)
    global_calibration = {
        "method": "platt",
        "slope": float(global_platt.coef_[0][0]),
        "intercept": float(global_platt.intercept_[0]),
    }
    by_zone = {}
    for index, name in enumerate(zone_names):
        mask = zone_val == index
        if not mask.any() or len(np.unique(y_val[mask])) < 2:
            by_zone[name] = global_calibration
            continue
        platt = LogisticRegression().fit(oof_score[mask, None], y_val[mask])
        platt_calibration = {
            "method": "platt",
            "slope": float(platt.coef_[0][0]),
            "intercept": float(platt.intercept_[0]),
        }
        platt_probability = calibrator_probability(oof_score[mask], platt_calibration)
        platt_gap = _max_calibration_error(platt_probability, y_val[mask]) * 100
        isotonic = IsotonicRegression(out_of_bounds="clip").fit(
            oof_score[mask], y_val[mask])
        isotonic_calibration = {"method": "isotonic", "isotonic": isotonic}
        isotonic_gap = _max_calibration_error(
            isotonic.predict(oof_score[mask]), y_val[mask]) * 100
        if platt_gap > PLATT_VALIDATION_GAP_PP and isotonic_gap < platt_gap:
            by_zone[name] = isotonic_calibration
        else:
            by_zone[name] = platt_calibration
    validation_probability = calibrated_probability(
        oof_score, zone_val, zone_names, global_calibration, by_zone)
    test_score = model.decision_function(scaled_test)
    test_probability = calibrated_probability(
        test_score, zone_test, zone_names, global_calibration, by_zone)
    validation = metrics(y_val, validation_probability)
    validation["by_zone"] = metrics_by_zone(
        y_val, validation_probability, zone_val, zone_names)
    test = metrics(y_test, test_probability)
    test["by_zone"] = metrics_by_zone(
        y_test, test_probability, zone_test, zone_names)
    calibration_metadata = {}
    for name in zone_names:
        calibrator = by_zone[name]
        if calibrator["method"] == "isotonic":
            calibration_metadata[name] = {
                "method": "isotonic",
                "x": calibrator["isotonic"].X_thresholds_.tolist(),
                "y": calibrator["isotonic"].y_thresholds_.tolist(),
            }
        else:
            calibration_metadata[name] = {
                "method": "platt",
                "slope": calibrator["slope"],
                "intercept": calibrator["intercept"],
            }
    grid = np.linspace(-40.0, 40.0, 801)
    table = [calibration_table(by_zone[name], grid) for name in zone_names]
    table.append(calibration_table(global_calibration, grid))
    result = {
        "threshold": THRESHOLD,
        "class_weight": {"0": 1.5, "1": 1},
        "validation": validation,
        "test": test,
        "calibration": {
            "method": "platt_or_isotonic_per_zone",
            "platt_validation_gap_pp": PLATT_VALIDATION_GAP_PP,
            "slope": global_calibration["slope"],
            "intercept": global_calibration["intercept"],
        },
        "calibration_by_zone": calibration_metadata,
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
        "calibration_slope": global_calibration["slope"],
        "calibration_intercept": global_calibration["intercept"],
        "calibration_by_zone": calibration_metadata,
        "calibration_grid": grid.tolist(),
        "calibration_probability_table": table,
        "zone_names": zone_names,
    }, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()

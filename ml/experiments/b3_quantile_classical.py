"""Classical B3 quantile experiments (linear quantile and tree quantile)."""

from __future__ import annotations

import json
from pathlib import Path

import numpy as np
import pandas as pd
from sklearn.ensemble import HistGradientBoostingRegressor
from sklearn.linear_model import QuantileRegressor
from sklearn.preprocessing import StandardScaler

ROOT = Path(__file__).resolve().parents[1]
OUTPUT = ROOT / "artifacts" / "b3-experiments"
QUANTILES = (0.5, 0.9)


def pinball(y: np.ndarray, prediction: np.ndarray, q: float) -> float:
    error = y - prediction
    return float(np.mean(np.maximum(q * error, (q - 1) * error)))


def metrics(y: np.ndarray, p50: np.ndarray, p90: np.ndarray, persistence: np.ndarray) -> dict:
    p50 = np.asarray(p50)
    p90 = np.maximum(np.asarray(p90), p50)
    return {
        "p50_mae": float(np.mean(np.abs(y - p50))),
        "persistence_mae": float(np.mean(np.abs(y - persistence))),
        "p50_relative_improvement": float(1 - np.mean(np.abs(y - p50)) / np.mean(np.abs(y - persistence))),
        "p10_pinball": pinball(y, p50, 0.1),
        "p50_pinball": pinball(y, p50, 0.5),
        "p90_pinball": pinball(y, p90, 0.9),
        "p50_coverage": float(np.mean(y <= p50)),
        "p90_coverage": float(np.mean(y <= p90)),
        "mean_interval_width": float(np.mean(p90 - p50)),
    }


def fit_quantile_linear(train_x, train_y, quantile: float, alpha: float):
    scaler = StandardScaler()
    scaled = scaler.fit_transform(train_x)
    model = QuantileRegressor(quantile=quantile, alpha=alpha, solver="highs")
    model.fit(scaled, train_y)
    return scaler, model


def main() -> None:
    data = np.load(OUTPUT / "data.npz")
    dates = data["tabular_dates"]
    y = data["tabular_y"]
    x = data["tabular_features"]
    persistence = data["tabular_persistence"]
    train_mask = dates < np.datetime64("2017-09-01")
    validation_mask = (dates >= np.datetime64("2017-09-01")) & (dates < np.datetime64("2018-09-01"))
    test_mask = (dates >= np.datetime64("2018-09-01")) & (dates < np.datetime64("2019-07-01"))
    full_train_mask = dates < np.datetime64("2018-09-01")

    results: dict[str, dict] = {}
    for alpha in (0.0, 0.01, 0.1):
        scaler50, model50 = fit_quantile_linear(x[train_mask], y[train_mask], 0.5, alpha)
        scaler90, model90 = fit_quantile_linear(x[train_mask], y[train_mask], 0.9, alpha)
        p50_val = model50.predict(scaler50.transform(x[validation_mask]))
        p90_val = model90.predict(scaler90.transform(x[validation_mask]))
        validation = metrics(y[validation_mask], p50_val, p90_val, persistence[validation_mask])
        results[f"linear_alpha_{alpha}"] = {"validation": validation}
        print("VALIDATION linear", alpha, validation, flush=True)

    for max_iter in (150, 300, 500):
        config = dict(loss="quantile", max_iter=max_iter, learning_rate=0.05,
                      max_leaf_nodes=15, min_samples_leaf=20, l2_regularization=1.0,
                      random_state=0)
        m50 = HistGradientBoostingRegressor(quantile=0.5, **config).fit(x[train_mask], y[train_mask])
        m90 = HistGradientBoostingRegressor(quantile=0.9, **config).fit(x[train_mask], y[train_mask])
        p50_val = m50.predict(x[validation_mask])
        p90_val = m90.predict(x[validation_mask])
        validation = metrics(y[validation_mask], p50_val, p90_val, persistence[validation_mask])
        results[f"gbm_iter_{max_iter}"] = {"validation": validation}
        print("VALIDATION gbm", max_iter, validation, flush=True)

    # Refit the best validation selector by average pinball on the full
    # pre-test period and report the untouched holdout.
    def score(result: dict) -> float:
        validation = result["validation"]
        return validation["p50_pinball"] + validation["p90_pinball"]

    best_linear_name = min(
        (name for name in results if name.startswith("linear")),
        key=lambda name: score(results[name]),
    )
    best_gbm_name = min(
        (name for name in results if name.startswith("gbm")),
        key=lambda name: score(results[name]),
    )
    best_alpha = float(best_linear_name.rsplit("_", 1)[-1])
    best_iter = int(best_gbm_name.rsplit("_", 1)[-1])

    scaler50, model50 = fit_quantile_linear(x[full_train_mask], y[full_train_mask], 0.5, best_alpha)
    scaler90, model90 = fit_quantile_linear(x[full_train_mask], y[full_train_mask], 0.9, best_alpha)
    p50 = model50.predict(scaler50.transform(x[test_mask]))
    p90 = model90.predict(scaler90.transform(x[test_mask]))
    results[best_linear_name]["test"] = metrics(y[test_mask], p50, p90, persistence[test_mask])

    config = dict(loss="quantile", max_iter=best_iter, learning_rate=0.05,
                  max_leaf_nodes=15, min_samples_leaf=20, l2_regularization=1.0,
                  random_state=0)
    m50 = HistGradientBoostingRegressor(quantile=0.5, **config).fit(x[full_train_mask], y[full_train_mask])
    m90 = HistGradientBoostingRegressor(quantile=0.9, **config).fit(x[full_train_mask], y[full_train_mask])
    p50_gbm = m50.predict(x[test_mask])
    p90_gbm = m90.predict(x[test_mask])
    results[best_gbm_name]["test"] = metrics(
        y[test_mask], p50_gbm, p90_gbm, persistence[test_mask])

    (OUTPUT / "linear_metrics.json").write_text(
        json.dumps(results, indent=2) + "\n", encoding="utf-8")
    print("BEST linear", best_linear_name, results[best_linear_name]["test"], flush=True)
    print("BEST gbm", best_gbm_name, results[best_gbm_name]["test"], flush=True)


if __name__ == "__main__":
    main()

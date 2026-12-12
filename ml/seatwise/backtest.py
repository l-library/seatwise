"""Fixed-time-split backtest: MAE vs persistence, calibration, coverage."""

import json
import math

import numpy as np

from . import config, data, models


def _mae(predicted: np.ndarray, actual: np.ndarray) -> float:
    mask = ~(np.isnan(predicted) | np.isnan(actual))
    return float(np.mean(np.abs(predicted[mask] - actual[mask])))


def _b3_metrics(b3: models.B3Model) -> dict:
    built = data.build_b3_frame()
    frame = built.frame
    hold = frame[(frame.index >= config.B3_HOLDOUT[0]) & (frame.index <= config.B3_HOLDOUT[1])]
    predicted = hold[built.feature_names].to_numpy() @ b3.weights
    persistence = frame["y"].shift(1).reindex(hold.index).to_numpy()
    model_mae = _mae(predicted, hold["y"].to_numpy())
    persist_mae = _mae(persistence, hold["y"].to_numpy())
    return {
        "n": int(len(hold)),
        "window": list(config.B3_HOLDOUT),
        "mae_model": round(model_mae, 1),
        "mae_persistence": round(persist_mae, 1),
        "relative_gain": round(1 - model_mae / persist_mae, 4),
        "target_gain": 0.20,
        "zero_days_clipped": int((data.load_hkust_daily() == 0).sum()),
    }


def _d2_metrics(d2: models.D2Model, dataset: data.D2Dataset,
                split: tuple[int, int]) -> dict:
    train, valid = split
    standardized = (dataset.features - d2.mean) / d2.std
    probability = np.clip(standardized @ d2.weights + d2.bias, 0, 1)

    actual = dataset.labels[valid:]
    predicted = probability[valid:]
    actual_available = 1.0 - dataset.util_target[valid:]
    mae = float(np.mean(np.abs(predicted - actual_available)))

    # "分档校准" is judged per LOW/MEDIUM/HIGH band, not per decile: the bands are
    # what the UI renders, and three large buckets stay stable across seasons.
    bands = np.where(predicted < 0.4, "LOW", np.where(predicted < 0.7, "MEDIUM", "HIGH"))
    calibration = []
    deviations = []
    for band in ("LOW", "MEDIUM", "HIGH"):
        mask = bands == band
        if mask.sum() >= 500:
            predicted_mean = float(predicted[mask].mean())
            actual_mean = float(actual_available[mask].mean())
            calibration.append({
                "band": band,
                "n": int(mask.sum()),
                "predicted": round(predicted_mean, 4),
                "actual": round(actual_mean, 4),
            })
            deviations.append(abs(predicted_mean - actual_mean))
    decile_edges = np.quantile(predicted, np.linspace(0, 1, 11))
    decile_bins = np.clip(np.digitize(predicted, decile_edges[1:-1]), 0, 9)
    curve = []
    for index in range(10):
        mask = decile_bins == index
        if mask.sum() >= 500:
            curve.append({
                "decile": index,
                "n": int(mask.sum()),
                "predicted": round(float(predicted[mask].mean()), 4),
                "actual": round(float(actual_available[mask].mean()), 4),
            })
    kth = data.load_kth_util()
    daytime = int(np.sum((kth.util.index.hour >= config.D2_DAY_START)
                         & (kth.util.index.hour < config.D2_DAY_END)))
    possible = daytime * len(kth.zones)
    coverage_value = len(dataset.labels) / possible if possible else 0.0
    return {
        "n_test": int(len(actual)),
        "event": "seat availability = 1 - utilisation, 30 min ahead",
        "base_availability": round(float(actual_available.mean()), 4),
        "mae": round(mae, 4),
        "calibration": calibration,
        "calibration_curve": curve,
        "max_calibration_deviation": round(max(deviations), 4) if deviations else 1.0,
        "coverage": round(coverage_value, 4),
        "target_deviation": 0.05,
        "target_coverage": 0.90,
    }


def _d1_metrics(d2: models.D2Model, dataset: data.D2Dataset,
                split: tuple[int, int]) -> dict:
    train, valid = split
    standardized = (dataset.features - d2.mean) / d2.std
    weights = np.linalg.lstsq(standardized[:train], dataset.util_target[:train], rcond=None)[0]
    predicted = np.clip(standardized @ weights, 0, 1)
    persistence = dataset.lag_util
    grid = [1.0, 0.95, 0.9, 0.75, 0.5, 0.25, 0.0]
    best_alpha, best_mae = 1.0, math.inf
    for alpha in grid:
        candidate = alpha * persistence[train:valid] + (1 - alpha) * predicted[train:valid]
        score = _mae(candidate, dataset.util_target[train:valid])
        if score < best_mae:
            best_alpha, best_mae = alpha, score
    blended = best_alpha * persistence[valid:] + (1 - best_alpha) * predicted[valid:]
    model_mae = _mae(blended, dataset.util_target[valid:])
    persist_mae = _mae(persistence[valid:], dataset.util_target[valid:])
    return {
        "n_test": int(len(dataset.util_target) - valid),
        "alpha": best_alpha,
        "mae_blend": round(model_mae, 4),
        "mae_persistence": round(persist_mae, 4),
        "ratio": round(model_mae / persist_mae, 4),
        "target_ratio": 1.10,
        "note": "alpha=1 means validation preferred persistence over the ridge correction",
    }


def run() -> dict:
    b3, d2, dataset, split = models.save_models()
    kth = data.load_kth_util()
    report = {
        "model_version": config.MODEL_VERSION,
        "b3_model_version": config.B3_VERSION,
        "split": "fixed time",
        "provenance": {
            "demand": "HKUST DataSpace WiFi counts (proxy), All-Floors/Total, 2014-02..2022-05",
            "occupancy": f"KTH occupancy (proxy), 6 zones, up to {config.D2_DATA_END}",
            "kth_closure_days": kth.closure_days,
            "hkust_zero_days": int((data.load_hkust_daily() == 0).sum()),
            "b2_labels": "assumed no-show range 8-16%, no real booking labels",
            "b1_stay": "assumed 45-120 minutes",
        },
        "b3": _b3_metrics(b3),
        "d1": _d1_metrics(d2, dataset, split),
        "d2": _d2_metrics(d2, dataset, split),
        "assumptions": {
            "stay_minutes_range": list(config.B1_STAY_MINUTES),
            "no_show_rate_range": list(config.B2_NO_SHOW_RATE),
            "proxy_metric": True,
            "proxy_note": config.PROXY_NOTE,
        },
    }
    report["gates"] = {
        "g1_demand_gain": report["b3"]["relative_gain"] >= 0.20,
        "g2_30min_not_worse": report["d1"]["ratio"] <= 1.10,
        "g2_calibration": report["d2"]["max_calibration_deviation"] <= 0.05,
        "g2_coverage": report["d2"]["coverage"] >= 0.90,
    }
    report["passed"] = all(report["gates"].values())
    config.REPORT_DIR.mkdir(parents=True, exist_ok=True)
    (config.REPORT_DIR / "backtest.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    _write_markdown(report)
    return report


def _write_markdown(report: dict) -> None:
    b3, d1, d2 = report["b3"], report["d1"], report["d2"]
    lines = [
        "# Week 3 backtest",
        "",
        f"model version: {report['model_version']}",
        "",
        "## B3 daily demand",
        f"- holdout {b3['window'][0]}..{b3['window'][1]}, n={b3['n']}",
        f"- MAE model {b3['mae_model']} vs persistence {b3['mae_persistence']}",
        f"- relative gain {b3['relative_gain'] * 100:.1f}% (target >= 20%)",
        f"- zero days clipped to 1: {b3['zero_days_clipped']}",
        "",
        "## D1 30-minute occupancy",
        f"- alpha {d1['alpha']}, MAE {d1['mae_blend']} vs persistence {d1['mae_persistence']}",
        f"- ratio {d1['ratio']} (target <= 1.10)",
        "",
        "## D2 find-seat probability",
        f"- event: {d2['event']}",
        f"- MAE {d2['mae']}, base availability {d2['base_availability']}",
        f"- calibration max deviation {d2['max_calibration_deviation'] * 100:.2f} pp (target <= 5 pp)",
        f"- calibration curve deciles: {len(d2['calibration_curve'])} bins",
        f"- coverage {d2['coverage'] * 100:.1f}% (target >= 90%)",
        "",
        "## Data window",
        f"- {report['provenance']['demand']}",
        f"- {report['provenance']['occupancy']}",
        f"- KTH closure days excluded: {report['provenance']['kth_closure_days']}",
        "",
        "## Gates",
    ]
    for name, passed in report["gates"].items():
        lines.append(f"- {name}: {'PASS' if passed else 'FAIL'}")
    lines.append("")
    lines.append("B1/B2 labels come from assumed ranges, not real check-ins; outputs mark proxy metrics.")
    lines.append("B1/B2 parameters: see ml/models/b1_b2_assumptions.json.")
    (config.REPORT_DIR / "backtest.md").write_text("\n".join(lines) + "\n", encoding="utf-8")

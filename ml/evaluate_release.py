"""Evaluate frozen student-facing ONNX models without fitting or publishing models."""

from __future__ import annotations

import argparse
from datetime import datetime, timezone
import hashlib
import importlib.metadata
import json
from pathlib import Path
import subprocess
import sys
import tempfile

import numpy as np
import onnxruntime as ort
import pandas as pd

from experiments import d1_quantile_data
from pipeline import PipelineInputError, _closed_kth_dates, _max_calibration_error
import weekly_forecast
import weekly_transformer

ROOT = Path(__file__).resolve().parent
MODEL_FILES = (
    "d1-occupancy-2026w51.onnx", "d2-find-seat-2026w51.onnx",
    "d2-find-seat-persistence.onnx", weekly_forecast.ARTIFACT,
)


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def session(path):
    options = ort.SessionOptions()
    options.intra_op_num_threads = 1
    return ort.InferenceSession(str(path), options, providers=["CPUExecutionProvider"])


def infer(model, inputs, batch_size=128):
    count = len(next(iter(inputs.values())))
    return np.concatenate([
        model.run(None, {name: values[start:start + batch_size] for name, values in inputs.items()})[0]
        for start in range(0, count, batch_size)
    ])


def weekly_infer(model, features):
    # The exported tree/logistic graph scores rows independently, then reshapes to 168-hour blocks.
    count = len(features)
    padding = (-count) % 168
    padded = np.pad(features, ((0, padding), (0, 0)), mode="edge")
    return infer(model, {"features": padded.reshape(-1, 168, features.shape[1])}).reshape(-1, 3)[:count]


def d2_inputs(quantiles, target_features, zone_features, d1_path):
    count, horizons, _ = quantiles.shape
    flattened = quantiles.transpose(1, 0, 2).reshape(-1, 2)
    capacity = np.tile(zone_features[:, -1] * 100, horizons)
    p50, p90 = flattened.T
    return {
        "d1_quantiles": flattened,
        "seat_context": np.column_stack([capacity, capacity * (1 - p50), capacity * (1 - p90), p90 - p50]),
        "target_features": target_features.transpose(1, 0, 2).reshape(count * horizons, -1),
        "zone_features": np.tile(zone_features[:, :-1], (horizons, 1)),
        "d1_path": np.tile(d1_path, (horizons, 1, 1)),
    }


def score(frame):
    if frame.empty:
        return {"n": 0}
    y = frame["target"].to_numpy()
    quantiles = frame[["p50", "p90"]].to_numpy()
    probability = frame["probability"].to_numpy()
    if not np.isfinite(frame.select_dtypes(include="number").to_numpy()).all():
        raise PipelineInputError("non-finite evaluation values")
    if np.any((y < 0) | (y > 1)):
        raise PipelineInputError("target outside [0,1]")
    if np.any((quantiles < 0) | (quantiles > 1)) or np.any(quantiles[:, 0] > quantiles[:, 1]):
        raise PipelineInputError("invalid occupancy quantiles")
    if np.any((probability < 0) | (probability > 1)):
        raise PipelineInputError("probability outside [0,1]")
    labels = (y < .80).astype(float)
    error, bins = weekly_forecast.calibration_error(labels, probability)
    mae = float(np.mean(abs(y - quantiles[:, 0])))
    baseline_mae = float(np.mean(abs(y - frame["baseline"])))
    brier = float(np.mean((labels - probability) ** 2))
    baseline_brier = float(np.mean((labels - frame["probability_baseline"]) ** 2))
    result = {
        "n": len(frame), "free_proxy_rate": float(labels.mean()),
        "mae": mae, "baseline_mae": baseline_mae,
        "mae_relative_improvement": 1 - mae / baseline_mae if baseline_mae else None,
        "brier": brier, "baseline_brier": baseline_brier,
        "brier_relative_improvement": 1 - brier / baseline_brier if baseline_brier else None,
        "history_baseline_brier": float(np.mean((labels - frame["history_probability"]) ** 2)),
        "test_prevalence_oracle_brier": float(labels.mean() * (1 - labels.mean())),
        "ece_equal_width": error, "max_gap_equal_mass": float(_max_calibration_error(probability, labels)),
        "reliability": bins,
    }
    for index, (name, alpha) in enumerate((("p50", .5), ("p90", .9))):
        residual = y - quantiles[:, index]
        result[name] = {
            "pinball": float(np.mean(np.maximum(alpha * residual, (alpha - 1) * residual))),
            "strict_coverage": float(np.mean(residual < 0)),
            "inclusive_coverage": float(np.mean(residual <= 0)),
            "tie_fraction": float(np.mean(residual == 0)),
            "near_tie_fraction_at_1e-6": float(np.mean(abs(residual) <= 1e-6)),
            "strict_below_minus_1e-6": float(np.mean(residual < -1e-6)),
            "inclusive_plus_1e-6": float(np.mean(residual <= 1e-6)),
        }
    return result


def describe(frame, non_overlapping):
    periods = pd.DatetimeIndex(frame["target_time"])
    frame = frame.copy()
    frame["clock_period"] = np.select(
        [periods.hour < 8, periods.hour < 12, periods.hour < 18, periods.hour < 22],
        ["00-08", "08-12", "12-18", "18-22"], default="22-24")
    frame["day_type"] = np.where(periods.day_of_week < 5, "weekday", "weekend")
    for name, values in (("history_load", frame["baseline"]), ("actual_load", frame["target"])):
        frame[name] = np.select([values < .2, values < .8], ["lt_0.2", "0.2_to_lt_0.8"], default="ge_0.8")
    repeats = frame.groupby(["zone", "target_time"]).size()
    result = {
        "overall": score(frame),
        "sampling": {
            "unique_origins": int(frame["origin"].nunique()),
            "origin_start": str(frame["origin"].min()), "origin_end": str(frame["origin"].max()),
            "zone_origin_windows": int(len(frame[["zone", "origin"]].drop_duplicates())),
            "unique_zone_target_times": len(repeats), "max_target_repeats": int(repeats.max()),
            "target_start": str(frame["target_time"].min()), "target_end": str(frame["target_time"].max()),
        },
        "non_overlapping_targets": score(frame.loc[non_overlapping]),
        "clock_08_to_22": score(frame.loc[(periods.hour >= 8) & (periods.hour < 22)]),
        "clock_08_to_18": score(frame.loc[(periods.hour >= 8) & (periods.hour < 18)]),
    }
    for field in ("zone", "horizon", "clock_period", "day_type", "history_load", "actual_load"):
        result["by_" + field] = {str(key): score(group) for key, group in frame.groupby(field)}
    result["by_zone_horizon"] = {
        str(zone): {str(horizon): score(group) for horizon, group in subset.groupby("horizon")}
        for zone, subset in frame.groupby("zone")
    }
    return result


def short_term(data_dir, release, scratch):
    d1_quantile_data.build(data_dir, scratch)
    meta = json.loads((scratch / "features.json").read_text())
    with np.load(scratch / "data.npz") as data:
        masks = d1_quantile_data.split_masks(data["dates"], data["label_end"], meta)
        mask = masks["test"]
        zone_features = data["zone_features"][mask].copy()
        zone_features[:, -1] /= 100
        target_features = data["target_features"][mask, :, :9].copy()
        inputs = {
            "sequence": data["sequence"][mask, :, :10], "target_features": target_features,
            "zone_features": zone_features, "external_context": np.zeros((mask.sum(), 3), dtype=np.float32),
        }
        raw_quantiles = infer(session(release / MODEL_FILES[0]), inputs)
        # Match PredictionBatchService: normalized heads, but preserve the original full D1 path.
        quantiles = np.clip(raw_quantiles, 0, 1)
        quantiles[:, :, 1] = np.maximum(quantiles[:, :, 0], quantiles[:, :, 1])
        d2 = d2_inputs(quantiles, target_features, zone_features, raw_quantiles)
        d2_model = session(release / MODEL_FILES[1])
        probability = infer(d2_model, d2)[:, 1]
        offline_probability = infer(d2_model, d2_inputs(
            raw_quantiles, target_features, zone_features, raw_quantiles))[:, 1]
        baseline_probability = infer(session(release / MODEL_FILES[2]), d2)[:, 1]
        count = int(mask.sum())
        horizon = np.repeat(np.arange(1, 5), count)
        origins = np.tile(data["dates"][mask], 4)
        target_time = origins + (horizon - 1) * np.timedelta64(30, "m")
        frame = pd.DataFrame({
            "target": data["target"][mask].T.reshape(-1),
            "p50": quantiles[:, :, 0].T.reshape(-1), "p90": quantiles[:, :, 1].T.reshape(-1),
            "probability": probability, "probability_baseline": baseline_probability,
            "baseline": np.tile(data["persistence"][mask], 4),
            "history_probability": np.tile((data["persistence"][mask] < .8).astype(float), 4),
            "zone": np.tile(np.asarray(meta["zones"])[np.argmax(zone_features[:, :-1], axis=1)], 4),
            "horizon": horizon, "origin": origins, "target_time": target_time,
        })
        minutes = origins.astype("datetime64[m]").astype(np.int64)
        # Fixed two-hour clock boundaries remove target overlap, not temporal dependence.
        non_overlapping = minutes % 120 == 0
        result = describe(frame, non_overlapping)
        result["raw_quantile_diagnostics"] = {
            "crossed_rows": int(np.sum(raw_quantiles[:, :, 0] > raw_quantiles[:, :, 1])),
            "crossing_fraction": float(np.mean(raw_quantiles[:, :, 0] > raw_quantiles[:, :, 1])),
            "outside_unit_interval": int(np.sum((raw_quantiles < 0) | (raw_quantiles > 1))),
            "max_crossing": float(np.max(np.maximum(raw_quantiles[:, :, 0] - raw_quantiles[:, :, 1], 0))),
        }
        offline_frame = frame.copy()
        offline_frame["probability"] = offline_probability
        result["offline_raw_head_probability_metrics"] = score(offline_frame)
        result["split"] = {key: int(value.sum()) for key, value in masks.items()}
    result["features"] = meta
    result["baseline_probability"] = float(baseline_probability[0])
    result["history_probability_baseline"] = "last observed utilization < 0.80"
    return result


def weekly(data_dir, release):
    transformer = (release / weekly_transformer.ARTIFACT).is_file()
    windows = {}

    def capture(origin, zone, history, expected, features, _target):
        windows[origin.to_datetime64().astype("datetime64[ns]"), zone] = (
            weekly_transformer.history_tensor(history, expected), features,
        )

    data = weekly_forecast.dataset(data_dir, on_window=capture if transformer else None)
    mask = data["test"]
    x, y = data["x"][mask], data["y"][mask]
    # Hour is encoded losslessly as sine/cosine in the frozen feature contract.
    hour = np.rint(np.mod(np.arctan2(x[:, 7], x[:, 8]), 2 * np.pi) * 24 / (2 * np.pi)).astype(int) % 24
    origins = data["dates"][mask]
    horizon = data["horizon"][mask]
    if transformer:
        keys = list(zip(origins, data["zone"][mask]))
        index = {key: offset for offset, key in enumerate(dict.fromkeys(keys))}
        histories, features = zip(*(windows[key] for key in index))
        full = infer(session(release / weekly_transformer.ARTIFACT), {
            "history": np.stack(histories), "features": np.stack(features),
        })
        prediction = full[[index[key] for key in keys], (horizon - 1) * 24 + hour]
        baseline = x[:, 0]
    else:
        prediction = weekly_infer(session(release / weekly_forecast.ARTIFACT), x)
        baseline = data["baseline"][mask]
    target_time = origins + (horizon - 1) * np.timedelta64(1, "D") + hour * np.timedelta64(1, "h")
    frame = pd.DataFrame({
        "target": y, "p50": prediction[:, 0], "p90": prediction[:, 1], "probability": prediction[:, 2],
        "baseline": baseline, "history_probability": x[:, 13],
        "probability_baseline": float(np.mean(data["y"][data["train"]] < .8)),
        "zone": data["zone"][mask], "horizon": horizon, "origin": origins, "target_time": target_time,
    })
    non_overlapping = ((origins - np.datetime64(data["test_start"])).astype("timedelta64[D]").astype(int) % 7) == 0
    result = describe(frame, non_overlapping)
    result["split"] = {key: int(data[key].sum()) for key in ("train", "calibration", "test")}
    result["split"].update({key: data[key] for key in ("validation_start", "test_start", "capacity")})
    result["baseline_probability"] = float(frame["probability_baseline"].iloc[0])
    result["history_probability_baseline"] = "28-day same-weekday/hour free-proxy frequency"
    result["sampling"]["nominal_last_window_end"] = str(data["ends"][mask].max())
    result["input_coverage_min"] = data["input_coverage_min"]
    result["target_coverage"] = data["target_coverage"]
    metrics_file = weekly_transformer.METRICS if transformer else "weekly_metrics.json"
    published = json.loads((release / metrics_file).read_text(encoding="utf-8"))
    result["model_version"] = published["model_version"]
    result["occupancy_baseline"] = ("past_28_days_same_hour_mean" if transformer
                                    else "past_28_days_same_weekday_and_hour_mean")
    result["published_metric_differences"] = {
        key: result["overall"][key] - published["test"][old]
        for key, old in (("mae", "mae"), ("brier", "brier"), ("ece_equal_width", "calibration_error"))
    }
    return result


def evaluate(data_dir, output_dir):
    data_dir, output_dir = data_dir.resolve(), output_dir.resolve()
    artifacts = ROOT / "artifacts"
    if output_dir.is_relative_to(artifacts.resolve()) or output_dir.is_relative_to(data_dir):
        raise PipelineInputError("evaluation output must be outside artifacts and raw data directories")
    pointer = artifacts / "CURRENT_RELEASE"
    release = (artifacts / pointer.read_text().strip()).resolve()
    if not release.is_relative_to((artifacts / "releases").resolve()) or not release.is_dir():
        raise PipelineInputError("CURRENT_RELEASE must select an existing immutable release")
    protected = [pointer, *sorted(path for path in release.iterdir() if path.is_file())]
    fingerprints = {str(path.relative_to(ROOT)): sha256(path) for path in protected}
    output_dir.mkdir(parents=True, exist_ok=True)
    source_path = data_dir / "kth/train-00000-of-00001.parquet"
    source = pd.read_parquet(source_path)
    source["time"] = pd.to_datetime(source["time"])
    zones = sorted(set(source.columns) - {"time"})
    report = {
        "evaluated_at": datetime.now(timezone.utc).isoformat(),
        "code_commit": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip(),
        "evaluator_sha256": sha256(Path(__file__)), "release": str(release.relative_to(artifacts)),
        "release_fingerprints": fingerprints,
        "environment": {"python": sys.version.split()[0], **{
            name: importlib.metadata.version(name) for name in ("numpy", "pandas", "scikit-learn", "onnxruntime")}},
        "data": {
            "sha256": sha256(source_path), "source_rows": len(source), "zones": zones,
            "source_start": str(source["time"].min()), "source_end": str(source["time"].max()),
            "inferred_all_zero_closed_days": len(_closed_kth_dates(source, zones)),
            "raw_value_counts": {
                zone: {"missing": int(source[zone].isna().sum()), "negative": int((source[zone] < 0).sum()),
                       "ge_100": int((source[zone] >= 100).sum()), "eq_100": int((source[zone] == 100).sum()),
                       "zero": int((source[zone] == 0).sum()),
                       "min": float(source[zone].min()), "max": float(source[zone].max())}
                for zone in zones},
            "quantile_tie_diagnostic_tolerance": 1e-6,
            "external_sha256": {p.name: sha256(p) for p in sorted((data_dir / "external").glob("*.json"))},
        },
    }
    with tempfile.TemporaryDirectory(prefix="datasets-", dir=output_dir) as temporary:
        report["short_term"] = short_term(data_dir, release, Path(temporary))
    report["weekly"] = weekly(data_dir, release)
    if fingerprints != {str(path.relative_to(ROOT)): sha256(path) for path in protected}:
        raise PipelineInputError("published artifacts changed during evaluation")
    destination = output_dir / "metrics.json"
    destination.write_text(json.dumps(report, indent=2, ensure_ascii=False, allow_nan=False) + "\n", encoding="utf-8")
    print(json.dumps({"report": str(destination), "short_term": report["short_term"]["overall"],
                      "weekly": report["weekly"]["overall"]}, indent=2))
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--data-dir", type=Path, default=ROOT / "data")
    parser.add_argument("--output-dir", type=Path, default=ROOT.parent / "tmp/prediction-evaluation")
    args = parser.parse_args()
    evaluate(args.data_dir, args.output_dir)

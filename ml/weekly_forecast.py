"""Train and export the independent 28-day -> seven-day hourly zone forecast."""

from __future__ import annotations

import json
import math
from pathlib import Path
import shutil
import tempfile

import numpy as np
import pandas as pd
from scipy.optimize import minimize
from scipy.special import expit
from sklearn.compose import ColumnTransformer
from sklearn.ensemble import GradientBoostingRegressor
from sklearn.linear_model import LogisticRegression
from sklearn.pipeline import make_pipeline
from sklearn.preprocessing import StandardScaler

from pipeline import PipelineInputError, _closed_kth_dates, _write_json

ROOT = Path(__file__).resolve().parent
ARTIFACT = "zone-forecast-7d-v2.onnx"
VERSION = "zone-7d-v2"
CONTRACT = "hourly_7d_v1"
THRESHOLD = 0.80
FEATURES = [
    "hour_mean", "hour_p90", "weekday_hour_mean", "weekday_hour_p90",
    "recent_hour_mean", "window_mean", "recent_mean", "hour_sin", "hour_cos",
    "weekday_sin", "weekday_cos", "weekend", "horizon_fraction",
    "weekday_hour_free_frequency", "hour_free_frequency", "weekday_sample_fraction",
    "recent_free_frequency", "window_free_frequency",
]


def percentile(values, quantile):
    return float(np.sort(values)[max(0, math.ceil(len(values) * quantile) - 1)])


def features(history: np.ndarray, start: pd.Timestamp, zone: str, zones: list[str], expected=None):
    """Historical NaNs stay missing; all time features use the source's local clock."""
    history = np.asarray(history, dtype=float)
    if history.shape != (28, 24):
        raise PipelineInputError("expected 28 by 24 hourly history")
    expected = np.ones_like(history, dtype=bool) if expected is None else expected
    if not expected.any() or np.isfinite(history)[expected].mean() < .90:
        raise PipelineInputError("28-day hourly history coverage is below 0.90")
    observed = history[np.isfinite(history)]
    if np.any((observed < 0) | (observed > 1)):
        raise PipelineInputError("hourly utilization must be in [0,1]")
    weekdays = pd.date_range(start, periods=28, freq="D").day_of_week.to_numpy()
    rows = []
    for ahead in range(1, 8):
        target = start + pd.Timedelta(days=27 + ahead)
        weekday = target.day_of_week
        for hour in range(24):
            values = history[:, hour]
            same = values[weekdays == weekday]
            recent = values[-7:]
            values, same, recent = [a[np.isfinite(a)] for a in (values, same, recent)]
            if len(values) < 14 or len(recent) < 3:
                raise PipelineInputError("insufficient observations for an hourly feature group")
            support = len(same) / 4
            # An unobserved weekday uses the observed hour distribution plus an explicit support flag.
            if not len(same):
                same = values
            rows.append([
                values.mean(), percentile(values, .90), same.mean(), percentile(same, .90),
                recent.mean(), observed.mean(), np.nanmean(history[-7:]),
                math.sin(2 * math.pi * hour / 24), math.cos(2 * math.pi * hour / 24),
                math.sin(2 * math.pi * weekday / 7), math.cos(2 * math.pi * weekday / 7),
                float(weekday >= 5), ahead / 7,
                np.mean(same < THRESHOLD), np.mean(values < THRESHOLD), support,
                np.mean(history[-7:][np.isfinite(history[-7:])] < THRESHOLD), np.mean(observed < THRESHOLD),
                *[float(zone == name) for name in zones],
            ])
    return np.asarray(rows, dtype=np.float32)


def dataset(data_dir: Path, on_window=None):
    source = pd.read_parquet(data_dir / "kth" / "train-00000-of-00001.parquet")
    source["time"] = pd.to_datetime(source["time"])
    source = source.sort_values("time")
    if source["time"].duplicated().any():
        raise PipelineInputError("duplicate KTH timestamps")
    zones = sorted(set(source.columns) - {"time"})
    timestamps = pd.DatetimeIndex(source["time"])
    validation = timestamps[int(len(timestamps) * .55)].ceil("D")
    test = timestamps[int(len(timestamps) * .70)].ceil("D")
    closed = _closed_kth_dates(source, zones)
    grid = pd.date_range(timestamps.min().ceil("D"), timestamps.max().floor("D"), freq="h", inclusive="left")
    x, y, dates, ends, zone_ids, horizons, baseline = [], [], [], [], [], [], []
    capacities = {}
    input_coverage, target_observed, target_expected = [], 0, 0
    for zone in zones:
        raw = pd.Series(pd.to_numeric(source[zone], errors="coerce").to_numpy(), index=timestamps)
        raw = raw.mask((raw < 0) | (raw >= 100) | ~np.isfinite(raw))
        raw.loc[np.isin(raw.index.date, list(closed))] = np.nan
        training = raw[raw.index < validation]
        capacity = float(training.resample("D").max().dropna().quantile(.95))
        if not math.isfinite(capacity) or capacity <= 0:
            raise PipelineInputError(f"missing training capacity for {zone}")
        capacities[zone] = capacity
        hourly = (raw.resample("h").mean().reindex(grid) / capacity).clip(0, 1).to_numpy().reshape(-1, 24)
        expected = ~np.isin(grid.date, list(closed)).reshape(-1, 24)
        for offset in range(28, len(hourly) - 6):
            stamp = grid[0] + pd.Timedelta(days=offset)
            end = stamp + pd.Timedelta(days=6, hours=23)
            if not (end < validation or (stamp >= validation and end < test) or stamp >= test):
                continue
            try:
                inputs = features(hourly[offset-28:offset], stamp-pd.Timedelta(days=28), zone, zones,
                                  expected[offset-28:offset])
            except PipelineInputError:
                continue
            target = hourly[offset:offset+7].reshape(-1)
            valid = np.isfinite(target)
            if not valid.any():
                continue
            history = hourly[offset-28:offset]
            expected_history = expected[offset-28:offset]
            if on_window is not None:
                on_window(stamp, zone, history, expected_history, inputs, target)
            input_coverage.append(float(np.isfinite(history)[expected_history].mean()))
            target_observed += int(valid.sum())
            target_expected += int(expected[offset:offset+7].sum())
            x.extend(inputs[valid]); y.extend(target[valid])
            dates.extend([stamp] * valid.sum()); ends.extend([end] * valid.sum())
            zone_ids.extend([zone] * valid.sum())
            horizons.extend(np.repeat(np.arange(1, 8), 24)[valid])
            baseline.extend(inputs[valid, 2])
    dates = np.asarray(dates, dtype="datetime64[ns]")
    ends = np.asarray(ends, dtype="datetime64[ns]")
    return {
        "x": np.asarray(x, dtype=np.float32), "y": np.asarray(y), "dates": dates, "ends": ends,
        "zone": np.asarray(zone_ids), "horizon": np.asarray(horizons), "baseline": np.asarray(baseline),
        "train": ends < np.datetime64(validation),
        "calibration": (dates >= np.datetime64(validation)) & (ends < np.datetime64(test)),
        "test": dates >= np.datetime64(test), "zones": zones, "capacity": capacities,
        "validation_start": str(validation), "test_start": str(test),
        "input_coverage_min": min(input_coverage, default=0),
        "target_coverage": target_observed / target_expected if target_expected else 0,
    }


def calibration_error(labels, probabilities):
    # Weighted reliability error; retain bin counts/means in the report.
    bins = []
    for i in range(10):
        mask = (probabilities >= i / 10) & ((probabilities < (i+1) / 10) if i < 9 else (probabilities <= 1))
        if mask.any():
            bins.append({"n": int(mask.sum()), "predicted": float(probabilities[mask].mean()),
                         "observed": float(labels[mask].mean())})
    error = sum(b["n"] * abs(b["predicted"]-b["observed"]) for b in bins) / len(labels)
    return float(error), bins


def quantile_diagnostics(y, raw):
    """Separate ties, clipping and ordering from genuine quantile miscalibration."""
    clipped = np.clip(raw, 0, 1)
    ordered = clipped.copy()
    ordered[:, 1] = np.maximum(ordered[:, 0], ordered[:, 1])
    zero, positive = y == 0, y > 0
    result = {"zero_target_fraction": float(zero.mean()),
              "positive_target_rows": int(positive.sum()),
              "crossing_fraction": float(np.mean(raw[:, 0] > raw[:, 1]))}
    for index, name in enumerate(("p50", "p90")):
        result[name] = {
            "raw_strict_coverage": float(np.mean(y < raw[:, index])),
            "raw_coverage": float(np.mean(y <= raw[:, index])),
            "clipped_strict_coverage": float(np.mean(y < clipped[:, index])),
            "clipped_coverage": float(np.mean(y <= clipped[:, index])),
            "strict_coverage": float(np.mean(y < ordered[:, index])),
            "coverage": float(np.mean(y <= ordered[:, index])),
            "tie_fraction": float(np.mean(y == ordered[:, index])),
            "lower_clip_fraction": float(np.mean(raw[:, index] < 0)),
            "upper_clip_fraction": float(np.mean(raw[:, index] > 1)),
            "zero_target_coverage": float(np.mean(y[zero] <= ordered[zero, index])) if zero.any() else None,
            "positive_target_coverage": float(np.mean(y[positive] <= ordered[positive, index])) if positive.any() else None,
        }
    return result


def metrics(y, prediction, baseline, constant, raw_quantiles):
    labels = (y < THRESHOLD).astype(float)
    error, bins = calibration_error(labels, prediction[:, 2])
    return {"n": len(y), "mae": float(np.mean(abs(y-prediction[:, 0]))),
            "baseline_mae": float(np.mean(abs(y-baseline))),
            "p50_coverage": float(np.mean(y <= prediction[:, 0])),
            "p90_coverage": float(np.mean(y <= prediction[:, 1])),
            "brier": float(np.mean((labels-prediction[:, 2])**2)),
            "constant_brier": float(np.mean((labels-constant)**2)),
            "calibration_error": error, "reliability": bins,
            "quantile_diagnostics": quantile_diagnostics(y, raw_quantiles)}


def classifier_score(classifier, values):
    return classifier.decision_function(values)


def calibrated_probability(scores, parameters):
    a, b, intercept = np.asarray(parameters).T
    return expit(b * np.logaddexp(0, scores) - a * np.logaddexp(0, -scores) + intercept)


def export(models, offsets, classifier, calibration, count, destination: Path):
    import onnx
    from onnx import TensorProto, helper, numpy_helper
    from skl2onnx import convert_sklearn
    from skl2onnx.common.data_types import FloatTensorType

    def tensor(name, value, dtype=np.float32):
        return numpy_helper.from_array(np.asarray(value, dtype=dtype), name)

    nodes = [helper.make_node("Reshape", ["features", "flat_shape"], ["matrix"])]
    initializers = [tensor("flat_shape", [-1, count], np.int64), tensor("output_shape", [-1, 168, 3], np.int64),
                    tensor("a_weights", calibration[:, 0:1]), tensor("b_weights", calibration[:, 1:2]),
                    tensor("bias_weights", calibration[:, 2:3]), tensor("positive_class", [1], np.int64),
                    tensor("zone_columns", list(range(len(FEATURES), count)), np.int64),
                    tensor("sum_axis", [1], np.int64), tensor("baseline_column", [2], np.int64),
                    tensor("zero", 0), tensor("one", 1)]
    nodes.append(helper.make_node("Gather", ["matrix", "baseline_column"], ["baseline"], axis=1))
    outputs = []
    for index, (model, offset) in enumerate(zip(models, offsets)):
        graph = convert_sklearn(model, initial_types=[("matrix", FloatTensorType([None, count]))], target_opset=17)
        graph = onnx.compose.add_prefix(graph, f"q{index}_", rename_inputs=False)
        nodes.extend(graph.graph.node); initializers.extend(graph.graph.initializer)
        initializers.append(tensor(f"offset{index}", [offset]))
        nodes.extend([helper.make_node("Add", [graph.graph.output[0].name, f"offset{index}"], [f"residual{index}"]),
                      helper.make_node("Add", ["baseline", f"residual{index}"], [f"adjusted{index}"]),
                      helper.make_node("Clip", [f"adjusted{index}", "zero", "one"], [f"quantile{index}"])])
        outputs.append(f"quantile{index}")
    probability_model = convert_sklearn(classifier, initial_types=[("matrix", FloatTensorType([None, count]))],
                                        options={id(classifier[-1]): {"zipmap": False, "raw_scores": True}}, target_opset=17)
    probability_model = onnx.compose.add_prefix(probability_model, "classifier_", rename_inputs=False)
    nodes.extend(probability_model.graph.node); initializers.extend(probability_model.graph.initializer)
    nodes.extend([
        helper.make_node("Max", outputs, ["p90"]),
        helper.make_node("Gather", ["matrix", "zone_columns"], ["zone_features"], axis=1),
        helper.make_node("ReduceSum", ["zone_features", "sum_axis"], ["known_zone"], keepdims=1),
        helper.make_node("Sub", ["one", "known_zone"], ["unknown_zone"]),
        helper.make_node("Concat", ["zone_features", "unknown_zone"], ["zone_weights"], axis=1),
        helper.make_node("MatMul", ["zone_weights", "a_weights"], ["beta_a"]),
        helper.make_node("MatMul", ["zone_weights", "b_weights"], ["beta_b"]),
        helper.make_node("MatMul", ["zone_weights", "bias_weights"], ["bias"]),
        helper.make_node("Gather", [probability_model.graph.output[1].name, "positive_class"], ["raw_score"], axis=1),
        helper.make_node("Neg", ["raw_score"], ["negative_score"]),
        helper.make_node("Softplus", ["negative_score"], ["negative_log_p"]),
        helper.make_node("Softplus", ["raw_score"], ["negative_log_complement"]),
        helper.make_node("Mul", ["negative_log_p", "beta_a"], ["beta_left"]),
        helper.make_node("Mul", ["negative_log_complement", "beta_b"], ["beta_right"]),
        helper.make_node("Sub", ["beta_right", "beta_left"], ["score"]),
        helper.make_node("Add", ["score", "bias"], ["logit"]),
        helper.make_node("Sigmoid", ["logit"], ["probability"]),
        helper.make_node("Concat", [outputs[0], "p90", "probability"], ["flat_forecast"], axis=1),
        helper.make_node("Reshape", ["flat_forecast", "output_shape"], ["forecast"]),
    ])
    graph = helper.make_graph(nodes, "zone_forecast_7d", [helper.make_tensor_value_info("features", TensorProto.FLOAT, [None, 168, count])],
                              [helper.make_tensor_value_info("forecast", TensorProto.FLOAT, [None, 168, 3])], initializers)
    model = helper.make_model(graph, opset_imports=[helper.make_opsetid("", 17), helper.make_opsetid("ai.onnx.ml", 1)], ir_version=9)
    onnx.checker.check_model(model)
    onnx.save(model, destination)


def train(data_dir: Path, output_dir: Path):
    data = dataset(data_dir)
    x, y = data["x"], data["y"]
    train_mask, cal, test = [data[key] for key in ("train", "calibration", "test")]
    if min(mask.sum() for mask in (train_mask, cal, test)) < 100:
        raise PipelineInputError("insufficient chronological weekly training/calibration/test samples")
    # A zero residual preserves the observed time-of-week pattern instead of a global zero median.
    residual = y - x[:, 2]
    models, offsets = [], []
    for quantile in (.5, .9):
        model = GradientBoostingRegressor(loss="quantile", alpha=quantile, n_estimators=80,
                                          max_depth=2, min_samples_leaf=80, random_state=7)
        model.fit(x[train_mask], residual[train_mask])
        offsets.append(float(np.quantile(residual[cal]-model.predict(x[cal]), quantile)))
        models.append(model)
    # Historical occupancy summaries, target time-of-week, recent free frequencies and zone identity.
    probability_columns = [*range(0, 9), 16, 17, *range(18, x.shape[1])]
    classifier = make_pipeline(ColumnTransformer([
        ("probability", StandardScaler(), probability_columns),
    ]), LogisticRegression(max_iter=1000))
    classifier.fit(x[train_mask], y[train_mask] < THRESHOLD)
    cal_scores = classifier_score(classifier, x[cal])
    cal_labels = (y[cal] < THRESHOLD).astype(float)
    # Monotone beta calibration can correct the two probability tails independently.
    # Fit only on the chronological calibration partition, never on test labels.
    def fit_calibration(scores, labels):
        def objective(parameters):
            a, b, intercept = parameters
            logits = b * np.logaddexp(0, scores) - a * np.logaddexp(0, -scores) + intercept
            probability = np.clip(expit(logits), 1e-9, 1 - 1e-9)
            return float(-np.mean(labels * np.log(probability) + (1 - labels) * np.log(1 - probability)))
        result = minimize(objective, [1., 1., 0.], method="L-BFGS-B",
                          bounds=[(0, 10), (0, 10), (-10, 10)])
        if not result.success:
            raise PipelineInputError(f"weekly calibration did not converge: {result.message}")
        return result.x
    global_calibration = fit_calibration(cal_scores, cal_labels)
    regional_calibration = []
    for zone in data["zones"]:
        mask = data["zone"][cal] == zone
        regional_calibration.append(fit_calibration(cal_scores[mask], cal_labels[mask]))
    calibration = np.asarray(regional_calibration + [global_calibration])
    test_zone = np.asarray([data["zones"].index(zone) for zone in data["zone"][test]])
    raw_quantiles = np.column_stack([x[test, 2]+model.predict(x[test])+offset for model, offset in zip(models, offsets)])
    calibration_quantiles = np.column_stack([x[cal, 2]+model.predict(x[cal])+offset for model, offset in zip(models, offsets)])
    prediction = np.column_stack([np.clip(raw_quantiles, 0, 1),
                                  calibrated_probability(classifier_score(classifier, x[test]), calibration[test_zone])])
    prediction[:, 1] = np.maximum(prediction[:, 0], prediction[:, 1])
    constant = float(np.mean(y[train_mask] < THRESHOLD))
    target, baseline = y[test], data["baseline"][test]
    report = {"model_version": VERSION, "family": "ZONE_FORECAST_7D", "feature_contract": CONTRACT,
              "feature_names": FEATURES + [f"zone_{name}" for name in data["zones"]], "zones": data["zones"],
              "capacity_training_only": data["capacity"], "threshold": THRESHOLD,
              "occupancy_method": "weekday_hour_mean_plus_quantile_residual",
              "calibration_method": "regional_monotone_beta_log_loss", "calibration_parameters": calibration.tolist(),
              "calibration_zones": data["zones"] + ["_unknown"],
              "probability_features": [FEATURES[i] if i < len(FEATURES) else f"zone_{data['zones'][i-len(FEATURES)]}"
                                       for i in probability_columns],
              "closed_day_policy": "exclude all-zone-zero dates from features and labels; input coverage uses expected open hours; no gap interpolation",
              "input_coverage_min": data["input_coverage_min"], "target_coverage": data["target_coverage"],
              "train_rows": int(train_mask.sum()), "calibration_rows": int(cal.sum()),
              "training_label_end": str(data["ends"][train_mask].max()),
              "calibration_start": data["validation_start"], "test_start": data["test_start"],
              "test_end": str(data["ends"][test].max()),
              "quantile_offsets": offsets,
              "quantile_calibration": quantile_diagnostics(y[cal], calibration_quantiles),
              "test": metrics(target, prediction, baseline, constant, raw_quantiles),
              "by_zone": {}, "by_horizon": {}, "by_zone_horizon": {}}
    for field, groups, values in [("by_zone", data["zones"], data["zone"][test]), ("by_horizon", range(1, 8), data["horizon"][test])]:
        for group in groups:
            mask = values == group
            report[field][str(group)] = metrics(target[mask], prediction[mask], baseline[mask], constant, raw_quantiles[mask])
    for zone in data["zones"]:
        report["by_zone_horizon"][zone] = {}
        for horizon in range(1, 8):
            mask = (data["zone"][test] == zone) & (data["horizon"][test] == horizon)
            if mask.any():
                report["by_zone_horizon"][zone][str(horizon)] = metrics(
                    target[mask], prediction[mask], baseline[mask], constant, raw_quantiles[mask])
    metric = report["test"]
    report["gates"] = {
        "g2": "PASS" if metric["mae"] <= metric["baseline_mae"] and metric["brier"] < metric["constant_brier"]
              and max(m["calibration_error"] for groups in [report["by_zone"], report["by_horizon"]] for m in groups.values()) <= .05 else "FAIL",
        "g3": "PASS" if min(data["input_coverage_min"], data["target_coverage"]) >= .90 else "FAIL",
    }
    output_dir.mkdir(parents=True, exist_ok=True)
    export(models, offsets, classifier, calibration, x.shape[1], output_dir / ARTIFACT)
    import onnxruntime as ort
    options = ort.SessionOptions(); options.intra_op_num_threads = 1
    session = ort.InferenceSession(str(output_dir / ARTIFACT), options, providers=["CPUExecutionProvider"])
    # Arbitrary batches preserve the 168-hour order, with exact sklearn parity.
    count = len(prediction) // 168 * 168
    actual = session.run(None, {"features": x[test][:count].reshape(-1, 168, x.shape[1])})[0].reshape(-1, 3)
    np.testing.assert_allclose(actual, prediction[:count], atol=2e-5, rtol=2e-5)
    report["onnx_max_abs_error"] = float(np.max(abs(actual-prediction[:count])))
    _write_json(output_dir / "weekly_metrics.json", report)
    print(json.dumps({key: report[key] for key in ["train_rows", "calibration_rows", "test", "gates", "onnx_max_abs_error"]}, indent=2), flush=True)
    return report


def publish(data_dir: Path, output_dir: Path):
    from final_pipeline import _publish, current_release
    with tempfile.TemporaryDirectory(prefix="seatwise-weekly-") as temporary:
        staged = Path(temporary)
        previous = current_release(output_dir)
        if previous is None:
            raise PipelineInputError("an existing release is required to preserve the short-term models")
        if (previous / "zone-forecast-7d-v3.onnx").is_file():
            raise PipelineInputError("v3 is already installed; train v2 in a separate artifact directory")
        for path in previous.iterdir():
            if path.is_file():
                shutil.copy2(path, staged / path.name)
        report = train(data_dir, staged)
        if any(value != "PASS" for value in report["gates"].values()):
            raise PipelineInputError("weekly model gates failed; CURRENT_RELEASE is unchanged")
        contract = json.loads((staged / "feature_contract.json").read_text())
        contract["ZONE_FORECAST_7D"] = {"contract": CONTRACT, "lookback_days": 28, "horizon_hours": 168,
                                         "features": report["feature_names"], "zone_categories": report["zones"],
                                         "input_shape": [None, 168, len(report["feature_names"])],
                                         "output": "forecast", "output_channels": ["p50", "p90", "find_seat_probability"],
                                         "threshold": THRESHOLD}
        _write_json(staged / "feature_contract.json", contract)
        _publish(staged, output_dir, tuple(path.name for path in staged.iterdir() if path.is_file()))
        return report


if __name__ == "__main__":
    import argparse
    parser = argparse.ArgumentParser()
    parser.add_argument("--publish", action="store_true")
    parser.add_argument("--data-dir", type=Path, default=ROOT / "data")
    parser.add_argument("--output-dir", type=Path, default=ROOT / "artifacts" / "weekly-experiments")
    args = parser.parse_args()
    (publish if args.publish else train)(args.data_dir, args.output_dir)

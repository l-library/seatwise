"""Reproducible, time-ordered training and data-quality gates for Seatwise."""

from __future__ import annotations

from dataclasses import asdict, dataclass
from datetime import date, datetime, timezone
import json
import math
from pathlib import Path
from typing import Any

import numpy as np
import pandas as pd
from sklearn.linear_model import LinearRegression, LogisticRegression
from sklearn.metrics import brier_score_loss, mean_absolute_error
from skl2onnx import convert_sklearn
from skl2onnx.common.data_types import FloatTensorType

from external import ExternalFactors, load_external

HKUST_DAILY_GLOB = "*-wifi-raw.csv"
HKUST_DIR = "dataverse_files"
KTH_PARQUET = Path("kth") / "kth_library_occupancy.parquet"
HKUST_HOLDOUT_START = pd.Timestamp("2018-09-01")
HKUST_HOLDOUT_END = pd.Timestamp("2019-07-01")
KTH_TRAIN_FRACTION = 0.70
MODEL_VERSION = "2026w50-test"
B3_MODEL_VERSION = f"b3-{MODEL_VERSION}"
D1_MODEL_VERSION = f"d1-{MODEL_VERSION}"
D2_MODEL_VERSION = f"d2-{MODEL_VERSION}"
EXTERNAL_FEATURES = ["external_in_term", "external_exam", "external_week_norm"]


class PipelineInputError(ValueError):
    """Raised when required public source data is missing or malformed."""


@dataclass(frozen=True)
class QualityRecord:
    dimension: str
    source: str
    impacted_rows: int
    passed: bool
    disposition: str


def _read_sources(data_dir: Path) -> tuple[pd.DataFrame, pd.DataFrame]:
    hkust_dir = data_dir / HKUST_DIR
    if not hkust_dir.is_dir():
        hkust_dir = data_dir / "dataverse-wifi"
    hkust_files = sorted(hkust_dir.glob(HKUST_DAILY_GLOB))
    kth_files = sorted((data_dir / "kth").glob("*.parquet"))
    kth_file = kth_files[0] if kth_files else data_dir / KTH_PARQUET
    if not hkust_files:
        raise PipelineInputError(
            f"HKUST daily CSV files not found under {hkust_dir}; "
            "put the public data under ml/data (see ml/data/external/README.md)."
        )
    if not kth_file.is_file():
        raise PipelineInputError(
            f"KTH parquet not found under {data_dir / 'kth'}; "
            "put the public data under ml/data (see ml/data/external/README.md)."
        )

    hkust = pd.concat((pd.read_csv(path) for path in hkust_files), ignore_index=True)
    kth = pd.read_parquet(kth_file)
    required_hkust = {"Date", "Floor", "User-Group", "User-Count"}
    required_kth = {"time"}
    if missing := required_hkust.difference(hkust.columns):
        raise PipelineInputError(f"HKUST CSV is missing required columns: {sorted(missing)}")
    if missing := required_kth.difference(kth.columns):
        raise PipelineInputError(f"KTH parquet is missing required columns: {sorted(missing)}")
    zones = set(kth.columns).difference({"time"})
    if not zones:
        raise PipelineInputError("KTH parquet must contain at least one occupancy zone column.")
    hkust["Date"] = pd.to_datetime(hkust["Date"], errors="coerce")
    kth["time"] = pd.to_datetime(kth["time"], errors="coerce")
    return hkust, kth


def _closed_kth_dates(kth: pd.DataFrame, zones: list[str]) -> set[date]:
    source = kth.dropna(subset=["time"]).copy()
    daily_totals = (
        source.set_index("time")[zones]
        .apply(pd.to_numeric, errors="coerce")
        .sum(axis=1, min_count=1)
        .resample("D")
        .sum(min_count=1)
    )
    return set(daily_totals[daily_totals == 0].index.date)


def _quality_records(hkust: pd.DataFrame, kth: pd.DataFrame,
        factors: ExternalFactors | None = None) -> list[QualityRecord]:
    hkust = hkust.copy()
    hkust["User-Count"] = pd.to_numeric(hkust["User-Count"], errors="coerce")
    hk_counts = hkust["User-Count"]
    hk_missing_counts = int(hk_counts.isna().sum())
    hk_dates = pd.DatetimeIndex(hkust["Date"].dropna().dt.normalize().unique()).sort_values()
    expected_dates = pd.date_range(hk_dates.min(), hk_dates.max(), freq="D") if len(hk_dates) else pd.DatetimeIndex([])
    hk_day_coverage = len(hk_dates) / len(expected_dates) if len(expected_dates) else 0.0
    kth_times = pd.DatetimeIndex(kth["time"].dropna().unique()).sort_values()
    kth_days = pd.DatetimeIndex(kth_times.normalize().unique()).sort_values()
    expected_kth_days = (
        pd.date_range(kth_days.min(), kth_days.max(), freq="D") if len(kth_days) else pd.DatetimeIndex([])
    )
    kth_day_coverage = len(kth_days) / len(expected_kth_days) if len(expected_kth_days) else 0.0
    kth_values = kth.drop(columns="time").apply(pd.to_numeric, errors="coerce")
    missing_cells = int(kth_values.isna().sum().sum())
    completeness_pass = hk_day_coverage >= 0.95 and kth_day_coverage >= 0.95 and hk_missing_counts == 0
    completeness_impact = (
        hk_missing_counts
        + max(0, len(expected_dates) - len(hk_dates))
        + max(0, len(expected_kth_days) - len(kth_days))
        + missing_cells
    )

    grouped = hkust[hkust["User-Group"] != "Total"].groupby(["Date", "Floor"])["User-Count"].sum(min_count=1)
    totals = hkust[hkust["User-Group"] == "Total"].set_index(["Date", "Floor"])["User-Count"]
    compared = pd.concat([grouped.rename("groups"), totals.rename("total")], axis=1)
    matches = compared["groups"].eq(compared["total"]) & np.isfinite(compared).all(axis=1)
    group_match = float(matches.mean()) if len(compared) else 0.0
    duplicate_floor_totals = hkust[
        (hkust["User-Group"] == "Total") & (hkust["Floor"] == "All-Floors")
    ].duplicated(["Date", "Floor", "User-Group"]).sum()
    consistency_pass = group_match >= 0.999 and duplicate_floor_totals == 0
    consistency_impact = int((~matches).sum()) + int(duplicate_floor_totals)

    invalid_rows = int(((hk_counts < 0) | ~np.isfinite(hk_counts)).sum())
    invalid_rows += int((kth_values < 0).any(axis=1).sum())
    validity_pass = invalid_rows == 0
    capped_rows = int((kth_values >= 100).any(axis=1).sum())

    hk_duplicates = int(hkust.duplicated(["Date", "Floor", "User-Group"]).sum())
    kth_duplicates = int(kth["time"].duplicated().sum())
    duplicate_rows = hk_duplicates + kth_duplicates

    source_dates = pd.concat([hkust["Date"].dropna(), kth["time"].dropna()], ignore_index=True)
    data_max = source_dates.max() if not source_dates.empty else pd.NaT
    generated_at = datetime.now(timezone.utc)
    timeliness_pass = bool(
        pd.notna(data_max)
        and generated_at >= pd.Timestamp(data_max).to_pydatetime().replace(tzinfo=timezone.utc)
    )

    zones = list(kth.columns.drop("time"))
    closed_dates = _closed_kth_dates(kth, zones)
    if len(kth_times) and zones:
        start = kth_times[0].normalize()
        end = kth_times[-1].normalize() + pd.Timedelta(days=1)
        expected_slot_times = pd.date_range(start, end, freq="30min", inclusive="left")
        expected_slot_times = expected_slot_times[
            ~np.isin(expected_slot_times.date, list(closed_dates))
        ]
        valid_values = kth_values.mask((kth_values < 0) | (kth_values >= 100))
        binned_counts = (
            valid_values.set_index(kth["time"])
            .resample("30min")
            .count()
            .reindex(expected_slot_times, fill_value=0)
        )
        observed_slots = int((binned_counts > 0).to_numpy().sum())
    else:
        expected_slot_times = pd.DatetimeIndex([])
        observed_slots = 0
    expected_slots = len(expected_slot_times) * len(zones)
    sampling_coverage = observed_slots / expected_slots if expected_slots else 0.0
    if factors is None:
        hkust_external_coverage = 0.0
        kth_external_coverage = 0.0
        external_fresh = False
        coverage_pass = False
        coverage_impact = expected_slots
        coverage_disposition = (
            "G3 coverage 0.00%: external factors and feature freshness evidence are "
            "unavailable; reject prediction/export. "
        )
    else:
        hkust_external_coverage = factors.coverage_hkust(hk_dates)
        kth_external_coverage = factors.coverage_kth(expected_slot_times)
        external_fresh = factors.fresh()
        coverage_value = min(hkust_external_coverage, kth_external_coverage)
        coverage_pass = external_fresh and coverage_value >= 0.90
        coverage_impact = int(round(expected_slots * (1 - coverage_value)))
        coverage_disposition = (
            f"G3 coverage {coverage_value:.2%}: external factors cover "
            f"{hkust_external_coverage:.2%} of HKUST days and "
            f"{kth_external_coverage:.2%} of KTH slots; freshness "
            f"{'ok' if external_fresh else 'expired'} (as_of {factors.as_of}, "
            f"valid_until {factors.valid_until}); missing: {', '.join(factors.missing)}. "
        )
    coverage_disposition += (
        f"Non-missing zone × 30-minute slot occupancy coverage "
        f"{sampling_coverage:.2%} is diagnostic only, not G3."
    )

    return [
        QualityRecord("completeness", "HKUST + KTH", int(completeness_impact), bool(completeness_pass),
                      f"HKUST date coverage {hk_day_coverage:.2%}; KTH date coverage {kth_day_coverage:.2%}; {hk_missing_counts} missing HKUST counts; {missing_cells} missing zone values; mark gaps, never interpolate."),
        QualityRecord("consistency", "HKUST", int(consistency_impact), bool(consistency_pass),
                      f"Group-to-Total exact agreement {group_match:.2%}; use All-Floors for deduplicated total and never add floor values."),
        QualityRecord("validity", "HKUST + KTH", int(invalid_rows + capped_rows), bool(validity_pass),
                      f"Reject missing, non-numeric, non-finite or negative HKUST counts and negative KTH counts; treat {capped_rows} KTH capped rows as censored and exclude closed-day zeros by an explicit mask."),
        QualityRecord("uniqueness", "HKUST + KTH", int(duplicate_rows), bool(duplicate_rows == 0),
                      "Reject duplicate (Date, Floor, User-Group) and timestamp keys; do not silently deduplicate."),
        QualityRecord("timeliness", "HKUST + KTH", 0 if timeliness_pass else 1, bool(timeliness_pass),
                      f"Record feature_as_of at the latest source timestamp; interval ends {pd.Timestamp(data_max).isoformat() if pd.notna(data_max) else 'unknown'}."),
        QualityRecord("coverage", "KTH + external factors", int(coverage_impact), coverage_pass,
                      coverage_disposition),
    ]


def _write_json(path: Path, value: dict[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, indent=2, ensure_ascii=False) + "\n",
                    encoding="utf-8", newline="\n")


def run_quality(data_dir: Path, output_dir: Path) -> dict[str, int]:
    hkust, kth = _read_sources(data_dir)
    factors = load_external(data_dir)
    records = _quality_records(hkust, kth, factors)
    report = {
        "generated_at": datetime.now(timezone.utc).isoformat(),
        "feature_as_of": max(
            (pd.Timestamp(value) for value in (hkust["Date"].max(), kth["time"].max()) if pd.notna(value)),
            default=pd.NaT,
        ).isoformat() if hkust["Date"].notna().any() or kth["time"].notna().any() else None,
        "external": None if factors is None else {
            "as_of": str(factors.as_of),
            "valid_until": str(factors.valid_until),
            "sources": list(factors.sources),
            "missing": list(factors.missing),
            "features": EXTERNAL_FEATURES,
        },
        "source_windows": {
            "hkust": [str(hkust["Date"].min()), str(hkust["Date"].max())],
            "kth": [str(kth["time"].min()), str(kth["time"].max())],
        },
        "passed": int(sum(record.passed for record in records)),
        "total": len(records),
        "records": [asdict(record) for record in records],
    }
    _write_json(output_dir / "quality.json", report)
    return {"passed": report["passed"], "total": report["total"]}


def _daily_demand(hkust: pd.DataFrame) -> pd.DataFrame:
    rows = hkust[
        (hkust["User-Group"] == "Total") & (hkust["Floor"] == "All-Floors")
    ].copy()
    rows["Date"] = pd.to_datetime(rows["Date"], errors="coerce")
    rows["User-Count"] = pd.to_numeric(rows["User-Count"], errors="coerce")
    rows["User-Count"] = rows["User-Count"].mask(~np.isfinite(rows["User-Count"]) | (rows["User-Count"] < 0))
    demand = rows.groupby("Date", as_index=False)["User-Count"].sum(min_count=1).sort_values("Date")
    demand = demand.set_index("Date").asfreq("D").rename_axis("Date").reset_index()
    demand["previous_day"] = demand["User-Count"].shift(1)
    demand["recent_mean"] = demand["User-Count"].shift(1).rolling(7, min_periods=4).mean()
    demand = demand.dropna(subset=["Date", "User-Count", "recent_mean", "previous_day"])
    return demand


def _assumption_models(data_dir: Path) -> dict[str, Any] | None:
    path = data_dir / "external" / "b1_b2_assumptions.json"
    if not path.is_file():
        return None
    raw = json.loads(path.read_text(encoding="utf-8"))
    b1 = raw.get("b1_stay_minutes", {})
    b2 = raw.get("b2_no_show_rate", {})
    p05, p95 = float(b1["p05"]), float(b1["p95"])
    sigma = (math.log(p95) - math.log(p05)) / (2 * 1.6448536269514722)
    mu = (math.log(p05) + math.log(p95)) / 2
    return {
        "status": "ASSUMPTION_ONLY",
        "b1_stay_minutes": {
            "distribution": "lognormal",
            "mu": round(mu, 4),
            "sigma": round(sigma, 4),
            "median": round(math.exp(mu), 1),
            "mean": round(math.exp(mu + sigma * sigma / 2), 1),
            "p05": p05,
            "p95": p95,
            "source": b1.get("source"),
        },
        "b2_no_show_rate": {
            "distribution": "uniform_range",
            "range": b2.get("range"),
            "mean": round(sum(b2.get("range", [0, 0])) / 2, 4),
            "source": b2.get("source"),
        },
        "disclosure": raw.get("disclosure"),
    }


def _daily_features(rows: pd.DataFrame, factors: ExternalFactors | None = None) -> np.ndarray:
    weekdays = pd.get_dummies(
        rows["Date"].dt.day_of_week, dtype=float
    ).reindex(columns=range(7), fill_value=0).to_numpy(dtype=np.float32)
    base = weekdays * rows["recent_mean"].to_numpy(dtype=np.float32)[:, None]
    if factors is None:
        external = np.zeros((len(rows), len(EXTERNAL_FEATURES)), dtype=np.float32)
    else:
        external = np.asarray([
            factors.hkust_features(pd.Timestamp(value).date())[1] for value in rows["Date"]
        ], dtype=np.float32)
    return np.hstack([base, external])


def _occupancy_rows(
    kth: pd.DataFrame,
    factors: ExternalFactors | None = None,
) -> tuple[np.ndarray, np.ndarray, np.ndarray, dict[str, Any]]:
    zones = sorted(set(kth.columns).difference({"time"}))
    source = kth.copy()
    source["time"] = pd.to_datetime(source["time"])
    source = source.sort_values("time").dropna(subset=["time"])
    if source.empty:
        raise PipelineInputError("KTH data contains no valid timestamps.")
    zone_capacity: dict[str, float] = {}
    samples: list[tuple[pd.Timestamp, list[float], float, float]] = []
    unique_times = pd.DatetimeIndex(source["time"].unique()).sort_values()
    split_index = min(len(unique_times) - 1, int(len(unique_times) * KTH_TRAIN_FRACTION))
    training_end = unique_times[split_index] if len(unique_times) > 1 else unique_times[-1]
    closed_dates = _closed_kth_dates(source, zones)
    for zone_index, zone in enumerate(zones):
        values = pd.to_numeric(source[zone], errors="coerce").to_numpy(dtype=float)
        times = pd.DatetimeIndex(source["time"])
        training_values = source.loc[source["time"] < training_end, ["time", zone]].set_index("time")[zone]
        training_daily_max = training_values.resample("D").max().dropna()
        capacity = float(training_daily_max.quantile(0.95)) if not training_daily_max.empty else 0.0
        zone_capacity[zone] = capacity
        if not np.isfinite(capacity) or capacity <= 0:
            continue
        utilization = np.clip(values / capacity, 0, 1)
        utilization[(values >= 100) | ~np.isfinite(values)] = np.nan
        utilization[np.isin(times.date, list(closed_dates))] = np.nan
        future_indices = times.searchsorted(times + pd.Timedelta(minutes=30), side="left")
        for index, future_index in enumerate(future_indices):
            if future_index >= len(times) or not np.isfinite(utilization[index]) or not np.isfinite(utilization[future_index]):
                continue
            if times[index].date() in closed_dates or times[future_index].date() in closed_dates:
                continue
            target_delta = (times[future_index] - times[index]).total_seconds()
            if target_delta < 30 * 60 or target_delta > 35 * 60:
                continue
            recent = utilization[max(0, index - 19):index + 1]
            recent = recent[np.isfinite(recent)]
            if not len(recent):
                continue
            stamp = times[index]
            if stamp < training_end <= times[future_index]:
                continue
            external_features = (
                factors.kth_features(stamp.date())[1] if factors is not None else [0.0, 0.0, 0.0]
            )
            feature = [
                utilization[index],
                float(np.mean(recent)),
                float(np.sin(2 * np.pi * stamp.hour / 24)),
                float(np.cos(2 * np.pi * stamp.hour / 24)),
                *[float(stamp.day_of_week == day) for day in range(7)],
                *[float(zone_index == category) for category in range(len(zones))],
                *external_features,
            ]
            samples.append((stamp, feature, float(utilization[future_index]), float(capacity)))

    if not samples:
        raise PipelineInputError("KTH data contains no valid 30-minute-ahead samples.")
    timestamps = np.asarray([sample[0].to_datetime64() for sample in samples])
    features = np.asarray([sample[1] for sample in samples], dtype=np.float32)
    target = np.asarray([sample[2] for sample in samples], dtype=np.float32)
    metadata = {
        "zone_categories": zones,
        "capacity_proxy": zone_capacity,
        "training_end": str(training_end),
            "feature_names": [
            "current_utilization",
            "trailing_20_observation_mean",
            "hour_sin",
            "hour_cos",
            *[f"weekday_{day}" for day in range(7)],
            *[f"zone_{zone}" for zone in zones],
            *EXTERNAL_FEATURES,
        ],
    }
    return timestamps, features, target, metadata


def _max_calibration_error(probabilities: np.ndarray, labels: np.ndarray) -> float:
    if not len(labels):
        return 1.0
    edges = np.unique(np.quantile(probabilities, np.linspace(0.0, 1.0, 11)))
    if len(edges) < 2:
        edges = np.array([0.0, 1.0])
    max_error = 0.0
    for index, (lower, upper) in enumerate(zip(edges[:-1], edges[1:])):
        mask = (probabilities >= lower) & (
            probabilities <= upper if index == len(edges) - 2 else probabilities < upper
        )
        if mask.any():
            max_error = max(
                max_error,
                abs(float(probabilities[mask].mean() - labels[mask].mean())),
            )
    return max_error


def _calibration_curve(probabilities: np.ndarray, labels: np.ndarray) -> list[dict[str, Any]]:
    if not len(labels):
        return []
    edges = np.unique(np.quantile(probabilities, np.linspace(0.0, 1.0, 11)))
    if len(edges) < 2:
        edges = np.array([0.0, 1.0])
    curve: list[dict[str, Any]] = []
    for index, (lower, upper) in enumerate(zip(edges[:-1], edges[1:])):
        mask = (probabilities >= lower) & (
            probabilities <= upper if index == len(edges) - 2 else probabilities < upper
        )
        if mask.any():
            curve.append({
                "bin": index,
                "lower": float(lower),
                "upper": float(upper),
                "n": int(mask.sum()),
                "predicted": round(float(probabilities[mask].mean()), 4),
                "actual": round(float(labels[mask].mean()), 4),
            })
    return curve


def _persistence_estimator(feature_count: int) -> LinearRegression:
    examples = np.eye(feature_count, dtype=np.float32)
    return LinearRegression(fit_intercept=False).fit(examples, examples[:, 0])


def _export_onnx(
    model: Any,
    feature_count: int,
    path: Path,
    classifier: bool = False,
    probes: np.ndarray | None = None,
) -> float:
    options = {id(model): {"zipmap": False}} if classifier else None
    converted = convert_sklearn(
        model,
        initial_types=[("features", FloatTensorType([None, feature_count]))],
        options=options,
        target_opset=17,
    )
    import onnxruntime as ort

    session = ort.InferenceSession(converted.SerializeToString(), providers=["CPUExecutionProvider"])
    sample = probes[:100] if probes is not None and len(probes) else np.zeros((3, feature_count), dtype=np.float32)
    result = session.run(None, {session.get_inputs()[0].name: sample})
    actual = np.asarray(result[-1] if classifier else result[0]).reshape(len(sample), -1)
    expected_output = model.predict_proba(sample) if classifier else model.predict(sample)
    expected = np.asarray(expected_output).reshape(len(sample), -1)
    error = float(np.max(np.abs(actual - expected)))
    if error >= 1e-3:
        raise RuntimeError(f"ONNX parity check failed: max absolute error {error:.6g} >= 1e-3")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(converted.SerializeToString())
    return error


def _daily_model(hkust: pd.DataFrame, output_dir: Path, export: bool,
        factors: ExternalFactors | None = None) -> dict[str, Any]:
    rows = _daily_demand(hkust)
    training = rows[rows["Date"] < HKUST_HOLDOUT_START]
    testing = rows[(rows["Date"] >= HKUST_HOLDOUT_START) & (rows["Date"] < HKUST_HOLDOUT_END)]
    if training.empty or testing.empty:
        raise PipelineInputError(
            "HKUST fixed holdout requires training data before 2018-09-01 and test data "
            "from 2018-09-01 through 2019-06-30."
        )
    model = LinearRegression(fit_intercept=False).fit(
        _daily_features(training, factors), training["User-Count"].to_numpy(dtype=float)
    )
    prediction = np.maximum(0, model.predict(_daily_features(testing, factors)))
    candidate_mae = float(mean_absolute_error(testing["User-Count"], prediction))
    persistence_mae = float(mean_absolute_error(testing["User-Count"], testing["previous_day"]))
    improvement = 1 - candidate_mae / persistence_mae if persistence_mae else 0.0
    passed = improvement >= 0.20
    parity_error = None
    if passed and export:
        parity_error = _export_onnx(
            model,
            _daily_features(training, factors).shape[1],
            output_dir / "b3-demand.onnx",
            probes=_daily_features(testing, factors),
        )
    return {
        "model": "B3",
        "model_version": B3_MODEL_VERSION,
        "train_rows": int(len(training)),
        "test_rows": int(len(testing)),
        "test_window": [str(testing["Date"].min().date()), str(testing["Date"].max().date())],
        "mae": candidate_mae,
        "persistence_mae": persistence_mae,
        "relative_improvement": improvement,
        "gate": "PASS" if passed else "FAIL",
        "artifact_exported": parity_error is not None,
        "onnx_max_error": parity_error,
    }


def _occupancy_models(
    kth: pd.DataFrame,
    output_dir: Path,
    export: bool,
    factors: ExternalFactors | None = None,
) -> tuple[list[dict[str, Any]], dict[str, Any]]:
    timestamps, features, target, feature_metadata = _occupancy_rows(kth, factors)
    cutoff = pd.Timestamp(feature_metadata["training_end"]).to_datetime64()
    train_mask = timestamps < cutoff
    test_mask = ~train_mask
    if train_mask.sum() < 10 or test_mask.sum() < 10:
        raise PipelineInputError("KTH time split requires at least 10 training and 10 holdout samples.")

    train_features, test_features = features[train_mask], features[test_mask]
    train_target, test_target = target[train_mask], target[test_mask]
    occupancy = LinearRegression().fit(train_features, train_target)
    occupancy_prediction = np.clip(occupancy.predict(test_features), 0, 1)
    persistence = test_features[:, 0]
    candidate_mae = float(mean_absolute_error(test_target, occupancy_prediction))
    persistence_mae = float(mean_absolute_error(test_target, persistence))
    candidate_pass = candidate_mae <= persistence_mae * 1.10
    d1_model = occupancy if candidate_pass else _persistence_estimator(features.shape[1])
    d1_prediction = np.clip(d1_model.predict(test_features), 0, 1)
    d1_mae = float(mean_absolute_error(test_target, d1_prediction))
    d1_pass = d1_mae <= persistence_mae * 1.10
    selected_model = "LINEAR_REGRESSION" if candidate_pass else "PERSISTENCE_FALLBACK"
    d1_parity = None
    if d1_pass and export:
        d1_parity = _export_onnx(
            d1_model,
            features.shape[1],
            output_dir / "d1-occupancy.onnx",
            probes=test_features,
        )

    labels = (test_target < 0.99).astype(np.int64)
    train_labels = (train_target < 0.99).astype(np.int64)
    coverage = (
        factors.coverage_kth(pd.DatetimeIndex(pd.to_datetime(timestamps)))
        if factors is not None else 0.0
    )
    d2_result: dict[str, Any]
    if len(np.unique(train_labels)) < 2:
        d2_result = {
            "model": "D2",
            "model_version": D2_MODEL_VERSION,
            "train_rows": int(len(train_target)),
            "test_rows": int(len(test_target)),
            "coverage": coverage,
            "gate": "FAIL",
            "artifact_exported": False,
            "blocker": "training split has only one seat-availability class",
        }
    else:
        classifier = LogisticRegression(max_iter=1000, random_state=0)
        classifier.fit(train_features, train_labels)
        probabilities = classifier.predict_proba(test_features)[:, 1]
        baseline = np.full(len(labels), float(train_labels.mean()))
        candidate_brier = float(brier_score_loss(labels, probabilities))
        baseline_brier = float(brier_score_loss(labels, baseline))
        calibration_error = _max_calibration_error(probabilities, labels)
        finite_prediction_ratio = float(np.isfinite(probabilities).mean())
        passed = candidate_brier < baseline_brier and calibration_error <= 0.05 and coverage >= 0.90
        parity_error = None
        if passed and export:
            parity_error = _export_onnx(
                classifier,
                features.shape[1],
                output_dir / "d2-find-seat.onnx",
                classifier=True,
                probes=test_features,
            )
        d2_result = {
            "model": "D2",
            "model_version": D2_MODEL_VERSION,
            "train_rows": int(len(train_target)),
            "test_rows": int(len(test_target)),
            "brier": candidate_brier,
            "constant_baseline_brier": baseline_brier,
            "calibration_error": calibration_error,
            "calibration_curve": _calibration_curve(probabilities, labels),
            "coverage": coverage,
            "coverage_missing": list(factors.missing) if factors else ["all external factors"],
            "finite_prediction_ratio": finite_prediction_ratio,
            "gate": "PASS" if passed else "FAIL",
            "artifact_exported": parity_error is not None,
            "onnx_max_error": parity_error,
        }

    return [
        {
            "model": "D1",
            "model_version": D1_MODEL_VERSION,
            "train_rows": int(train_mask.sum()),
            "test_rows": int(test_mask.sum()),
            "test_window": [str(pd.Timestamp(timestamps[test_mask].min())), str(pd.Timestamp(timestamps[test_mask].max()))],
            "candidate_mae": candidate_mae,
            "candidate_gate": "PASS" if candidate_pass else "FAIL",
            "selected_model": selected_model,
            "mae": d1_mae,
            "persistence_mae": persistence_mae,
            "gate": "PASS" if d1_pass else "FAIL",
            "artifact_exported": d1_parity is not None,
            "onnx_max_error": d1_parity,
        },
        d2_result,
    ], feature_metadata


def run_backtest(data_dir: Path, output_dir: Path, export: bool) -> dict[str, int]:
    hkust, kth = _read_sources(data_dir)
    factors = load_external(data_dir)
    assumptions = _assumption_models(data_dir)
    quality_records = _quality_records(hkust, kth, factors)
    quality_pass = all(record.passed for record in quality_records)
    if assumptions is not None:
        _write_json(output_dir / "b1_b2_assumptions.json", assumptions)
    if not quality_pass:
        report = {
            "generated_at": datetime.now(timezone.utc).isoformat(),
            "external": None if factors is None else {
                "as_of": str(factors.as_of),
                "valid_until": str(factors.valid_until),
                "sources": list(factors.sources),
                "missing": list(factors.missing),
            },
            "models": [],
            "evaluated_models": 0,
            "passed_models": 0,
            "candidate_artifacts": 0,
            "publishable_models": 0,
            "assumption_models": assumptions,
            "blocked_by_quality_gates": [asdict(record) for record in quality_records if not record.passed],
        "not_trained": {
            "B1": "No booking/check-in duration records are available; b1_b2_assumptions.json carries only assumption ranges.",
            "B2": "No booking/no-show labels are available; assumption intervals are configured in b1_b2_assumptions.json and must be disclosed.",
            "D3": "No real waste labels are available; WASTE is a contract-only mock formula.",
        },
        }
        _write_json(output_dir / "backtest.json", report)
        _write_json(output_dir / "quality.json", {
            "generated_at": datetime.now(timezone.utc).isoformat(),
            "passed": sum(record.passed for record in quality_records),
            "total": len(quality_records),
            "records": [asdict(record) for record in quality_records],
        })
        return {"evaluated_models": 0, "passed_models": 0, "publishable_models": 0, "candidate_artifacts": 0}

    demand_model = _daily_model(hkust, output_dir, export, factors)
    occupancy_models, occupancy_features = _occupancy_models(kth, output_dir, export, factors)
    models = [demand_model, *occupancy_models]
    if export:
        _write_json(output_dir / "feature_contract.json", {
            "model_version": MODEL_VERSION,
            "model_versions": {
                "B3": B3_MODEL_VERSION,
                "D1": D1_MODEL_VERSION,
                "D2": D2_MODEL_VERSION,
            },
            "B3": {
                "features": [f"previous_7_day_mean_x_weekday_{day}" for day in range(7)] + EXTERNAL_FEATURES,
                "source": "HKUST daily Wi-Fi user-count proxy; All-Floors Total is the deduplicated aggregate, floor rows are never added",
                "target": "daily distinct-user demand for All-Floors (not concurrent occupancy)",
            },
            "D1_D2": occupancy_features,
            "time_split": {
                "B3": ["before 2018-09-01", "2018-09-01 through 2019-06-30"],
                "D1/D2": f"chronological {KTH_TRAIN_FRACTION:.0%}/{1-KTH_TRAIN_FRACTION:.0%} split",
            },
        })
    report = {
        "generated_at": datetime.now(timezone.utc).isoformat(),
        "model_version": MODEL_VERSION,
        "external": None if factors is None else {
            "as_of": str(factors.as_of),
            "valid_until": str(factors.valid_until),
            "sources": list(factors.sources),
            "missing": list(factors.missing),
            "features": EXTERNAL_FEATURES,
        },
        "models": models,
        "evaluated_models": len(models),
        "passed_models": sum(model["gate"] == "PASS" for model in models),
        "candidate_artifacts": sum(bool(model["artifact_exported"]) for model in models),
        "publishable_models": sum(bool(model["artifact_exported"]) and model["gate"] == "PASS"
                                  for model in models),
        "assumption_models": assumptions,
        "release_blockers": [
            "Model publication pointers require operations confirmation (UC-15).",
            "B1 and B2 need booking/check-in labels; only assumption ranges are configured and disclosed.",
        ],
            "not_trained": {
                "B1": "No booking/check-in duration records are available; b1_b2_assumptions.json carries only assumption ranges.",
                "B2": "No booking/no-show labels are available; assumption intervals are configured in b1_b2_assumptions.json and must be disclosed.",
                "D3": "No real waste labels are available; WASTE is a contract-only mock formula.",
            },
        "time_split": {
            "B3": ["before 2018-09-01", "2018-09-01 through 2019-06-30"],
            "D1/D2": f"chronological {KTH_TRAIN_FRACTION:.0%}/{1-KTH_TRAIN_FRACTION:.0%} split; no shuffled rows",
        },
    }
    _write_json(output_dir / "backtest.json", report)
    return {
        "evaluated_models": report["evaluated_models"],
        "passed_models": report["passed_models"],
        "publishable_models": report["publishable_models"],
        "candidate_artifacts": report["candidate_artifacts"],
    }

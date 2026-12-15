"""Build 30-minute KTH sequence datasets for D1 and D2 experiments."""

from __future__ import annotations

import json
import sys
from pathlib import Path

import numpy as np
import pandas as pd

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from external import load_external
from pipeline import PipelineInputError, _closed_kth_dates

OUTPUT = ROOT / "artifacts" / "d1-experiments"
LOOKBACK = 24
HORIZON = 4
UTILIZATION_THRESHOLD = 0.80


def _calendar(factors, stamp: pd.Timestamp) -> list[float]:
    available, values = factors.kth_features(stamp.date())
    if not available:
        return [0.0, 0.0, 0.0]
    return values


def build(data_dir: Path | None = None, output_dir: Path | None = None) -> None:
    data_dir = ROOT / "data" if data_dir is None else data_dir
    output_dir = OUTPUT if output_dir is None else output_dir
    output_dir.mkdir(parents=True, exist_ok=True)
    kth = pd.read_parquet(data_dir / "kth" / "train-00000-of-00001.parquet")
    factors = load_external(data_dir)
    if factors is None:
        raise PipelineInputError("external calendar is required")
    kth["time"] = pd.to_datetime(kth["time"])
    zones = sorted(set(kth.columns).difference({"time"}))
    source = kth.sort_values("time").dropna(subset=["time"]).copy()
    unique_times = pd.DatetimeIndex(source["time"].unique()).sort_values()
    split_index = min(len(unique_times) - 1, int(len(unique_times) * 0.70))
    validation_start = unique_times[int(len(unique_times) * 0.55)]
    test_start = unique_times[split_index]

    closed_dates = _closed_kth_dates(source, zones)
    raw_values = {}
    for zone in zones:
        values = pd.to_numeric(source[zone], errors="coerce").to_numpy(
            dtype=float, copy=True)
        values[(values >= 100) | ~np.isfinite(values)] = np.nan
        values[np.isin(pd.DatetimeIndex(source["time"]).date, list(closed_dates))] = np.nan
        raw_values[zone] = pd.Series(values, index=pd.DatetimeIndex(source["time"]))

    capacity = {}
    for zone in zones:
        training_values = raw_values[zone][raw_values[zone].index < validation_start]
        daily_max = training_values.resample("D").max().dropna()
        capacity[zone] = float(daily_max.quantile(0.95)) if len(daily_max) else 0.0

    grid = pd.date_range(source["time"].min().floor("30min"),
                         source["time"].max().ceil("30min"), freq="30min")
    utilization = {}
    for zone in zones:
        if capacity[zone] <= 0:
            utilization[zone] = pd.Series(np.nan, index=grid)
            continue
        series = raw_values[zone].resample("30min").mean().reindex(grid)
        series[np.isin(pd.DatetimeIndex(series.index).date, list(closed_dates))] = np.nan
        utilization[zone] = (series / capacity[zone]).clip(0, 1)

    weekday = pd.get_dummies(grid.day_of_week, dtype=float).reindex(columns=range(7), fill_value=0).to_numpy()
    calendar = np.asarray([_calendar(factors, stamp) for stamp in grid], dtype=np.float32)
    hour_sin = np.sin(2 * np.pi * grid.hour / 24).astype(np.float32)
    hour_cos = np.cos(2 * np.pi * grid.hour / 24).astype(np.float32)
    time_features = np.column_stack([hour_sin, hour_cos, weekday.astype(np.float32), calendar])

    sequences = []
    target_features = []
    zone_features = []
    targets = []
    dates = []
    label_end = []
    for zone_index, zone in enumerate(zones):
        values = utilization[zone].to_numpy(dtype=np.float32)
        zone_onehot = np.zeros(len(zones), dtype=np.float32)
        zone_onehot[zone_index] = 1.0
        zone_vector = np.concatenate([zone_onehot, np.asarray([capacity[zone]], dtype=np.float32)])
        for target_index in range(LOOKBACK, len(grid) - HORIZON + 1):
            history_values = values[target_index - LOOKBACK:target_index]
            future_values = values[target_index:target_index + HORIZON]
            if not np.isfinite(history_values).all() or not np.isfinite(future_values).all():
                continue
            history = np.column_stack([
                history_values,
                time_features[target_index - LOOKBACK:target_index],
            ]).astype(np.float32)
            sequences.append(history)
            target_features.append(time_features[target_index:target_index + HORIZON])
            zone_features.append(zone_vector)
            targets.append(future_values)
            dates.append(grid[target_index])
            label_end.append(grid[target_index + HORIZON - 1])

    dates = np.asarray(dates, dtype="datetime64[ns]")
    label_end = np.asarray(label_end, dtype="datetime64[ns]")
    np.savez_compressed(
        output_dir / "data.npz",
        sequence=np.asarray(sequences, dtype=np.float32),
        target_features=np.asarray(target_features, dtype=np.float32),
        zone_features=np.asarray(zone_features, dtype=np.float32),
        target=np.asarray(targets, dtype=np.float32),
        dates=dates,
        label_end=label_end,
        persistence=np.asarray([item[-1, 0] for item in sequences], dtype=np.float32),
    )
    (output_dir / "features.json").write_text(json.dumps({
        "zones": zones,
        "capacity": capacity,
        "lookback": LOOKBACK,
        "horizon": HORIZON,
        "validation_start": str(validation_start),
        "test_start": str(test_start),
        "threshold": UTILIZATION_THRESHOLD,
        "sequence_features": [
            "utilization", "hour_sin", "hour_cos",
            *[f"weekday_{day}" for day in range(7)],
            "in_term", "exam", "week_norm",
        ],
        "target_features": [
            "hour_sin", "hour_cos", *[f"weekday_{day}" for day in range(7)],
            "in_term", "exam", "week_norm",
        ],
        "rows": int(len(dates)),
        "train": int((label_end < np.datetime64(validation_start)).sum()),
        "validation": int(((dates >= np.datetime64(validation_start))
                           & (label_end < np.datetime64(test_start))).sum()),
        "test": int((dates >= np.datetime64(test_start)).sum()),
    }, indent=2) + "\n", encoding="utf-8")
    print(json.loads((output_dir / "features.json").read_text(encoding="utf-8")))


def split_masks(dates: np.ndarray, label_end: np.ndarray, meta: dict) -> dict[str, np.ndarray]:
    """Split by full timestamps and keep a 4-step label window inside one partition."""
    validation_start = np.datetime64(meta["validation_start"])
    test_start = np.datetime64(meta["test_start"])
    return {
        "train": label_end < validation_start,
        "validation": (dates >= validation_start) & (label_end < test_start),
        "full_train": label_end < test_start,
        "test": dates >= test_start,
    }


if __name__ == "__main__":
    build()

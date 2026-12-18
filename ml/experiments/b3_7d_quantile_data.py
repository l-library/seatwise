"""Build the B3-7D dataset: 7 future daily ratios from a fixed 28-day anchor mean."""

from __future__ import annotations

import json
import sys
from datetime import date
from pathlib import Path

import numpy as np
import pandas as pd

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from external import load_external
from pipeline import _daily_demand, _read_sources

OUTPUT = ROOT / "artifacts" / "b3-7d-experiments"
SEQUENCE = 28
HORIZON = 7
TRAIN_END = np.datetime64("2017-09-01")
VALIDATION_END = np.datetime64("2018-09-01")
TEST_END = np.datetime64("2019-07-01")


def _calendar_features(factors, day: date) -> dict[str, float]:
    available, values = factors.hkust_features(day)
    if not available:
        return {"in_term": 0.0, "exam": 0.0, "week_norm": 0.0}
    return {"in_term": values[0], "exam": values[1], "week_norm": values[2]}


def _future_features(full: pd.DatetimeIndex, calendar: list[dict[str, float]],
        indices: list[int]) -> np.ndarray:
    rows = []
    for index in indices:
        stamp = full[index]
        weekday = np.zeros(7, dtype=np.float32)
        weekday[stamp.day_of_week] = 1.0
        item = calendar[index]
        rows.append(np.concatenate([
            weekday,
            np.asarray([
                item["in_term"], item["exam"], item["week_norm"],
                np.sin(2 * np.pi * stamp.month / 12),
                np.cos(2 * np.pi * stamp.month / 12),
                np.sin(2 * np.pi * stamp.day_of_year / 365.25),
                np.cos(2 * np.pi * stamp.day_of_year / 365.25),
            ], dtype=np.float32),
        ]))
    return np.asarray(rows, dtype=np.float32)


def build(data_dir: Path | None = None, output_dir: Path | None = None) -> None:
    data_dir = ROOT / "data" if data_dir is None else data_dir
    output_dir = OUTPUT if output_dir is None else output_dir
    output_dir.mkdir(parents=True, exist_ok=True)
    hkust, _ = _read_sources(data_dir)
    factors = load_external(data_dir)
    if factors is None:
        raise RuntimeError("external factors are required")

    daily = _daily_demand(hkust).set_index("Date")
    full = pd.date_range(daily.index.min(), daily.index.max(), freq="D")
    y = daily["User-Count"].reindex(full)
    calendar = [_calendar_features(factors, stamp.date()) for stamp in full]

    frame = pd.DataFrame(index=full)
    frame["y"] = y
    frame["log_y"] = np.log1p(frame["y"])
    for weekday in range(7):
        frame[f"weekday_{weekday}"] = (full.dayofweek == weekday).astype(float)
    for key in ("in_term", "exam", "week_norm"):
        frame[key] = [item[key] for item in calendar]
    frame["month_sin"] = np.sin(2 * np.pi * full.month / 12)
    frame["month_cos"] = np.cos(2 * np.pi * full.month / 12)
    sequence_columns = [
        "log_y", *[f"weekday_{weekday}" for weekday in range(7)],
        "in_term", "exam", "week_norm", "month_sin", "month_cos",
    ]
    sequence_values = frame[sequence_columns].to_numpy(dtype=np.float32)

    sequences: list[np.ndarray] = []
    future_features: list[np.ndarray] = []
    target_dates: list[np.ndarray] = []
    targets: list[np.ndarray] = []
    anchors: list[float] = []
    flat_baselines: list[np.ndarray] = []
    weekly_baselines: list[np.ndarray] = []
    origins: list[np.datetime64] = []
    for origin in range(SEQUENCE - 1, len(full) - HORIZON):
        history = y.iloc[origin - SEQUENCE + 1:origin + 1]
        future = y.iloc[origin + 1:origin + HORIZON + 1]
        if history.isna().any() or future.isna().any():
            continue
        target_indices = list(range(origin + 1, origin + HORIZON + 1))
        prior_week = y.iloc[origin - HORIZON + 1:origin + 1]
        if prior_week.isna().any():
            continue
        anchor = float(history.to_numpy(dtype=np.float64).mean())
        if anchor <= 0 or not np.isfinite(anchor):
            continue
        sequences.append(sequence_values[origin - SEQUENCE + 1:origin + 1])
        future_features.append(_future_features(full, calendar, target_indices))
        target_dates.append(full[target_indices].to_numpy(dtype="datetime64[D]"))
        target = future.to_numpy(dtype=np.float32)
        targets.append(target)
        anchors.append(anchor)
        flat_baseline = np.full(HORIZON, float(y.iloc[origin]) / anchor, dtype=np.float32)
        flat_baselines.append(flat_baseline)
        weekly_baselines.append(
            (prior_week.to_numpy(dtype=np.float32) / anchor).astype(np.float32))
        origins.append(full[origin].to_datetime64())

    sequence_array = np.asarray(sequences, dtype=np.float32)
    features_array = np.asarray(future_features, dtype=np.float32)
    target_array = np.asarray(targets, dtype=np.float32)
    anchor_array = np.asarray(anchors, dtype=np.float32)
    dates_array = np.asarray(target_dates, dtype="datetime64[D]")
    ratio_array = target_array / anchor_array[:, None]
    np.savez_compressed(
        output_dir / "data.npz",
        sequence_features=sequence_array,
        target_features=features_array,
        targets=target_array,
        target_ratios=ratio_array,
        anchor_mean=anchor_array,
        persistence_flat=np.asarray(flat_baselines, dtype=np.float32),
        persistence_weekly=np.asarray(weekly_baselines, dtype=np.float32),
        origin_dates=np.asarray(origins, dtype="datetime64[D]"),
        target_dates=dates_array,
        sequence=SEQUENCE,
        horizon=HORIZON,
    )
    (output_dir / "features.json").write_text(json.dumps({
        "sequence_columns": sequence_columns,
        "target_features": [
            "weekday_0", "weekday_1", "weekday_2", "weekday_3",
            "weekday_4", "weekday_5", "weekday_6",
            "in_term", "exam", "week_norm", "month_sin", "month_cos",
            "doy_sin", "doy_cos",
        ],
        "sequence_length": SEQUENCE,
        "horizon": HORIZON,
        "target": "future_daily_demand / mean(previous_28_days)",
        "train_end": str(TRAIN_END),
        "validation_end": str(VALIDATION_END),
        "test_end": str(TEST_END),
    }, indent=2) + "\n", encoding="utf-8")
    print({
        "rows": len(sequences),
        "train": int((dates_array[:, -1] < TRAIN_END).sum()),
        "validation": int(((dates_array[:, 0] >= TRAIN_END)
                           & (dates_array[:, -1] < VALIDATION_END)).sum()),
        "test": int(((dates_array[:, 0] >= VALIDATION_END)
                     & (dates_array[:, -1] < TEST_END)).sum()),
        "sequence_shape": sequence_array.shape,
        "target_shape": target_array.shape,
    })


if __name__ == "__main__":
    build()

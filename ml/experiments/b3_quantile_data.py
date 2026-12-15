"""Build tabular and sequence datasets for the B3 quantile-model experiments."""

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

OUTPUT = ROOT / "artifacts" / "b3-experiments"
TRAIN_END = pd.Timestamp("2017-09-01")
VALIDATION_END = pd.Timestamp("2018-09-01")
TEST_END = pd.Timestamp("2019-07-01")
SEQUENCE = 28


def _calendar_features(factors, day: date) -> dict[str, float]:
    available, values = factors.hkust_features(day)
    if not available:
        return {"in_term": 0.0, "exam": 0.0, "week_norm": 0.0}
    return {"in_term": values[0], "exam": values[1], "week_norm": values[2]}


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
    frame = pd.DataFrame(index=full)
    frame["y"] = y
    frame["previous_day"] = daily["previous_day"].reindex(full)

    for lag in range(1, 15):
        frame[f"lag_{lag}"] = y.shift(lag)
    for window in (7, 14, 28):
        frame[f"roll_mean_{window}"] = y.shift(1).rolling(window, min_periods=window).mean()
    for window in (7, 14):
        frame[f"roll_std_{window}"] = y.shift(1).rolling(window, min_periods=window).std()
    frame["recent_mean"] = y.shift(1).rolling(7, min_periods=4).mean()

    for weekday in range(7):
        frame[f"weekday_{weekday}"] = (full.dayofweek == weekday).astype(float)
    for weekday in range(7):
        frame[f"weekday_{weekday}_x_recent"] = frame[f"weekday_{weekday}"] * frame["recent_mean"]
    frame["month_sin"] = np.sin(2 * np.pi * full.month / 12)
    frame["month_cos"] = np.cos(2 * np.pi * full.month / 12)
    frame["doy_sin"] = np.sin(2 * np.pi * full.dayofyear / 365.25)
    frame["doy_cos"] = np.cos(2 * np.pi * full.dayofyear / 365.25)

    calendar = [_calendar_features(factors, stamp.date()) for stamp in full]
    for key in ("in_term", "exam", "week_norm"):
        frame[key] = [item[key] for item in calendar]

    tabular_columns = [column for column in frame.columns if column not in {"y", "previous_day"}]
    tabular = frame.dropna(subset=["y", "previous_day", *tabular_columns]).copy()
    tabular_dates = tabular.index.to_numpy(dtype="datetime64[D]")
    tabular_y = tabular["y"].to_numpy(dtype=np.float32)
    tabular_persistence = tabular["previous_day"].to_numpy(dtype=np.float32)
    tabular_features = tabular[tabular_columns].to_numpy(dtype=np.float32)

    sequence_columns = [
        "y", *[f"weekday_{weekday}" for weekday in range(7)],
        "in_term", "exam", "week_norm", "month_sin", "month_cos",
    ]
    frame["log_y"] = np.log1p(frame["y"])
    sequence_values = frame[[
        "log_y", *[f"weekday_{weekday}" for weekday in range(7)],
        "in_term", "exam", "week_norm", "month_sin", "month_cos",
    ]].to_numpy(dtype=np.float32)

    sequence_index: list[int] = []
    sequence: list[np.ndarray] = []
    target_features: list[np.ndarray] = []
    sequence_dates: list[np.datetime64] = []
    sequence_y: list[float] = []
    sequence_persistence: list[float] = []
    for position in range(SEQUENCE, len(frame)):
        if not np.isfinite(frame["y"].iloc[position]):
            continue
        if not np.isfinite(frame["previous_day"].iloc[position]):
            continue
        window = sequence_values[position - SEQUENCE:position]
        if not np.isfinite(window).all():
            continue
        target_row = frame.iloc[position]
        if target_row[tabular_columns].isna().any():
            continue
        sequence_index.append(position)
        sequence.append(window)
        target_features.append(target_row[tabular_columns].to_numpy(dtype=np.float32))
        sequence_dates.append(frame.index[position].to_datetime64())
        sequence_y.append(float(target_row["y"]))
        sequence_persistence.append(float(target_row["previous_day"]))

    # The tabular and sequence sets use the same target-date contract; record
    # masks for both so the test windows remain comparable.
    np.savez_compressed(
        output_dir / "data.npz",
        tabular_dates=tabular_dates,
        tabular_y=tabular_y,
        tabular_persistence=tabular_persistence,
        tabular_features=tabular_features,
        sequence_dates=np.asarray(sequence_dates, dtype="datetime64[D]"),
        sequence_y=np.asarray(sequence_y, dtype=np.float32),
        sequence_persistence=np.asarray(sequence_persistence, dtype=np.float32),
        sequence_features=np.asarray(sequence, dtype=np.float32),
        sequence_target_features=np.asarray(target_features, dtype=np.float32),
        sequence=SEQUENCE,
    )
    (output_dir / "features.json").write_text(json.dumps({
        "tabular_columns": tabular_columns,
        "sequence_columns": sequence_columns,
        "sequence_length": SEQUENCE,
        "train_end": str(TRAIN_END.date()),
        "validation_end": str(VALIDATION_END.date()),
        "test_end": str(TEST_END.date()),
    }, indent=2) + "\n", encoding="utf-8")
    print({
        "tabular_rows": len(tabular),
        "tabular_train": int((tabular_dates < np.datetime64(TRAIN_END.date())).sum()),
        "tabular_validation": int(((tabular_dates >= np.datetime64(TRAIN_END.date())) & (tabular_dates < np.datetime64(VALIDATION_END.date()))).sum()),
        "tabular_test": int(((tabular_dates >= np.datetime64(VALIDATION_END.date())) & (tabular_dates < np.datetime64(TEST_END.date()))).sum()),
        "sequence_rows": len(sequence),
        "sequence_features": len(sequence_columns),
        "tabular_features": len(tabular_columns),
    })


if __name__ == "__main__":
    build()

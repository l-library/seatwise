"""Load and shape the HKUST (demand) and KTH (occupancy) datasets."""

import json
from dataclasses import dataclass

import numpy as np
import pandas as pd

from . import config


def load_hkust_daily() -> pd.Series:
    frames = [pd.read_csv(path) for path in sorted(config.HKUST_DIR.glob("*-wifi-raw.csv"))]
    if not frames:
        raise FileNotFoundError(f"no HKUST raw csv under {config.HKUST_DIR}")
    daily = pd.concat(frames, ignore_index=True)
    daily["Date"] = pd.to_datetime(daily["Date"])
    series = (
        daily[(daily["Floor"] == "All-Floors") & (daily["User-Group"] == "Total")]
        .groupby("Date")["User-Count"]
        .sum()
        .asfreq("D")
        .sort_index()
    )
    return series


def calendar_ranges() -> list[tuple[pd.Timestamp, pd.Timestamp, str]]:
    terms = json.loads(config.CALENDAR_FILE.read_text(encoding="utf-8"))
    ranges: list[tuple[pd.Timestamp, pd.Timestamp, str]] = []
    for block in terms.values():
        for term in block.values():
            if "start" not in term or "classes_end" not in term:
                continue
            ranges.append((pd.Timestamp(term["start"]), pd.Timestamp(term["classes_end"]), "in_term"))
            exam = term.get("exam")
            if exam:
                parts = exam.split("..")
                ranges.append((pd.Timestamp(parts[0]), pd.Timestamp(parts[-1]), "exam"))
    return ranges


def label_phase(index: pd.DatetimeIndex) -> np.ndarray:
    phases = np.array(["break"] * len(index), dtype=object)
    for start, end, name in calendar_ranges():
        phases[(index >= start) & (index <= end)] = name
    return phases


@dataclass
class B3Frame:
    frame: pd.DataFrame
    feature_names: list[str]


def build_b3_frame() -> B3Frame:
    series = load_hkust_daily()
    frame = pd.DataFrame({"y": series}).dropna()
    frame["y"] = frame["y"].clip(lower=1)
    frame["dow"] = frame.index.day_of_week
    frame["phase"] = label_phase(frame.index)
    frame["level7"] = frame["y"].shift(1).rolling(7, min_periods=4).mean()
    frame = frame.dropna(subset=["level7"])
    features = [f"level7_x_dow{d}" for d in range(7)]
    for day in range(7):
        frame[features[day]] = frame["level7"] * (frame["dow"] == day).astype(float)
    return B3Frame(frame=frame, feature_names=features)


@dataclass
class KthData:
    util: pd.DataFrame
    zones: list[str]
    closure_days: int = 0


def load_kth_util() -> KthData:
    raw = pd.read_parquet(config.KTH_FILE)
    timestamps = pd.to_datetime(raw["time"])
    zones = [column for column in raw.columns if column != "time"]
    util = pd.DataFrame({zone: (raw[zone] / 100.0).clip(0, 1) for zone in zones})
    util.index = timestamps
    # All-zero days are closures (summer break), not observations; keep them out of training.
    daily = util.sum(axis=1).resample("D").sum()
    closed = set(daily[daily == 0].index.date)
    if closed:
        util = util[[day not in closed for day in util.index.date]]
    util = util[util.index <= config.D2_DATA_END]
    return KthData(util=util, zones=zones, closure_days=len(closed))


@dataclass
class D2Dataset:
    features: np.ndarray
    labels: np.ndarray
    util_target: np.ndarray
    lag_util: np.ndarray
    times: np.ndarray
    feature_names: list[str]


def build_d2_dataset(horizon_steps: int = 10, window: int = 6) -> D2Dataset:
    """One sample per (zone, 7:00-23:00 timestamp); label is util 30 min ahead."""
    kth = load_kth_util()
    hour = kth.util.index.hour + kth.util.index.minute / 60.0
    dow = kth.util.index.day_of_week
    daytime = (hour >= config.D2_DAY_START) & (hour < config.D2_DAY_END)

    features, labels, lags, times, targets = [], [], [], [], []
    for zone in kth.zones:
        values = kth.util[zone].to_numpy()
        lag = pd.Series(values).shift(1).to_numpy()
        rolling = pd.Series(values).shift(1).rolling(window, min_periods=window - 2).mean().to_numpy()
        target = pd.Series(values).shift(-horizon_steps).to_numpy()
        for index in np.where(daytime)[0]:
            if np.isnan(lag[index]) or np.isnan(rolling[index]) or np.isnan(target[index]):
                continue
            features.append([
                lag[index], rolling[index], values[index],
                np.sin(2 * np.pi * hour[index] / 24), np.cos(2 * np.pi * hour[index] / 24),
                np.sin(2 * np.pi * dow[index] / 7), np.cos(2 * np.pi * dow[index] / 7),
            ] + [1.0 if zone == candidate else 0.0 for candidate in kth.zones])
            labels.append(1.0 if target[index] < config.D2_EVENT_UTIL else 0.0)
            lags.append(lag[index])
            targets.append(target[index])
            times.append(kth.util.index[index])

    order = np.argsort(np.array(times))
    names = ["lag_util", "rolling_mean", "util_now", "hour_sin", "hour_cos", "dow_sin", "dow_cos"] + [
        f"zone_{zone}" for zone in kth.zones
    ]
    return D2Dataset(
        features=np.array(features)[order],
        labels=np.array(labels)[order],
        util_target=np.array(targets)[order],
        lag_util=np.array(lags)[order],
        times=np.array(times)[order],
        feature_names=names,
    )

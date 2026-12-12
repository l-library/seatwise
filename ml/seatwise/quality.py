"""Six-dimension quality gates for HKUST (demand) and KTH (occupancy)."""

import json
from pathlib import Path

import numpy as np
import pandas as pd

from . import config

DIMENSIONS = ("completeness", "consistency", "validity", "uniqueness", "timeliness", "proxy")


def _record(dataset: str, dimension: str, affected: int, action: str, detail: str) -> dict:
    return {
        "dataset": dataset,
        "dimension": dimension,
        "affected_rows": int(affected),
        "action": action,
        "detail": detail,
    }


def _hkust() -> list[dict]:
    frames = [pd.read_csv(path) for path in sorted(config.HKUST_DIR.glob("*-wifi-raw.csv"))]
    raw = pd.concat(frames, ignore_index=True)
    raw["Date"] = pd.to_datetime(raw["Date"])
    total = raw[(raw["Floor"] == "All-Floors") & (raw["User-Group"] == "Total")]

    present = total["Date"].nunique()
    expected = (total["Date"].max() - total["Date"].min()).days + 1
    completeness = _record("HKUST", "completeness", expected - present,
                           "keep and report missing days", f"{present}/{expected} days present")

    floors = raw[(raw["User-Group"] == "Total") & (raw["Floor"] != "All-Floors")]
    by_floor = floors.groupby("Date")["User-Count"].sum()
    by_total = total.set_index("Date")["User-Count"]
    joined = pd.concat({"floors": by_floor, "total": by_total}, axis=1).dropna()
    consistency = _record("HKUST", "consistency", int((joined["floors"] != joined["total"]).sum()),
                          "store floor sum and deduplicated total separately, never add",
                          "floor sum vs All-Floors total mismatched days")

    counts = pd.to_numeric(raw["User-Count"], errors="coerce")
    validity = _record("HKUST", "validity", int((counts.isna() | (counts < 0)).sum()),
                       "drop invalid rows", "non-numeric or negative user counts")

    uniqueness = _record("HKUST", "uniqueness", int(raw.duplicated(["Date", "Floor", "User-Group"]).sum()),
                         "keep first duplicate", "duplicate (Date, Floor, User-Group) keys")

    latest = total["Date"].max()
    timeliness = _record("HKUST", "timeliness", 0 if latest >= pd.Timestamp("2022-05-31") else 1,
                         "label data age on every figure",
                         f"latest daily record {latest.date()}")

    proxy = _record("HKUST", "proxy", int(len(total)), "mark as proxy metric",
                    "WiFi association counts are a proxy for demand (R12)")
    return [completeness, consistency, validity, uniqueness, timeliness, proxy]


def _kth() -> list[dict]:
    raw = pd.read_parquet(config.KTH_FILE)
    timestamps = pd.to_datetime(raw["time"])
    zones = [column for column in raw.columns if column != "time"]

    per_day = raw.assign(day=timestamps.dt.date).groupby("day").size()
    expected = int(np.median(per_day))
    gaps = int((per_day < expected * 0.9).sum())
    completeness = _record("KTH", "completeness", gaps, "keep gaps visible in coverage",
                           f"{gaps} days below 90% of median samples/day ({expected})")

    values = raw[zones]
    bad_range = int((values.lt(0) | values.gt(100)).sum().sum())
    consistency = _record("KTH", "consistency", bad_range, "clip to [0, 100]",
                          "occupancy percentage outside 0-100")

    validity = _record("KTH", "validity", int(values.isna().sum().sum()), "drop NaN cells",
                       "missing occupancy cells")

    uniqueness = _record("KTH", "uniqueness", int(timestamps.duplicated().sum()),
                         "keep first sample per timestamp", "duplicate timestamps")

    latest = timestamps.max()
    timeliness = _record("KTH", "timeliness", 0, "label data age on every figure",
                         f"latest sample {latest.date()}")

    proxy = _record("KTH", "proxy", int(len(raw)), "mark as proxy metric",
                    "camera/WiFi occupancy is a proxy for seat occupancy (R12)")
    return [completeness, consistency, validity, uniqueness, timeliness, proxy]


def run() -> dict:
    records = _hkust() + _kth()
    config.REPORT_DIR.mkdir(parents=True, exist_ok=True)
    report = {
        "dimensions": list(DIMENSIONS),
        "records": records,
        "notes": {
            "floor_values_vs_dedup_total": "floor sums and deduplicated totals are stored separately, never added",
            "proxy_metrics": config.PROXY_NOTE,
        },
    }
    path = config.REPORT_DIR / "quality.json"
    path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return report


def print_report(report: dict) -> None:
    print(f"{'dataset':8} {'dimension':14} {'affected':>9}  action")
    for record in report["records"]:
        print(f"{record['dataset']:8} {record['dimension']:14} {record['affected_rows']:>9}  {record['action']}")
    print(f"records: {len(report['records'])} (6 dimensions x 2 datasets)")

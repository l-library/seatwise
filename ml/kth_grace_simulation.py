"""Offline KTH-backed 30->60 minute grace-period demonstration report.

The report is a scenario report, not a measurement of real user behaviour:
KTH supplies aggregate occupancy and capacities; reservations, check-in timing,
no-shows and stay durations are a disclosed synthetic behaviour layer.
"""

from __future__ import annotations

import argparse
import json
import math
from pathlib import Path

import numpy as np
import pandas as pd

ROOT = Path(__file__).resolve().parent
CONTRACT = ROOT / "artifacts" / "feature_contract.json"
ASSUMPTIONS = ROOT / "artifacts" / "b1_b2_assumptions.json"
KTH_FILE = ROOT / "data" / "kth" / "train-00000-of-00001.parquet"

WINDOW_FROM = "2025-05-05"
WINDOW_TO = "2025-06-02"
SLOT_MINUTES = 30
BOOKING_MINUTES = 120
REQUEST_SHARE = 0.10
WALKIN_SHARE = 0.03
LATE_RESCUE_SHARE = 0.25
REPLICATES = 5
SEEDS = (1, 2, 3, 4, 5)


def _load() -> tuple[dict[str, float], pd.DataFrame]:
    contract = json.loads(CONTRACT.read_text(encoding="utf-8"))
    capacities = {
        name: float(value)
        for name, value in contract["D1"]["capacity_proxy"].items()
    }
    frame = pd.read_parquet(KTH_FILE)
    frame["time"] = pd.to_datetime(frame["time"])
    window = frame[
        (frame["time"] >= pd.Timestamp(WINDOW_FROM))
        & (frame["time"] < pd.Timestamp(WINDOW_TO))
    ].copy()
    window["slot"] = window["time"].dt.floor(f"{SLOT_MINUTES}min")
    return capacities, window


def _simulate(
    capacities: dict[str, float],
    aggregated: pandas.DataFrame,
    assumptions: dict,
    grace_minutes: int,
    seed: int,
) -> dict[str, float]:
    rng = np.random.default_rng(seed)
    stay_mu = float(assumptions["b1_stay_minutes"]["mu"])
    stay_sigma = float(assumptions["b1_stay_minutes"]["sigma"])
    no_show = float(assumptions["b2_no_show_rate"]["mean"])
    zones = list(capacities)
    horizon = len(aggregated)
    requests = walkins = rejected = failures = 0
    accepted = 0
    background_seat_minutes = 0.0
    occupied_seat_minutes = 0.0
    waste_seat_minutes = 0.0

    for zone in zones:
        capacity = capacities[zone]
        occupancy = np.zeros(horizon + 8)
        held = np.zeros(horizon + 8)
        utilization = (aggregated[zone].to_numpy() / capacity).clip(0, 1)
        request_counts = np.maximum(
            0, np.round(capacity * REQUEST_SHARE * utilization)
        ).astype(int)
        for slot in range(horizon):
            background = min(capacity, max(0.0, float(aggregated[zone].iloc[slot])))
            background_seat_minutes += background
            walkin_count = int(round(capacity * WALKIN_SHARE * utilization[slot]))
            available = max(
                0.0,
                capacity - background - occupancy[slot] - held[slot],
            )
            failed = max(0, walkin_count - int(math.floor(available + 1e-9)))
            walkins += walkin_count
            failures += failed
            request_count = int(request_counts[slot])
            if request_count == 0:
                continue
            draw = rng.random(request_count)
            stays = rng.lognormal(stay_mu, stay_sigma, request_count)
            show = draw < (1.0 - no_show)
            late = (~show) & (draw < (1.0 - no_show + LATE_RESCUE_SHARE * no_show))
            accepted_count = min(
                request_count,
                int(math.floor(max(
                    0.0,
                    capacity - background - occupancy[slot] - held[slot],
                ) + 1e-6)),
            )
            requests += request_count
            rejected += request_count - accepted_count
            for index in range(accepted_count):
                if show[index]:
                    stay_slots = max(
                        1, min(4, int(round(float(stays[index]) / SLOT_MINUTES)))
                    )
                    occupancy[slot:slot + stay_slots] += 1
                    waste_seat_minutes += max(0.0, BOOKING_MINUTES - float(stays[index]))
                    accepted += 1
                elif late[index] and grace_minutes >= 60:
                    # The 60-minute grace lets a late arrival check in after 60 minutes.
                    held[slot:slot + 2] += 1
                    occupancy[slot + 2:slot + 4] += 1
                    accepted += 1
                else:
                    hold_slots = 1 if grace_minutes < 60 else 2
                    held[slot:slot + hold_slots] += 1
                    waste_seat_minutes += BOOKING_MINUTES
                    accepted += 1

        occupied_seat_minutes += float(occupancy[:horizon].sum())

    capacity_seat_minutes = sum(
        capacities[zone] * horizon for zone in zones
    )
    return {
        "effective_utilization": (
            background_seat_minutes + occupied_seat_minutes
        ) / capacity_seat_minutes,
        "waste_seat_minutes": waste_seat_minutes,
        "find_seat_failure_rate": failures / walkins if walkins else 0.0,
        "reject_rate": rejected / requests if requests else 0.0,
        "requests": float(requests),
        "walkins": float(walkins),
        "accepted": float(accepted),
    }


def _mean(records: list[dict[str, float]], key: str) -> float:
    return sum(record[key] for record in records) / len(records)


def _result(
    key: str,
    baseline: float,
    candidate: float,
    unit: str,
    confidence: str,
) -> dict[str, object]:
    rounded_baseline = round(baseline, 6)
    rounded_candidate = round(candidate, 6)
    return {
        "key": key,
        "baseline": rounded_baseline,
        "candidate": rounded_candidate,
        "delta": round(rounded_candidate - rounded_baseline, 6),
        "unit": unit,
        "confidence": confidence,
    }


def build_report(
    data_dir: Path | None = None,
    output_dir: Path | None = None,
    baseline_policy_version: int = 2,
) -> dict:
    global KTH_FILE
    if data_dir is not None:
        KTH_FILE = data_dir / "kth" / "train-00000-of-00001.parquet"
    capacities, window = _load()
    assumptions = json.loads(ASSUMPTIONS.read_text(encoding="utf-8"))
    aggregated = window.groupby("slot")[list(capacities)].mean()
    expected_slots = 28 * 48
    observed_slots = len(aggregated)
    days = window["time"].dt.date.nunique()
    sample_count = len(window)
    coverage = observed_slots / expected_slots
    completeness = days / 28.0
    baseline_records = [
        _simulate(capacities, aggregated, assumptions, 30, seed) for seed in SEEDS
    ]
    candidate_records = [
        _simulate(capacities, aggregated, assumptions, 60, seed) for seed in SEEDS
    ]
    events = sum(
        record["requests"] + record["walkins"]
        for record in baseline_records
    )
    direction_only = (
        coverage < 0.95
        or completeness < 0.95
        or sample_count < 2000
        or events < 2000
    )
    # Assumption-only evidence is intentionally capped at MEDIUM.
    confidence = "LOW" if direction_only else "MEDIUM"
    baseline = {
        key: _mean(baseline_records, key)
        for key in (
            "effective_utilization", "waste_seat_minutes",
            "find_seat_failure_rate", "reject_rate",
        )
    }
    candidate = {
        key: _mean(candidate_records, key)
        for key in baseline
    }
    results = [
        _result("effective_utilization", baseline["effective_utilization"],
                candidate["effective_utilization"], "ratio", confidence),
        _result("waste_seat_minutes", baseline["waste_seat_minutes"],
                candidate["waste_seat_minutes"], "seat_minutes", confidence),
        _result("find_seat_failure_rate", baseline["find_seat_failure_rate"],
                candidate["find_seat_failure_rate"], "ratio", confidence),
        _result("reject_rate", baseline["reject_rate"],
                candidate["reject_rate"], "ratio", confidence),
    ]
    notes = [
        f"离线 KTH 演示报告：{WINDOW_FROM} 至 {WINDOW_TO}，4 周、6 个区域、"
        f"30 分钟聚合；{sample_count} 条 KTH 观测，{days}/28 天完整，"
        f"覆盖率 {coverage:.4f}，模拟事件 {int(events)}。",
        "KTH 仅提供区域占用背景；预约、签到、爽约、停留时长和到店尝试是合成行为层。",
        "合成行为参数：B2 爽约率 12%；B1 停留时长使用 b1_b2_assumptions；"
        "预约时长 120 分钟；25% 的爽约可在 30–60 分钟内到店，"
        "宽限 60 分钟时放行；其余爽约仍为空置。",
        "置信度按 coverage、窗口完整性、样本量和模拟事件数预先制定规则；"
        "ASSUMPTION_ONLY 演示报告置信度最高为 MEDIUM，"
        "不代表真实用户行为验证。",
        "人工确认：当前宽限期 30 分钟、候选 60 分钟，规格变更不回退。",
        "C3 的浪费指标使用 D3 期望浪费口径，不读取历史实际 waste。",
    ]
    report = {
        "simulation_id": "sim_demo_30_60",
        "status": "DONE",
        "baseline_policy_version": baseline_policy_version,
        "candidate_params": {"grace_period_minutes": 60},
        "window": {"from": WINDOW_FROM, "to": WINDOW_TO, "weeks": 4},
        "results": results,
        "direction_only": direction_only,
        "coverage": round(coverage, 6),
        "data_notes": notes,
        "model_version": "kth-demo-2026w51",
        "stats": {
            "sample_count": sample_count,
            "window_days": days,
            "observed_slots": observed_slots,
            "expected_slots": expected_slots,
            "simulated_events": int(events),
            "replicates": REPLICATES,
        },
    }
    if output_dir is not None:
        output_dir.mkdir(parents=True, exist_ok=True)
        (output_dir / "kth_30_60_simulation.json").write_text(
            json.dumps(report, ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
            newline="\n",
        )
    return report


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--data-dir", type=Path, default=ROOT / "data")
    parser.add_argument("--output-dir", type=Path, default=ROOT / "artifacts")
    args = parser.parse_args()
    report = build_report(args.data_dir, args.output_dir)
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()

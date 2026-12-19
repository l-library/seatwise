#!/usr/bin/env python3
"""Seed the online C3 log table with KTH occupancy pretending to be system logs.

This is deliberately a fake log: KTH supplies aggregate occupancy, not real
Seatwise bookings. The backend replay label makes that distinction visible.

Usage: ml/.venv/bin/python scripts/seed-kth-simulation-log.py
       ml/.venv/bin/python scripts/seed-kth-simulation-log.py --from 2025-05-05 --to 2025-06-02
       ml/.venv/bin/python scripts/seed-kth-simulation-log.py --project seatwise-demo --env-file .env.demo
"""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import time
from datetime import datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ENV_FILE = ROOT / ".env"
PROJECT: str | None = None
KTH_FILE = ROOT / "ml/data/kth/train-00000-of-00001.parquet"
CONTRACT = ROOT / "ml/artifacts/feature_contract.json"
SLOT_MINUTES = 30
DATABASE = "seatwise"


def fail(message: str) -> None:
    print(f"错误：{message}", file=sys.stderr)
    raise SystemExit(1)


def sql_value(value: object) -> str:
    return "'" + str(value).replace("\\", "\\\\").replace("'", "\\'") + "'"


def load_env() -> dict[str, str]:
    if not ENV_FILE.is_file():
        fail("缺少 .env，请先从 .env.example 创建并填写密码")
    values: dict[str, str] = {}
    for raw in ENV_FILE.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        value = value.strip()
        if len(value) >= 2 and value[0] == value[-1] and value[0] in "\"'":
            value = value[1:-1]
        values[key.strip()] = value
    if not values.get("SEATWISE_MIGRATOR_PASSWORD"):
        fail(".env 缺少 SEATWISE_MIGRATOR_PASSWORD")
    return values


def compose(args: list[str], *, input_text: str | None = None,
            password: str | None = None, check: bool = True) -> subprocess.CompletedProcess[str]:
    env = os.environ.copy()
    if password is not None:
        env["MYSQL_PWD"] = password
    try:
        result = subprocess.run(
            ["docker", "compose", "-f", str(ROOT / "compose.yaml"),
             *(["-p", PROJECT] if PROJECT else []),
             "--env-file", str(ENV_FILE), *args],
            cwd=ROOT,
            env=env,
            input=input_text,
            text=True,
            encoding="utf-8",
            capture_output=True,
            timeout=180,
        )
    except FileNotFoundError:
        fail("找不到 docker，请安装 Docker Desktop 与 Compose v2")
    except subprocess.TimeoutExpired:
        fail(f"docker compose {' '.join(args[:3])} 超时")
    if check and result.returncode != 0:
        fail(f"docker compose 失败：{(result.stderr or result.stdout).strip()}")
    return result


def mysql(sql: str, password: str, *, user: str = "seatwise_migrator") -> str:
    result = compose(
        ["exec", "-T", "-e", "MYSQL_PWD", "mysql", "mysql",
         "--batch", "--skip-column-names", "--default-character-set=utf8mb4",
         f"--user={user}", f"--database={DATABASE}", "--connect-timeout=5"],
        input_text=sql,
        password=password,
    )
    return result.stdout.strip()


def ensure_mysql(password: str) -> None:
    services = compose(["ps", "--status", "running", "--services"], check=False).stdout
    if "mysql" not in services.split():
        print("启动 Compose 的 mysql 服务…")
        compose(["up", "-d", "mysql"])
    deadline = time.monotonic() + 90
    last_error = ""
    while time.monotonic() < deadline:
        result = compose(
            ["exec", "-T", "-e", "MYSQL_PWD", "mysql", "mysqladmin", "ping",
             "-h", "127.0.0.1", "--silent", "--user=seatwise_migrator"],
            password=password,
            check=False,
        )
        if result.returncode == 0:
            return
        last_error = result.stderr.strip()
        time.sleep(2)
    fail("mysql 未就绪" + (f"：{last_error}" if last_error else ""))


def load_rows(window_from: datetime | None, window_to: datetime | None):
    try:
        import pandas as pd
    except ImportError:
        fail("需要 pandas 读取 KTH parquet；请用 ml/.venv/bin/python 运行本脚本")
    if not KTH_FILE.is_file():
        fail(f"找不到 KTH 数据：{KTH_FILE}")
    contract = json.loads(CONTRACT.read_text(encoding="utf-8"))
    capacities = {
        name: float(value)
        for name, value in contract["D1"]["capacity_proxy"].items()
    }
    frame = pd.read_parquet(KTH_FILE)
    frame["time"] = pd.to_datetime(frame["time"])
    if window_from is not None:
        frame = frame[frame["time"] >= window_from]
    if window_to is not None:
        frame = frame[frame["time"] < window_to]
    if frame.empty:
        fail("KTH 数据在给定窗口内为空")
    frame["slot"] = frame["time"].dt.floor(f"{SLOT_MINUTES}min")
    grouped = frame.groupby("slot")[list(capacities)].mean()
    counts = frame.groupby("slot").size()
    rows = []
    for slot, values in grouped.iterrows():
        for zone, capacity in capacities.items():
            occupied = float(values[zone])
            rows.append((slot.to_pydatetime(), zone, capacity, occupied,
                         int(counts.loc[slot])))
    return rows


def main() -> None:
    global ENV_FILE, PROJECT
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--from", dest="window_from")
    parser.add_argument("--to", dest="window_to")
    parser.add_argument("--project", help="Docker Compose project name")
    parser.add_argument("--env-file", type=Path, default=ENV_FILE,
                        help="Environment file for Compose and database credentials")
    args = parser.parse_args()
    ENV_FILE = args.env_file.resolve()
    PROJECT = args.project
    values = load_env()
    password = values["SEATWISE_MIGRATOR_PASSWORD"]
    window_from = datetime.fromisoformat(args.window_from) if args.window_from else None
    window_to = datetime.fromisoformat(args.window_to) if args.window_to else None
    rows = load_rows(window_from, window_to)
    ensure_mysql(password)
    mysql("DELETE FROM simulation_history_log WHERE source = 'KTH_FAKE';", password)
    batch: list[str] = []
    for index, (slot, zone, capacity, occupied, sample_count) in enumerate(rows, start=1):
        batch.append(
            "(" + ", ".join([
                sql_value(slot.strftime("%Y-%m-%d %H:%M:%S")),
                sql_value(zone),
                f"{capacity:.6f}",
                f"{occupied:.6f}",
                str(sample_count),
                "'KTH_FAKE'",
            ]) + ")"
        )
        if len(batch) >= 500:
            mysql(
                "INSERT INTO simulation_history_log "
                "(slot_start, zone_id, capacity, occupied, sample_count, source) VALUES "
                + ", ".join(batch) + ";",
                password,
            )
            batch.clear()
            print(f"已写入 {index} 行…")
    if batch:
        mysql(
            "INSERT INTO simulation_history_log "
            "(slot_start, zone_id, capacity, occupied, sample_count, source) VALUES "
            + ", ".join(batch) + ";",
            password,
        )
    print(f"完成：将 {len(rows)} 行 KTH 区域占用写入 simulation_history_log（source=KTH_FAKE）。")
    print("这些行是演示用假日志，不是真实系统预约事件。")


if __name__ == "__main__":
    main()

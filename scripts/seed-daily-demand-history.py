#!/usr/bin/env python3
"""Seed the B3 daily-demand history for the long-horizon demo.

The KTH table is expected to be seeded first:
  ml/.venv/bin/python scripts/seed-kth-simulation-log.py \
      --from 2025-05-05 --to 2025-06-02

Use --project/--env-file for the isolated demo:
  ml/.venv/bin/python scripts/seed-daily-demand-history.py \
      --project seatwise-demo --env-file .env.demo

The script takes 28 consecutive HKUST daily totals and remaps them onto the
28 days ending at the latest KTH date. This is a cross-dataset demo mapping,
not an observed campus history for those dates.
"""

from __future__ import annotations

import argparse
import os
import subprocess
import sys
from datetime import date, timedelta
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ENV_FILE = ROOT / ".env"
PROJECT: str | None = None
HKUST_DIR = ROOT / "ml/data/dataverse_files"
KTH_SOURCE = "KTH_FAKE"
DEMAND_SOURCE = "HKUST_DEMAND_REMAPPED"
DEFAULT_SOURCE_END = "2018-06-01"


def fail(message: str) -> None:
    print(f"错误：{message}", file=sys.stderr)
    raise SystemExit(1)


def load_env() -> dict[str, str]:
    if not ENV_FILE.is_file():
        fail("缺少 .env，请先创建并填写密码")
    values: dict[str, str] = {}
    for raw in ENV_FILE.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        values[key.strip()] = value.strip().strip("\"'")
    if not values.get("SEATWISE_MIGRATOR_PASSWORD"):
        fail(".env 缺少 SEATWISE_MIGRATOR_PASSWORD")
    return values


def mysql(sql: str, password: str) -> str:
    result = subprocess.run(
        ["docker", "compose", "-f", str(ROOT / "compose.yaml"),
         *(["-p", PROJECT] if PROJECT else []),
         "--env-file", str(ENV_FILE),
         "exec", "-T", "-e", "MYSQL_PWD", "mysql", "mysql",
         "--batch", "--skip-column-names", "--default-character-set=utf8mb4",
         "--user=seatwise_migrator", "--database=seatwise", "--connect-timeout=5"],
        cwd=ROOT,
        env={**os.environ, "MYSQL_PWD": password},
        input=sql,
        text=True,
        encoding="utf-8",
        capture_output=True,
        timeout=180,
    )
    if result.returncode != 0:
        fail(f"mysql 失败：{(result.stderr or result.stdout).strip()}")
    return result.stdout.strip()


def sql_value(value: object) -> str:
    return "'" + str(value).replace("\\", "\\\\").replace("'", "\\'") + "'"


def hkust_daily(source_end: date) -> list[tuple[date, float]]:
    try:
        import pandas as pd
    except ImportError:
        fail("需要 pandas；请用 ml/.venv/bin/python 运行")
    files = sorted(HKUST_DIR.glob("*-wifi-raw.csv"))
    if not files:
        fail(f"找不到 HKUST 日需求 CSV：{HKUST_DIR}")
    frame = pd.concat((pd.read_csv(path) for path in files), ignore_index=True)
    frame = frame[frame["User-Group"] == "Total"]
    frame = frame[frame["Floor"] == "All-Floors"].copy()
    frame["Date"] = pd.to_datetime(frame["Date"])
    frame["User-Count"] = pd.to_numeric(frame["User-Count"], errors="coerce")
    daily = frame.groupby("Date")["User-Count"].sum(min_count=1).dropna().sort_index()
    dates = pd.date_range(end=source_end, periods=28, freq="D")
    values = daily.reindex(dates)
    if values.isna().any() or (values <= 0).any():
        fail(f"{source_end} 前 28 天存在缺失或非正需求，请换一个 --source-end")
    return [(stamp.date(), float(value)) for stamp, value in values.items()]


def main() -> None:
    global ENV_FILE, PROJECT
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source-end", default=DEFAULT_SOURCE_END)
    parser.add_argument("--project", help="Docker Compose project name")
    parser.add_argument("--env-file", type=Path, default=ENV_FILE,
                        help="Environment file for Compose and database credentials")
    args = parser.parse_args()
    ENV_FILE = args.env_file.resolve()
    PROJECT = args.project
    source_end = date.fromisoformat(args.source_end)
    values = load_env()
    password = values["SEATWISE_MIGRATOR_PASSWORD"]

    anchor_text = mysql(
        f"SELECT DATE(MAX(slot_start)) FROM simulation_history_log "
        f"WHERE source = {sql_value(KTH_SOURCE)};",
        password,
    )
    if not anchor_text or anchor_text == "NULL":
        fail("simulation_history_log 中没有 KTH_FAKE；请先运行 seed-kth-simulation-log.py")
    anchor = date.fromisoformat(anchor_text)
    rows = hkust_daily(source_end)
    start = anchor - timedelta(days=27)
    sql = [f"DELETE FROM daily_demand_history WHERE source = {sql_value(DEMAND_SOURCE)};"]
    for offset, (_, demand) in enumerate(rows):
        target = start + timedelta(days=offset)
        sql.append(
            "INSERT INTO daily_demand_history (demand_date, demand, source) VALUES ("
            + ", ".join((sql_value(target.isoformat()), f"{demand:.6f}",
                         sql_value(DEMAND_SOURCE)))
            + ");"
        )
    mysql("\n".join(sql), password)
    print(f"完成：将 HKUST {rows[0][0]} 至 {rows[-1][0]} 的 28 天需求"
          f"映射到 {start} 至 {anchor}（source={DEMAND_SOURCE}）。")
    print("B3 目标周从 anchor 的次日开始；日期映射仅用于跨数据集比例演示。")


if __name__ == "__main__":
    main()

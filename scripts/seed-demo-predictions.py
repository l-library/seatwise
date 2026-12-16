#!/usr/bin/env python3
"""Seed recent demo booking history from the KTH training data.

The prediction batch reads 24 half-hour aggregates from the business tables and
needs at least five distinct users per zone/slot. This script creates six KTH
zones with matching zone ids, active seats, and 12 hours of synthetic FINISHED
bookings shaped by the busiest training day with the current weekday. It does
not write prediction rows itself; restart the API (or wait for the next batch)
to let the real ONNX models produce them.

Usage: ml/.venv/bin/python scripts/seed-demo-predictions.py --restart-api
"""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import time
from datetime import datetime, timedelta, timezone
from pathlib import Path
from zoneinfo import ZoneInfo

ROOT = Path(__file__).resolve().parents[1]
ENV_FILE = ROOT / ".env"
DATASET = ROOT / "ml/data/kth/train-00000-of-00001.parquet"
ARTIFACTS = ROOT / "ml/artifacts"
SHANGHAI = ZoneInfo("Asia/Shanghai")
SLOT_MINUTES = 30
LOOKBACK = 24
HORIZON = 4
MIN_USERS = 5
DATABASE = "seatwise"
ZONE_PREFIX = "演示 · "
SEAT_PREFIX = "DEMO-"
USER_PREFIX = "demo_pred_"

REQUIRED_TABLES = {
    "zone", "seat", "booking", "model_version", "occupancy_prediction",
}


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
    for key in ("SEATWISE_WRITE_PASSWORD", "SEATWISE_RO_PASSWORD"):
        if not values.get(key):
            fail(f".env 缺少 {key}")
    return values


def compose(args: list[str], *, input_text: str | None = None,
            password: str | None = None, check: bool = True,
            timeout: int = 180) -> subprocess.CompletedProcess[str]:
    env = os.environ.copy()
    if password is not None:
        env["MYSQL_PWD"] = password
    try:
        result = subprocess.run(
            ["docker", "compose", *args],
            cwd=ROOT,
            env=env,
            input=input_text,
            text=True,
            capture_output=True,
            timeout=timeout,
        )
    except FileNotFoundError:
        fail("找不到 docker，请安装 Docker Engine / Desktop 与 Compose v2")
    except subprocess.TimeoutExpired:
        if check:
            fail(f"docker compose {' '.join(args[:3])} 超时")
        return subprocess.CompletedProcess(args, 124, "", "timeout")
    if check and result.returncode != 0:
        detail = (result.stderr or result.stdout).strip()
        fail(f"docker compose 失败：{detail}")
    return result


def mysql(sql: str, password: str, *, check: bool = True,
          user: str = "seatwise_app") -> str:
    result = compose(
        ["exec", "-T", "-e", "MYSQL_PWD", "mysql", "mysql",
         "--batch", "--skip-column-names", "--default-character-set=utf8mb4",
         f"--user={user}", f"--database={DATABASE}",
         "--connect-timeout=5"],
        input_text=sql,
        password=password,
        check=check,
        timeout=120,
    )
    if not check and result.returncode != 0:
        return ""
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
             "-h", "127.0.0.1", "--silent", "--user=seatwise_app"],
            password=password,
            check=False,
            timeout=10,
        )
        if result.returncode == 0:
            return
        last_error = result.stderr.strip()
        time.sleep(2)
    fail("mysql 未就绪" + (f"：{last_error}" if last_error else ""))


def resolve_artifact_dir() -> Path:
    pointer = ARTIFACTS / "CURRENT_RELEASE"
    if pointer.is_file():
        release = ARTIFACTS / pointer.read_text(encoding="utf-8").strip()
        if (release / "feature_contract.json").is_file():
            return release
    return ARTIFACTS


def active_models() -> list[str]:
    output = mysql(
        "SELECT model_version, family, gates, artifact_file FROM model_version "
        "WHERE status = 'ACTIVE' AND family IN ('OCCUPANCY', 'FIND_SEAT') "
        "ORDER BY family;",
        WRITE_PASSWORD,
    )
    rows = [line.split("\t") for line in output.splitlines() if line]
    families = {row[1] for row in rows if len(row) >= 4}
    if families != {"OCCUPANCY", "FIND_SEAT"}:
        fail("缺少生效的 OCCUPANCY/FIND_SEAT 模型，请先启动后端完成 Flyway 迁移")
    release = resolve_artifact_dir()
    versions: list[str] = []
    for row in rows:
        version, family, gates_raw, artifact = row[0], row[1], row[2], row[3]
        try:
            gates = json.loads(gates_raw)
        except json.JSONDecodeError:
            fail(f"{family} 模型 {version} 的 gates 不是合法 JSON")
        if not gates or any(value != "PASS" for value in gates.values()):
            fail(f"{family} 模型 {version} 门禁未全部 PASS")
        if not ((release / artifact).is_file() or (ARTIFACTS / artifact).is_file()):
            fail(f"模型工件不存在：{artifact}")
        versions.append(version)
    return versions


def first_utc_slot() -> datetime:
    now = datetime.now(timezone.utc).replace(second=0, microsecond=0)
    return now.replace(minute=(now.minute // SLOT_MINUTES) * SLOT_MINUTES) + timedelta(
        minutes=SLOT_MINUTES)


def training_profile(zones: list[str], first_slot: datetime
                     ) -> tuple[dict[str, dict[datetime, int]], dict[str, object]]:
    try:
        import pandas as pd
    except ImportError:
        fail("需要 pandas 读取 KTH parquet；请用 ml/.venv/bin/python 运行本脚本")

    frame = pd.read_parquet(DATASET)
    frame["time"] = pd.to_datetime(frame["time"])
    missing = [zone for zone in zones if zone not in frame.columns]
    if missing:
        fail(f"训练数据缺少区域列：{', '.join(missing)}")
    profile = (
        frame.sort_values("time")
        .set_index("time")[zones]
        .resample(f"{SLOT_MINUTES}min")
        .mean()
    )
    daily_total = profile.sum(axis=1).groupby(profile.index.date).sum()
    local_first = first_slot.astimezone(SHANGHAI).replace(tzinfo=None)
    same_weekday = [
        day for day in daily_total.index
        if pd.Timestamp(day).day_of_week == local_first.weekday()
    ]
    if not same_weekday:
        fail("训练数据中没有与当前星期相同的日期")
    selected_day = max(same_weekday, key=lambda day: daily_total.loc[day])
    selected = pd.Timestamp(selected_day)
    day_shift = (selected.date() - local_first.date()).days

    history: dict[str, dict[datetime, int]] = {}
    for index in range(LOOKBACK):
        slot_utc = first_slot - timedelta(
            minutes=SLOT_MINUTES * (LOOKBACK - index))
        slot_local = slot_utc.astimezone(SHANGHAI).replace(tzinfo=None)
        training_time = slot_local + timedelta(days=day_shift)
        bucket = profile.loc[training_time] if training_time in profile.index else None
        for zone in zones:
            value = 0.0 if bucket is None else float(bucket[zone])
            if value != value:  # pandas NaN
                value = 0.0
            history.setdefault(zone, {})[slot_utc] = int(round(value))
    meta = {
        "local_first": local_first,
        "selected_day": selected_day,
        "weekday": local_first.strftime("%A"),
    }
    return history, meta


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--restart-api", action="store_true",
                        help="启动或重启 compose api，立即触发预测批次")
    parser.add_argument("--wait-seconds", type=int, default=75,
                        help="重启 api 后等待预测结果的最长秒数（默认 75）")
    args = parser.parse_args()

    env = load_env()
    global WRITE_PASSWORD, RO_PASSWORD
    WRITE_PASSWORD = env["SEATWISE_WRITE_PASSWORD"]
    RO_PASSWORD = env["SEATWISE_RO_PASSWORD"]
    ensure_mysql(env["SEATWISE_WRITE_PASSWORD"])

    tables = set(mysql(
        "SELECT table_name FROM information_schema.tables "
        "WHERE table_schema = DATABASE();",
        WRITE_PASSWORD,
    ).splitlines())
    required_tables = REQUIRED_TABLES
    missing_tables = sorted(required_tables - tables)
    if missing_tables:
        fail("数据库尚未完成迁移，缺少 " + ", ".join(missing_tables) +
             "；请先运行 `docker compose up -d api`")
    try:
        mysql(
            "SELECT 1 FROM v_prediction_zone_capacity LIMIT 1; "
            "SELECT 1 FROM v_prediction_booking_activity LIMIT 1;",
            RO_PASSWORD,
            user="seatwise_ro",
        )
    except SystemExit:
        fail("预测视图不存在或只读账号无权读取；"
             "请确认 Flyway 已执行到最新版本")

    contract = json.loads((resolve_artifact_dir() / "feature_contract.json").read_text(
        encoding="utf-8"))
    zones = list(contract["D1"]["zone_categories"])
    capacities = contract["D1"]["capacity_proxy"]
    versions = active_models()
    policy_row = mysql(
        "SELECT version, JSON_UNQUOTE(JSON_EXTRACT(params, '$.grace_period_minutes')) "
        "FROM policy_version WHERE status = 'ACTIVE' LIMIT 1;",
        WRITE_PASSWORD,
    ).split("\t")
    if len(policy_row) != 2 or not policy_row[0].isdigit() or not policy_row[1].isdigit():
        fail("缺少生效的政策版本或宽限期配置")
    policy_version, grace_minutes = int(policy_row[0]), int(policy_row[1])

    existing_sql = ", ".join(sql_value(zone) for zone in zones)
    existing = mysql(
        "SELECT z.id, z.name, "
        "EXISTS(SELECT 1 FROM seat s WHERE s.zone_id = z.id "
        f"AND s.label LIKE {sql_value(SEAT_PREFIX + '%')}) "
        f"FROM zone z WHERE z.id IN ({existing_sql});",
        WRITE_PASSWORD,
    )
    for line in existing.splitlines():
        zone_id, name, has_demo = (line.split("\t") + ["", "", "0"])[:3]
        if not name.startswith(ZONE_PREFIX) and has_demo != "1":
            fail(f"区域 id `{zone_id}` 已被现有区域占用（{name}）；"
                 "为避免覆盖真实数据，脚本不会修改它")

    first_slot = first_utc_slot()
    history, meta = training_profile(zones, first_slot)
    layout_version = mysql(
        "SELECT COUNT(*) FROM information_schema.columns "
        "WHERE table_schema = DATABASE() AND table_name = 'zone' "
        "AND column_name = 'layout_version';",
        WRITE_PASSWORD,
    ) == "1"

    sql: list[str] = [
        "SET SESSION time_zone = '+00:00';",
        "START TRANSACTION;",
    ]
    seat_targets: dict[str, int] = {}
    for zone in zones:
        target = max(MIN_USERS, int(round(float(capacities[zone]))))
        seat_targets[zone] = target
        update = (
            "name = VALUES(name), open_from = VALUES(open_from), "
            "open_to = VALUES(open_to), capacity = VALUES(capacity), status = 'ACTIVE'"
        )
        if layout_version:
            update += ", layout_version = layout_version + 1"
        sql.append(
            "INSERT INTO zone (id, name, open_from, open_to, capacity, status) VALUES "
            f"({sql_value(zone)}, {sql_value(ZONE_PREFIX + zone)}, "
            f"'00:00:00', '23:59:59', {target}, 'ACTIVE') "
            f"ON DUPLICATE KEY UPDATE {update};"
        )
    seat_values = []
    for zone in zones:
        for number in range(1, seat_targets[zone] + 1):
            seat_values.append(
                f"({sql_value(zone)}, {sql_value(f'{SEAT_PREFIX}{number:03d}')}, 'ACTIVE')")
    for start in range(0, len(seat_values), 200):
        sql.append(
            "INSERT INTO seat (zone_id, label, status) VALUES " +
            ", ".join(seat_values[start:start + 200]) +
            " ON DUPLICATE KEY UPDATE status = 'ACTIVE';"
        )

    zone_list = ", ".join(sql_value(zone) for zone in zones)
    sql.append(
        "DELETE b FROM booking b JOIN seat s ON s.id = b.seat_id "
        f"WHERE s.zone_id IN ({zone_list}) AND s.label LIKE {sql_value(SEAT_PREFIX + '%')} "
        f"AND b.user_id LIKE {sql_value(USER_PREFIX + '%')};"
    )

    counts = []
    for zone in zones:
        for slot in sorted(history[zone]):
            desired = history[zone][slot]
            booked = min(seat_targets[zone], max(MIN_USERS, desired))
            counts.append((zone, slot, booked))
    count_select = "\nUNION ALL\n".join(
        f"SELECT {sql_value(zone)} AS zone_id, "
        f"{sql_value(slot.strftime('%Y-%m-%d %H:%M:%S'))} AS slot_start, "
        f"{booked} AS booked"
        for zone, slot, booked in counts
    )
    sql.append(
        "INSERT INTO booking "
        "(user_id, seat_id, slot_start, slot_end, state, settle_reason, "
        "created_at, updated_at, policy_version, grace_period_minutes, "
        "check_in_deadline)\n"
        "SELECT CONCAT(" + sql_value(USER_PREFIX) + ", LPAD(s.r, 3, '0')), "
        "s.id, c.slot_start, DATE_ADD(c.slot_start, INTERVAL 30 MINUTE), "
        "'FINISHED', 'SESSION_END', DATE_SUB(c.slot_start, INTERVAL 1 DAY), "
        "DATE_ADD(c.slot_start, INTERVAL 30 MINUTE), "
        f"{policy_version}, {grace_minutes}, "
        f"DATE_ADD(c.slot_start, INTERVAL {grace_minutes} MINUTE)\n"
        "FROM (\n"
        "  SELECT id, zone_id, "
        "ROW_NUMBER() OVER (PARTITION BY zone_id ORDER BY label) AS r\n"
        "  FROM seat WHERE status = 'ACTIVE' "
        f"AND label LIKE {sql_value(SEAT_PREFIX + '%')} "
        f"AND zone_id IN ({zone_list})\n"
        ") s\n"
        f"JOIN (\n{count_select}\n) c "
        "ON c.zone_id = s.zone_id AND s.r <= c.booked;"
    )
    sql.append("COMMIT;")
    mysql("\n".join(sql) + "\n", WRITE_PASSWORD)
    total_bookings = sum(booked for _, _, booked in counts)

    print(f"已写入 {len(zones)} 个演示区域、{sum(seat_targets.values())} 个演示座位、"
          f"{total_bookings} 条历史预约（每时段每区至少 {MIN_USERS} 个用户）。")
    print(f"历史范围：{(first_slot - timedelta(minutes=30 * LOOKBACK)).isoformat()} → "
          f"{(first_slot - timedelta(minutes=30)).isoformat()} UTC")
    print(f"训练日：{meta['selected_day']}（匹配 {meta['weekday']}）；"
          f"生效模型：{', '.join(versions)}")
    print(f"首批预测时段起点：{first_slot.isoformat()} UTC / "
          f"{first_slot.astimezone(SHANGHAI).isoformat()}")

    api_restarted = False
    if args.restart_api:
        services = compose(["ps", "--status", "running", "--services"], check=False).stdout
        if "api" in services.split():
            print("重启 compose api 以立即触发预测批次…")
            compose(["restart", "api"])
        else:
            print("启动 compose api 以触发预测批次…")
            compose(["up", "-d", "api"], timeout=300)
        api_restarted = True

    if api_restarted:
        version_list = ", ".join(sql_value(version) for version in versions)
        expected = len(zones) * HORIZON * 2
        deadline = time.monotonic() + max(0, args.wait_seconds)
        ready = False
        while time.monotonic() < deadline:
            count = mysql(
                "SET SESSION time_zone = '+00:00'; SELECT COUNT(*) FROM occupancy_prediction "
                f"WHERE zone_id IN ({zone_list}) AND model_version IN ({version_list}) "
                "AND feature_as_of >= UTC_TIMESTAMP() - INTERVAL 5 MINUTE "
                "AND slot_start >= UTC_TIMESTAMP() - INTERVAL 30 MINUTE "
                "AND slot_start < UTC_TIMESTAMP() + INTERVAL 180 MINUTE;",
                WRITE_PASSWORD,
                check=False,
            )
            if count.isdigit() and int(count) >= expected:
                ready = True
                break
            time.sleep(2)
        if ready:
            print("预测批次已生成，D1/D2 四个未来时段均已就绪。")
        else:
            print("等待超时；可查看 `docker compose logs api`，或稍后重试查询。")
    else:
        print("提示：批次默认每 15 分钟运行；加 `--restart-api` 可在 api 运行中立即触发。")

    print("验证入口：登录 student / demo 后打开 /student，"
          "或使用以上预测时段起点请求 find-seat-probability。")


if __name__ == "__main__":
    main()

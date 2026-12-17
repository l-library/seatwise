#!/usr/bin/env python3
"""Isolated Docker demo: python scripts/demo.py up | reset --confirm seatwise-demo.

Uses the normal API image, migrations, ONNX artifacts and background jobs. Only
initial data and the frontend environment badge differ from a regular deployment.
"""

import argparse
import base64
import datetime as dt
import hashlib
import hmac
import math
import os
from pathlib import Path
import random
import re
import secrets
import struct
import subprocess
import time
import zlib

ROOT = Path(__file__).resolve().parents[1]
PROJECT = "seatwise-demo"
ENV_FILE = ROOT / ".env.demo"
ZONES = [("Ångdomen", "一层综合区"), ("KTH Library", "二层安静区"), ("Newton", "三层研读区")]


def compose(*args, project=PROJECT, env_file=ENV_FILE, sql=None):
    command = ["docker", "compose", "-f", str(ROOT / "compose.yaml"), "--env-file", str(env_file), "-p", project, *args]
    return subprocess.run(command, input=sql, text=True, check=True, cwd=ROOT,
                          stdout=subprocess.PIPE if sql is not None else None).stdout


def database(sql, project=PROJECT, env_file=ENV_FILE):
    return compose("exec", "-T", "mysql", "sh", "-c",
                   'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot --default-character-set=utf8mb4 --batch --skip-column-names seatwise',
                   project=project, env_file=env_file, sql=sql)


def default_environment():
    values = {key: secrets.token_hex(24) for key in (
        "MYSQL_ROOT_PASSWORD", "SEATWISE_WRITE_PASSWORD", "SEATWISE_MIGRATOR_PASSWORD",
        "SEATWISE_RO_PASSWORD", "SEATWISE_SEAT_CODE_SECRET",
        "SEATWISE_DEVICE_QR_SECRET", "SEATWISE_DEMO_DEVICE_SECRET")}
    values.update(WEB_PORT="8081", MYSQL_PORT="3307", SEATWISE_DEMO_ENVIRONMENT="true",
                  SEATWISE_DEMO_DEVICE_CODE="terminal-demo")
    return values


def write_environment(values):
    fd = os.open(ENV_FILE, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as file:
        file.write("".join(f"{key}={value}\n" for key, value in values.items()))
    os.chmod(ENV_FILE, 0o600)


def environment():
    values = {}
    if ENV_FILE.exists():
        values = dict(line.split("=", 1) for line in ENV_FILE.read_text().splitlines()
                      if line and not line.startswith("#"))
    defaults = default_environment()
    if not values:
        values = defaults
        write_environment(values)
    elif any(key not in values for key in defaults):
        for key, value in defaults.items():
            values.setdefault(key, value)
        write_environment(values)
    if values.get("SEATWISE_DEMO_ENVIRONMENT") != "true":
        raise SystemExit("Refusing to reset: .env.demo must declare SEATWISE_DEMO_ENVIRONMENT=true")
    return values


def quote(value):
    if value is None:
        return "NULL"
    if isinstance(value, (int, float)):
        return str(value)
    return "'" + str(value).replace("\\", "\\\\").replace("'", "''") + "'"


def insert(table, columns, rows):
    for start in range(0, len(rows), 500):
        yield f"INSERT INTO {table} ({columns}) VALUES " + ",".join(
            "(" + ",".join(map(quote, row)) + ")" for row in rows[start:start + 500]) + ";"


def floorplan():
    width, height = 800, 600
    pixels = bytearray([244, 247, 251] * width * height)

    def rect(x1, y1, x2, y2, color):
        row = bytes(color) * (x2 - x1)
        for y in range(y1, y2):
            offset = (y * width + x1) * 3
            pixels[offset:offset + len(row)] = row

    for rect_args in [(26, 26, 774, 32), (26, 26, 32, 574), (768, 26, 774, 574),
                      (26, 568, 340, 574), (460, 568, 774, 574)]:
        rect(*rect_args, (115, 137, 164))
    for row in range(3):
        for col in range(4):
            rect(72 + col * 176, 119 + row * 144, 170 + col * 176, 145 + row * 144, (213, 224, 237))
    raw = b"".join(b"\0" + pixels[y * width * 3:(y + 1) * width * 3] for y in range(height))

    def chunk(kind, data):
        return struct.pack("!I", len(data)) + kind + data + struct.pack("!I", zlib.crc32(kind + data))

    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack("!2I5B", width, height, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(raw)) + chunk(b"IEND", b""))


def device_secret_hash(secret):
    """PBKDF2-HMAC-SHA256 与后端 PasswordHasher 保持同一格式和迭代次数。"""
    iterations = 210000
    salt = os.urandom(16)
    digest = hashlib.pbkdf2_hmac("sha256", secret.encode("utf-8"), salt, iterations, dklen=32)
    return (f"pbkdf2${iterations}${base64.b64encode(salt).decode()}"
            f"${base64.b64encode(digest).decode()}")


def seed_sql(now, device_code="terminal-demo", device_secret=None):
    """Deterministic relative-date scenarios; simulation inputs come from the same events."""
    device_secret = device_secret or secrets.token_hex(24)
    rng = random.Random(41)
    today = now.date()
    first = dt.datetime.combine(today - dt.timedelta(days=28), dt.time())
    latest = now.replace(minute=now.minute // 30 * 30, second=0, microsecond=0)
    bookings, events, ledger, history = [], [], [], []
    number = 100000

    def booking(user, seat, start, minutes, state, reason, transitions):
        nonlocal number
        number += 1
        end = start + dt.timedelta(minutes=minutes)
        settled = transitions[-1][1] if transitions else start
        bookings.append((number, user, seat, start, end, state, reason, 2, 30,
                         start + dt.timedelta(minutes=30), start - dt.timedelta(hours=1), settled))
        events.append((number, "CREATED", user, start - dt.timedelta(hours=1)))
        for event, at in transitions:
            events.append((number, event, user, at))
        rule = {"NO_SHOW": ("R_NO_SHOW", -5, "未按时签到"), "AWAY_TIMEOUT": ("R_AWAY_TIMEOUT", -2, "暂离超时未返回"),
                "CHECK_OUT": ("R_CHECK_OUT", 1, "主动离座释放座位")}.get(reason)
        if rule:
            code, delta, description = rule
            ledger.append((user, reason, code, str(number), 2, delta, description, f"{number}:{reason}:2", settled))
        return number

    slot = first
    while slot <= latest:
        local_hour = (slot.hour + 8) % 24 + slot.minute / 60
        peak = max(0, math.sin((local_hour - 6) / 18 * math.pi))
        for zone_index, (zone, _) in enumerate(ZONES):
            demand = 0.20 + peak * 0.83 if zone_index == 0 else 0.13 + peak * (0.68 - zone_index * 0.18)
            count = min(47, max(5, round(48 * demand * (0.9 if slot.weekday() >= 5 else 1))))
            used_minutes = 0
            for seat in range(count):
                user = f"reader_{zone_index}_{seat:02}"
                draw = rng.random()
                finish = min(slot + dt.timedelta(minutes=30), now)
                if draw < 0.08 and finish == slot + dt.timedelta(minutes=30):
                    state, reason = "NO_SHOW", "NO_SHOW"
                    transitions = [("STATE_NO_SHOW", finish)]
                elif draw < 0.12:
                    state, reason = "CANCELLED", "USER_CANCEL"
                    transitions = [("STATE_CANCELLED", slot - dt.timedelta(minutes=15))]
                else:
                    state, reason = "FINISHED", "CHECK_OUT"
                    entered = min(slot + dt.timedelta(minutes=1), finish)
                    departed = min(slot + dt.timedelta(minutes=rng.randint(21, 29)), finish)
                    transitions = [("STATE_IN_USE", entered), ("STATE_FINISHED", departed)]
                    used_minutes += max(0, int((departed - entered).total_seconds() / 60))
                booking(user, zone_index * 100 + seat + 1, slot, 30, state, reason, transitions)
            if slot < dt.datetime.combine(today, dt.time()):
                history.append((slot, zone, 48, round(used_minutes / 30, 2), count, "演示场馆历史"))
        slot += dt.timedelta(minutes=30)

    yesterday = dt.datetime.combine(today - dt.timedelta(days=1), dt.time(1))
    missed = booking("us_1001", 48, yesterday, 60, "NO_SHOW", "NO_SHOW", [("STATE_NO_SHOW", yesterday + dt.timedelta(minutes=30))])
    away = yesterday + dt.timedelta(hours=2)
    booking("us_1001", 48, away, 60, "FINISHED", "AWAY_TIMEOUT", [
        ("STATE_IN_USE", away + dt.timedelta(minutes=1)), ("STATE_AWAY", away + dt.timedelta(minutes=10)),
        ("STATE_FINISHED", away + dt.timedelta(minutes=40))])
    current = booking("us_1002", 48, latest, 60, "PENDING_CHECKIN", None, [])
    # The next slot is full in the popular area; normal checkout can offer its last seat to a waitlist.
    upcoming = latest + dt.timedelta(minutes=30)
    for seat in range(1, 48):
        booking(f"reserved_{seat:02}", seat, upcoming, 60, "PENDING_CHECKIN", None, [])

    yield "SET time_zone = '+00:00'; START TRANSACTION;"
    # Only called against a new, empty, dedicated project volume, before API jobs start.
    yield "DELETE FROM simulation_report; DELETE FROM policy_version WHERE version = 1;"
    yield "UPDATE policy_version SET reason='本馆预约与信用规则', operator='system', effective_at=UTC_TIMESTAMP() WHERE version=2;"
    yield "DELETE FROM model_version WHERE model_version LIKE '%-test';"
    yield "DELETE FROM device_session; DELETE FROM device;"
    yield "DELETE FROM seat; DELETE FROM zone;"
    image = floorplan().hex()
    for index, (zone, name) in enumerate(ZONES):
        yield ("INSERT INTO zone (id,name,open_from,open_to,capacity,status,layout_version,layout_image,layout_media_type,layout_width,layout_height) "
               f"VALUES ({quote(zone)},{quote(name)},'00:00','23:59',48,'ACTIVE',1,X'{image}','image/png',800,600);")
        yield from insert("seat", "id,zone_id,label,status,layout_x,layout_y", [
            (index * 100 + seat + 1, zone, f"{chr(65 + seat // 8)}-{seat % 8 + 1:02}", "ACTIVE",
             (88 + (seat % 8) * 88) / 800, (98 + (seat // 8) * 72) / 600) for seat in range(48)])
    yield from insert("device", "id,device_code,zone_id,secret_hash,enabled", [
        ("dev_demo_1", device_code, ZONES[0][0], device_secret_hash(device_secret), 1)])
    yield from insert("booking", "id,user_id,seat_id,slot_start,slot_end,state,settle_reason,policy_version,grace_period_minutes,check_in_deadline,created_at,updated_at", bookings)
    yield from insert("booking_event", "booking_id,event,actor,at", events)
    yield from insert("credit_ledger", "user_id,reason,rule_code,booking_id,policy_version,delta,description,idempotency_key,at", ledger)
    yield from insert("simulation_history_log", "slot_start,zone_id,capacity,occupied,sample_count,source", history)
    yield ("INSERT INTO appeal (ledger_entry_id,user_id,reason_type,description,status,created_at) "
           f"SELECT id,'us_1001','SYSTEM_ERROR','到馆时网络中断，现场签到未完成，请核实到馆记录。','OPEN',at "
           f"FROM credit_ledger WHERE booking_id={quote(str(missed))};")
    yield "COMMIT;"
    print(f"Generated {len(bookings)} bookings, {len(history)} replay observations; student2 pending booking: bkg_{current}")


def start(values):
    compose("up", "-d", "--build", "--wait")
    if int(database("SELECT COUNT(*) FROM booking;")) == 0:
        compose("stop", "api", "web")
        database("\n".join(seed_sql(
            dt.datetime.now(dt.UTC).replace(tzinfo=None),
            values["SEATWISE_DEMO_DEVICE_CODE"],
            values["SEATWISE_DEMO_DEVICE_SECRET"])))
        compose("up", "-d", "--wait")
    url = f"http://127.0.0.1:{values['WEB_PORT']}"
    print(f"Demo: {url} | student / student2 / admin / operator, password: demo")
    print("student: booking + credit appeal; student2: check-in, away, return and release")
    print("Use `python scripts/demo.py code bkg_ID` for the onsite check-in code.")
    print(f"签到设备: {url}/device | 设备代码: {values['SEATWISE_DEMO_DEVICE_CODE']} | "
          f"设备密钥: {values['SEATWISE_DEMO_DEVICE_SECRET']} (也保存在 .env.demo)")
    print(f"该设备绑定首个区域「{ZONES[0][0]}」；学生登录后在“我的预约”扫码签到。")
    # Wait for normal aggregation/scoring jobs, not a separate fixture-response path.
    for _ in range(30):
        if int(database("SELECT COUNT(*) FROM occupancy_prediction;")) > 0:
            return
        time.sleep(2)
    raise SystemExit("Prediction rows were not generated; inspect seatwise-demo API logs")


def issue_code(public_id, values):
    if not re.fullmatch(r"bkg_[0-9]+", public_id):
        raise SystemExit("Expected bkg_<numeric id>")
    booking_id = int(public_id[4:])
    row = database(f"SELECT seat_id FROM booking WHERE id={booking_id};").strip()
    if not row:
        raise SystemExit("Booking not found")
    payload = f"{booking_id}:{int(row)}:{int(time.time()) + 600}".encode()
    encode = lambda data: base64.urlsafe_b64encode(data).rstrip(b"=")
    encoded = encode(payload)
    signature = encode(hmac.digest(values["SEATWISE_SEAT_CODE_SECRET"].encode(), encoded, "sha256"))
    print((encoded + b"." + signature).decode())


def check_release(project, env_file):
    if not re.fullmatch(r"[a-z0-9][a-z0-9_-]*", project):
        raise SystemExit("Invalid project name")
    checks = {
        "test zones": "SELECT COUNT(*) FROM zone WHERE name LIKE '%验收%' OR name LIKE '演示%';",
        "test seats": "SELECT COUNT(*) FROM seat WHERE label LIKE 'DEMO-%';",
        "test policy reasons": "SELECT COUNT(*) FROM policy_version WHERE reason LIKE '%周4演示%';",
        "test models": "SELECT COUNT(*) FROM model_version WHERE model_version LIKE '%-test';",
    }
    problems = [name for name, sql in checks.items() if int(database(sql, project, env_file))]
    # Mock artifacts are deliberately allowed; their normal release gates decide eligibility.
    hashes = database("SELECT password_hash FROM auth_user;", project, env_file).splitlines()
    for encoded in hashes:
        kind, rounds, salt, expected = encoded.split("$")
        if kind == "pbkdf2" and hmac.compare_digest(hashlib.pbkdf2_hmac("sha256", b"demo", base64.b64decode(salt), int(rounds)), base64.b64decode(expected)):
            problems.append("default demo password")
            break
    if problems:
        raise SystemExit("Release blocked: " + ", ".join(problems))
    print("Release data check passed")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    commands.add_parser("up")
    reset = commands.add_parser("reset")
    reset.add_argument("--confirm", required=True, choices=[PROJECT])
    code = commands.add_parser("code")
    code.add_argument("booking")
    release = commands.add_parser("check-release")
    release.add_argument("--project", required=True)
    release.add_argument("--env-file", required=True, type=Path)
    args = parser.parse_args()
    if args.action == "check-release":
        check_release(args.project, args.env_file.resolve())
        return
    values = environment()
    if args.action == "code":
        issue_code(args.booking, values)
        return
    if args.action == "reset":
        # The project and compose file are constants, never taken from ambient COMPOSE_*.
        compose("down", "--volumes", "--remove-orphans")
    start(values)


if __name__ == "__main__":
    main()

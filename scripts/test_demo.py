"""Run without Docker: python -m unittest discover -s scripts -p test_demo.py."""

import base64
from collections import defaultdict
import contextlib
import datetime as dt
import hashlib
import hmac
import io
import json
import re
from pathlib import Path
import struct
import tempfile
import unittest
from unittest.mock import patch

import demo


class DemoTest(unittest.TestCase):
    def test_reset_rejects_a_non_demo_environment_before_touching_docker(self):
        with tempfile.TemporaryDirectory() as folder:
            env = Path(folder) / ".env.demo"
            env.write_text("SEATWISE_DEMO_ENVIRONMENT=false\n")
            with patch.object(demo, "ENV_FILE", env), patch.object(demo, "compose") as compose:
                with patch("sys.argv", ["demo.py", "reset", "--confirm", "seatwise-demo"]):
                    with self.assertRaises(SystemExit):
                        demo.main()
                compose.assert_not_called()

    def test_reset_does_not_accept_the_regular_project(self):
        with patch.object(demo, "compose") as compose, contextlib.redirect_stderr(io.StringIO()):
            with patch("sys.argv", ["demo.py", "reset", "--confirm", "seatwise"]):
                with self.assertRaises(SystemExit):
                    demo.main()
            compose.assert_not_called()

    def test_generated_environment_is_private_and_does_not_replace_existing_values(self):
        with tempfile.TemporaryDirectory() as folder:
            env = Path(folder) / ".env.demo"
            with patch.object(demo, "ENV_FILE", env):
                values = demo.environment()
                self.assertEqual(env.stat().st_mode & 0o777, 0o600)
                self.assertEqual(values["WEB_PORT"], "8081")
                self.assertEqual(values, demo.environment())
                self.assertGreaterEqual(len(values["SEATWISE_SEAT_CODE_SECRET"]), 32)
                self.assertGreaterEqual(len(values["SEATWISE_DEVICE_QR_SECRET"]), 32)
                self.assertGreaterEqual(len(values["SEATWISE_DEMO_DEVICE_SECRET"]), 32)
                self.assertEqual(values["SEATWISE_DEMO_DEVICE_CODE"], "terminal-demo")

    def test_seed_contains_coherent_history_and_keeps_mock_models(self):
        now = dt.datetime(2026, 12, 17, 8, 20)
        with contextlib.redirect_stdout(io.StringIO()):
            sql = list(demo.seed_sql(now))
        self.assertEqual(sql[0], "SET time_zone = '+00:00'; START TRANSACTION;")
        self.assertEqual(sql[-1], "COMMIT;")
        self.assertFalse(any(line.startswith("INSERT INTO simulation_history_log") for line in sql))
        self.assertFalse(any(line.startswith("INSERT INTO simulation_report") for line in sql))
        booking_sql = "\n".join(line for line in sql if line.startswith("INSERT INTO booking ("))
        self.assertIn("'2026-11-18 16:00:00'", booking_sql)
        self.assertIn("'2026-12-16 23:30:00'", booking_sql)
        self.assertIn("'2026-12-17 08:00:00'", booking_sql)
        rows = re.findall(r"\(\d+,'([^']*)',(\d+),'([^']+)','([^']+)'", booking_sql)
        users_by_slot = {}
        for user, seat, start, _ in rows:
            users_by_slot.setdefault(((int(seat) - 1) // 100, start), set()).add(user)
        for offset in range(24):
            slot = (now.replace(minute=0, second=0, microsecond=0)
                    - dt.timedelta(minutes=30 * offset)).strftime("%Y-%m-%d %H:%M:%S")
            for zone_index in range(3):
                self.assertGreaterEqual(len(users_by_slot.get((zone_index, slot), set())), 5,
                                        f"zone {zone_index} slot {slot}")
        replay = "".join(line for line in sql if line.startswith("INSERT INTO booking_event ("))
        event_times = [dt.datetime.fromisoformat(value) for value in
                       re.findall(r"\(\d+,'[^']+','[^']+','([^']+)'\)", replay)]
        self.assertLessEqual(max(event_times), now)
        durations = set()
        for start, end in re.findall(r"\(\d+,'[^']*',\d+,'([^']+)','([^']+)'", booking_sql):
            durations.add(int((dt.datetime.fromisoformat(end) - dt.datetime.fromisoformat(start)).total_seconds() // 60))
        self.assertEqual(durations, {30, 60, 90})
        model_deletes = [line for line in sql if line.startswith("DELETE FROM model_version")]
        self.assertEqual(model_deletes, ["DELETE FROM model_version WHERE model_version LIKE '%-test';"])
        for event in ("BOOKING_CREATED", "STATE_IN_USE", "STATE_AWAY", "STATE_FINISHED", "STATE_NO_SHOW"):
            self.assertIn(event, replay)
        self.assertTrue(any("'us_1002'" in line and "'PENDING_CHECKIN'" in line for line in sql))
        self.assertEqual(sum(line.count("'PENDING_CHECKIN'") for line in sql), 48)
        self.assertTrue(any("reserved_47" in line for line in sql))
        self.assertEqual(struct.unpack("!II", demo.floorplan()[16:24]), (800, 600))

    def test_peak_seed_keeps_complete_recent_history_without_future_events(self):
        for now in (dt.datetime(2026, 12, 21, 5, 21), dt.datetime(2026, 12, 21, 5, 51),
                    dt.datetime(2026, 12, 21, 11, 21), dt.datetime(2026, 12, 21, 11, 51)):
            with self.subTest(now=now), contextlib.redirect_stdout(io.StringIO()):
                sql = list(demo.seed_sql(now))
                booking_sql = "\n".join(line for line in sql if line.startswith("INSERT INTO booking ("))
                users_by_slot = defaultdict(set)
                for user, seat, start in re.findall(r"\(\d+,'([^']*)',(\d+),'([^']+)'", booking_sql):
                    users_by_slot[(int(seat) - 1) // 100, start].add(user)
                latest = now.replace(minute=now.minute // 30 * 30, second=0, microsecond=0)
                for offset in range(24):
                    slot = (latest - dt.timedelta(minutes=30 * offset)).strftime("%Y-%m-%d %H:%M:%S")
                    for zone_index in range(3):
                        self.assertGreaterEqual(len(users_by_slot[zone_index, slot]), 5,
                                                f"zone {zone_index} slot {slot}")
                replay = "".join(line for line in sql if line.startswith("INSERT INTO booking_event ("))
                event_times = [dt.datetime.fromisoformat(value) for value in
                               re.findall(r"\(\d+,'[^']+','[^']+','([^']+)'\)", replay)]
                self.assertLessEqual(max(event_times), now)

    def test_recorded_presence_has_real_peaks_region_and_weekend_differences(self):
        now = dt.datetime(2026, 12, 20, 6)
        with contextlib.redirect_stdout(io.StringIO()):
            sql = list(demo.seed_sql(now))
        bookings, events = {}, defaultdict(list)
        for line in sql:
            if line.startswith("INSERT INTO booking ("):
                for bid, seat, start, end in re.findall(r"\((\d+),'[^']*',(\d+),'([^']+)','([^']+)'", line):
                    bookings[int(bid)] = ((int(seat) - 1) // 100, dt.datetime.fromisoformat(start),
                                          dt.datetime.fromisoformat(end))
            elif line.startswith("INSERT INTO booking_event ("):
                for bid, event, at in re.findall(r"\((\d+),'(STATE_[^']+)','[^']+','([^']+)'\)", line):
                    events[int(bid)].append((dt.datetime.fromisoformat(at), event))
        used = defaultdict(float)
        for bid, timeline in events.items():
            zone, start, finish = bookings[bid]
            timeline.sort()
            for index, (at, event) in enumerate(timeline):
                if event != "STATE_IN_USE":
                    continue
                left = max(start, at)
                right = min(finish, timeline[index + 1][0] if index + 1 < len(timeline) else now)
                while left < right:
                    hour = left.replace(minute=0, second=0, microsecond=0)
                    until = min(right, hour + dt.timedelta(hours=1))
                    used[zone, hour + dt.timedelta(hours=8)] += (until - left).total_seconds() / 3600 / 48
                    left = until
        today = (now + dt.timedelta(hours=8)).date()
        history = {key: value for key, value in used.items() if key[1].date() < today}
        self.assertLessEqual(max(history.values()), 1)
        self.assertGreater(max(v for (z, _), v in history.items() if z == 0), .8)
        mean = lambda values: sum(values) / len(values)
        peak = lambda zone, weekend: mean([v for (z, hour), v in history.items()
                                          if z == zone and hour.hour in (11, 12, 18, 19)
                                          and (hour.weekday() >= 5) == weekend])
        quiet = mean([v for (z, hour), v in history.items() if z == 0 and hour.hour in (2, 3, 4)])
        self.assertGreater(peak(0, False), quiet + .5)
        self.assertGreater(peak(0, False), peak(0, True) + .15)
        self.assertGreater(peak(0, False), peak(2, False) + .25)

    def test_seed_creates_device_credential_with_backend_pbkdf2_and_deletes_before_zones(self):
        now = dt.datetime(2026, 12, 17, 8, 20)
        secret = "d" * 48
        with contextlib.redirect_stdout(io.StringIO()):
            sql = list(demo.seed_sql(now, "terminal-demo", secret))
        device_delete = next(i for i, line in enumerate(sql) if line.startswith("DELETE FROM device_session"))
        seat_delete = next(i for i, line in enumerate(sql) if line.startswith("DELETE FROM seat"))
        self.assertLess(device_delete, seat_delete)
        device_insert = next(line for line in sql if line.startswith("INSERT INTO device "))
        self.assertIn("'terminal-demo'", device_insert)
        self.assertIn(f"'{demo.ZONES[0][0]}'", device_insert)
        encoded = device_insert.split("'")[7]
        kind, rounds, salt, expected = encoded.split("$")
        self.assertEqual((kind, rounds), ("pbkdf2", "210000"))
        digest = hashlib.pbkdf2_hmac("sha256", secret.encode(), base64.b64decode(salt), int(rounds), dklen=32)
        self.assertEqual(base64.b64decode(expected), digest)

    def test_weekly_readiness_checks_the_actual_forecast_api(self):
        responses = [io.BytesIO(b'{"access_token":"test-token"}'),
                     io.BytesIO(json.dumps({"available": True, "series": [{}] * 168}).encode())]
        with patch.object(demo.urllib.request, "urlopen", side_effect=responses) as request:
            self.assertTrue(demo.weekly_ready({"WEB_PORT": "8081"}))
        forecast = request.call_args_list[1].args[0]
        self.assertIn("long-horizon-forecast?days=7&granularity=hour", forecast.full_url)
        self.assertEqual(forecast.get_header("Authorization"), "Bearer test-token")

    def test_weekly_readiness_rejects_unavailable_and_partial_results(self):
        for result in ({"available": False}, {"available": True, "series": [{}] * 24}):
            responses = [io.BytesIO(b'{"access_token":"test-token"}'),
                         io.BytesIO(json.dumps(result).encode())]
            with patch.object(demo.urllib.request, "urlopen", side_effect=responses):
                self.assertFalse(demo.weekly_ready({}))

    def test_start_prints_device_simulator_credentials_and_url(self):
        values = {
            "WEB_PORT": "8081",
            "SEATWISE_DEMO_DEVICE_CODE": "terminal-demo",
            "SEATWISE_DEMO_DEVICE_SECRET": "demo-device-secret-value",
        }
        output = io.StringIO()
        with patch.object(demo, "compose"), patch.object(demo, "database", return_value="1"), \
                patch.object(demo, "weekly_ready", return_value=True):
            with contextlib.redirect_stdout(output):
                demo.start(values)
        printed = output.getvalue()
        self.assertIn("http://127.0.0.1:8081/device", printed)
        self.assertIn("terminal-demo", printed)
        self.assertIn("demo-device-secret-value", printed)
        self.assertIn("我的预约", printed)

    def test_seat_code_uses_the_normal_signed_payload(self):
        secret = "s" * 48
        output = io.StringIO()
        with patch.object(demo, "database", return_value="148\n"), patch.object(demo.time, "time", return_value=1000):
            with contextlib.redirect_stdout(output):
                demo.issue_code("bkg_42", {"SEATWISE_SEAT_CODE_SECRET": secret})
        payload, signature = output.getvalue().strip().split(".")
        decode = lambda value: base64.urlsafe_b64decode(value + "=" * (-len(value) % 4))
        self.assertEqual(decode(payload), b"42:148:1600")
        self.assertEqual(decode(signature), hmac.digest(secret.encode(), payload.encode(), "sha256"))

    def test_release_check_blocks_default_credentials_but_allows_mock_artifacts(self):
        salt = b"release-test"
        digest = hashlib.pbkdf2_hmac("sha256", b"demo", salt, 10)
        encoded = f"pbkdf2$10${base64.b64encode(salt).decode()}${base64.b64encode(digest).decode()}"
        with patch.object(demo, "database", side_effect=lambda sql, *_: encoded if "password_hash" in sql else "0") as db:
            with self.assertRaisesRegex(SystemExit, "default demo password"):
                demo.check_release("release", Path(".env"))
            self.assertFalse(any("mock" in call.args[0] for call in db.call_args_list))


if __name__ == "__main__":
    unittest.main()

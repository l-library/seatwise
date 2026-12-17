"""Run without Docker: python -m unittest discover -s scripts -p test_demo.py."""

import base64
import contextlib
import datetime as dt
import hashlib
import hmac
import io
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

    def test_seed_contains_coherent_history_and_keeps_mock_models(self):
        now = dt.datetime(2026, 12, 17, 8, 20)
        with contextlib.redirect_stdout(io.StringIO()):
            sql = list(demo.seed_sql(now))
        self.assertEqual(sql[0], "SET time_zone = '+00:00'; START TRANSACTION;")
        self.assertEqual(sql[-1], "COMMIT;")
        replay = "".join(line for line in sql if line.startswith("INSERT INTO simulation_history_log"))
        self.assertIn("2026-11-19 00:00:00", replay)
        self.assertIn("2026-12-16 23:30:00", replay)
        self.assertNotIn("2026-12-17", replay)
        self.assertEqual(replay.count("演示场馆历史"), 28 * 48 * 3)
        model_deletes = [line for line in sql if line.startswith("DELETE FROM model_version")]
        self.assertEqual(model_deletes, ["DELETE FROM model_version WHERE model_version LIKE '%-test';"])
        self.assertTrue(any("STATE_IN_USE" in line and "STATE_FINISHED" in line for line in sql))
        self.assertTrue(any("'us_1002'" in line and "'PENDING_CHECKIN'" in line for line in sql))
        self.assertEqual(sum(line.count("'PENDING_CHECKIN'") for line in sql), 48)
        self.assertTrue(any("reserved_47" in line for line in sql))
        self.assertEqual(struct.unpack("!II", demo.floorplan()[16:24]), (800, 600))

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

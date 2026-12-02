"""Verify bounded request and sanitized output for the MiniMax qualification probe."""

import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from probe_minimax_m_plan import KEY_ENV, MAX_BODY_BYTES, URL, ProbeError, fetch, main, summarize


class MiniMaxQuotaProbeTest(unittest.TestCase):
    def test_reports_only_known_numeric_fields_and_balance_field_presence(self):
        payload = {
            "base_resp": {"status_code": 0, "status_msg": "private-message"},
            "credit_balance": {"masked_account": "private-account"},
            "private_id": "private-id",
            "model_remains": [
                {"model_name": "general", "current_interval_total_count": 0,
                 "current_interval_remaining_percent": 91.25, "weekly_remains_time": 604800_000},
                {"model_name": "private-bucket-name", "current_weekly_usage_count": 0,
                 "current_weekly_status": 3, "current_interval_remaining_percent": True,
                 "remains_time": "private-response-value"},
            ],
        }
        report = summarize(200, b'application/json; charset="UTF-8"', json.dumps(payload).encode())
        self.assertEqual("observed", report["outcome"])
        self.assertEqual(["credit_balance"], report["balance_fields_present"])
        self.assertEqual([
            {"bucket": "general", "fields": {"current_interval_total_count": 0,
                                             "current_interval_remaining_percent": 91.25,
                                             "weekly_remains_time": 604800_000}},
            {"bucket": "other", "fields": {"current_weekly_usage_count": 0, "current_weekly_status": 3}},
        ], report["quota_rows"])
        self.assertNotIn("private-", json.dumps(report))

    def test_http_200_with_provider_error_is_not_a_sample(self):
        body = b'{"base_resp":{"status_code":1004,"status_msg":"private request details"}}'
        self.assertEqual({"http_status": 200, "provider_status": 1004, "outcome": "provider_error"},
                         summarize(200, b"application/json", body))
        self.assertEqual({"http_status": 302, "outcome": "http_error"},
                         summarize(302, b"application/json", body))

    def test_malformed_and_ambiguous_samples_are_rejected(self):
        samples = [
            b'{"model_remains":[]}',
            b'{"base_resp":{"status_code":true},"model_remains":[]}',
            b'{"base_resp":{"status_code":0,"status_code":1004},"model_remains":[]}',
            b'{"base_resp":{"status_code":0},"model_remains":[{}]}',
            b'{"base_resp":{"status_code":0},"model_remains":[{"model_name":"general"}]}',
            b'{"base_resp":{"status_code":0},"model_remains":[{"model_name":"general","start_time":1}]}',
            b'{"base_resp":{"status_code":0},"model_remains":[{"model_name":"general","remains_time":NaN}]}',
            b'{"base_resp":{"status_code":0},"model_remains":[{"model_name":"\xff","remains_time":1}]}',
            b'{"base_resp":{"status_code":0},"model_remains":[]}{}',
        ]
        for sample in samples:
            with self.subTest(sample=sample):
                self.assertEqual("invalid_response", summarize(200, b"application/json", sample)["outcome"])
        valid_body = b'{"base_resp":{"status_code":0},"model_remains":[{"model_name":"general","current_interval_total_count":1}]}'
        for media_type in (b"text/html", b"application/json; invalid, text/html", b"application/json; charset=utf-16"):
            with self.subTest(media_type=media_type):
                self.assertEqual("invalid_response", summarize(200, media_type, valid_body)["outcome"])

    @patch("probe_minimax_m_plan.subprocess.Popen")
    def test_fixed_endpoint_keeps_the_key_on_stdin(self, popen):
        child = popen.return_value.__enter__.return_value
        child.wait.return_value = 0
        child.stdout = io.BytesIO(b'{}\n200\napplication/json; charset=utf-8')
        with patch.dict("os.environ", {KEY_ENV: "fixture-private-key", "SSLKEYLOGFILE": "/tmp/tls-fixture.log"}):
            self.assertEqual((200, b"application/json; charset=utf-8", b"{}"), fetch("fixture-private-key"))
        command, = popen.call_args.args
        self.assertEqual(["curl", "--disable"], command[:2])
        self.assertEqual(URL, command[-1])
        self.assertIn("--no-location", command)
        self.assertNotIn("fixture-private-key", " ".join(command))
        self.assertNotIn(KEY_ENV, popen.call_args.kwargs["env"])
        self.assertNotIn("SSLKEYLOGFILE", popen.call_args.kwargs["env"])
        self.assertIn(b"Authorization: Bearer fixture-private-key\n", child.stdin.write.call_args.args[0])

    @patch("probe_minimax_m_plan.subprocess.Popen")
    def test_unbounded_response_is_cut_off(self, popen):
        child = popen.return_value.__enter__.return_value
        child.stdout = io.BytesIO(b"x" * (MAX_BODY_BYTES + 1024))
        with self.assertRaisesRegex(ProbeError, "^response_too_large$"):
            fetch(None)
        child.kill.assert_called_once()

    @patch("probe_minimax_m_plan.fetch")
    def test_missing_or_multiline_key_fails_before_network(self, request):
        for key in ("", "test\nInjected: header"):
            with self.subTest(key=key), patch.dict("os.environ", {KEY_ENV: key}), patch("sys.stderr", new=io.StringIO()):
                with self.assertRaises(SystemExit):
                    main([])
        request.assert_not_called()

    @patch("probe_minimax_m_plan.fetch")
    def test_anonymous_capture_ignores_configured_key_and_exits_on_provider_error(self, request):
        request.return_value = (200, b"application/json", b'{"base_resp":{"status_code":1004}}')
        with patch.dict("os.environ", {KEY_ENV: "fixture-private-key"}), patch("sys.stdout", new=io.StringIO()) as out:
            self.assertEqual(1, main(["--anonymous"]))
        request.assert_called_once_with(None)
        report = json.loads(out.getvalue())
        self.assertFalse(report["authenticated_request"])
        self.assertEqual(1004, report["provider_status"])


    @staticmethod
    def run_probe(payload, *, status=200, media_type="application/json; charset=utf-8"):
        with tempfile.TemporaryDirectory() as directory:
            mock = Path(directory) / "curl"
            mock.write_text(f"#!{sys.executable}\n" + r"""
import os
import sys

args = sys.argv[1:]
assert args[0] == "--disable"
assert args[-1] == "https://www.minimax.io/v1/token_plan/remains"
assert args[args.index("--request") + 1] == "GET"
assert args[args.index("--proto") + 1] == "=https"
assert "--no-location" in args
assert not any(arg.startswith(("--data", "--form", "--upload-file")) for arg in args)
assert args[args.index("--header") + 1] == "@-"
assert "CLEVER_MINIMAX_M_PLAN_TEST_KEY" not in os.environ
assert "mock-m-plan-key" not in " ".join(args)
assert sys.stdin.buffer.read().splitlines() == [
    b"Accept: application/json",
    b"Content-Type: application/json",
    b"Authorization: Bearer mock-m-plan-key",
]
sys.stdout.write(os.environ["MOCK_MINIMAX_RESPONSE"])
sys.stdout.write("\n" + os.environ["MOCK_MINIMAX_STATUS"] + "\n" + os.environ["MOCK_MINIMAX_MEDIA_TYPE"])
""", encoding="utf-8")
            mock.chmod(0o700)
            cli = Path(__file__).resolve().parents[1] / "probe_minimax_m_plan.py"
            env = {**os.environ, "PATH": directory, KEY_ENV: "mock-m-plan-key",
                   "MOCK_MINIMAX_RESPONSE": json.dumps(payload), "MOCK_MINIMAX_STATUS": str(status),
                   "MOCK_MINIMAX_MEDIA_TYPE": media_type}
            return subprocess.run([sys.executable, str(cli)], env=env, capture_output=True,
                                  text=True, timeout=5)

    def test_cli_preserves_independent_official_quota_windows(self):
        # MiniMax documents a 5-hour and a 7-day window for text/speech,
        # but only the weekly limit for video and image.
        start = 1_800_000_000_000
        five_hours = 5 * 60 * 60 * 1000
        week = 7 * 24 * 60 * 60 * 1000
        general = {"model_name": "general", "start_time": start, "end_time": start + five_hours,
                   "weekly_start_time": start, "weekly_end_time": start + week,
                   "current_interval_remaining_percent": 91.25, "current_weekly_remaining_percent": 40}
        cases = {
            "active": [general],
            "five_hours_exhausted": [{**general, "current_interval_remaining_percent": 0}],
            "week_exhausted": [{**general, "current_weekly_remaining_percent": 0}],
            "five_hours_reset": [{**general, "start_time": start + five_hours,
                                 "end_time": start + 2 * five_hours, "current_interval_remaining_percent": 100}],
            "week_reset": [{**general, "start_time": start + week - five_hours // 2,
                            "end_time": start + week + five_hours // 2, "weekly_start_time": start + week,
                            "weekly_end_time": start + 2 * week, "current_weekly_remaining_percent": 100}],
            "weekly_only": [
                {"model_name": "video", "current_weekly_total_count": 20, "current_weekly_usage_count": 0,
                 "current_weekly_remaining_percent": 0, "weekly_end_time": start + week},
                {"model_name": "image", "current_weekly_total_count": 50, "current_weekly_usage_count": 35,
                 "current_weekly_remaining_percent": 70, "weekly_end_time": start + week},
            ],
            "zero_entitlement": [
                {"model_name": "video", "current_interval_total_count": 0, "current_weekly_total_count": 0,
                 "current_interval_remaining_percent": 100, "current_weekly_remaining_percent": 100,
                 "current_interval_status": 3, "current_weekly_status": 3},
            ],
        }
        for case, rows in cases.items():
            with self.subTest(case=case):
                payload = {"base_resp": {"status_code": 0}, "model_remains": rows}
                result = self.run_probe(payload)
                self.assertEqual(0, result.returncode, result.stderr)
                report = json.loads(result.stdout)
                self.assertEqual("observed", report["outcome"])
                self.assertEqual(0, report["provider_status"])
                self.assertTrue(report["authenticated_request"])
                self.assertEqual([{"bucket": row["model_name"],
                                   "fields": {name: value for name, value in row.items() if name != "model_name"}}
                                  for row in rows], report["quota_rows"])

    def test_cli_keeps_provider_count_conventions_raw_and_redacts_credits(self):
        # Official CLI source recognizes both remaining-count and consumed-count responses.
        for bucket, count in (("general", 20), ("MiniMax-M*", 80)):
            with self.subTest(bucket=bucket, count=count):
                payload = {
                    "base_resp": {"status_code": 0},
                    "model_remains": [{"model_name": bucket, "current_interval_total_count": 100,
                                       "current_interval_usage_count": count,
                                       "current_interval_remaining_percent": 20}],
                    "credits": {"balance": 79_187, "record": "private-account-marker"},
                }
                result = self.run_probe(payload)
                self.assertEqual(0, result.returncode, result.stderr)
                report = json.loads(result.stdout)
                self.assertEqual("observed", report["outcome"])
                self.assertEqual(count, report["quota_rows"][0]["fields"]["current_interval_usage_count"])
                self.assertEqual("general" if bucket == "general" else "other", report["quota_rows"][0]["bucket"])
                self.assertEqual(["credits"], report["balance_fields_present"])
                for private in ("79187", "private-account-marker", "mock-m-plan-key"):
                    self.assertNotIn(private, result.stdout + result.stderr)

    def test_cli_rejects_transport_and_provider_errors_without_returning_quota(self):
        payload = {
            "base_resp": {"status_code": 1004, "status_msg": "private-provider-message"},
            "model_remains": [{"model_name": "general", "current_interval_remaining_percent": 100}],
            "credits": 79187,
        }
        for status, media, outcome in (
            (200, "application/json", "provider_error"),
            (401, "application/json", "http_error"),
            (429, "application/json", "http_error"),
            (302, "application/json", "http_error"),
            (200, "text/html", "invalid_response"),
        ):
            with self.subTest(status=status, media=media):
                result = self.run_probe(payload, status=status, media_type=media)
                self.assertEqual(1, result.returncode, result.stderr)
                report = json.loads(result.stdout)
                self.assertEqual(outcome, report["outcome"])
                self.assertEqual(status, report["http_status"])
                self.assertNotIn("quota_rows", report)
                self.assertNotIn("balance_fields_present", report)
                for private in ("79187", "private-provider-message", "mock-m-plan-key"):
                    self.assertNotIn(private, result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()

"""Verify bounded request and sanitized output for the MiniMax qualification probe."""

import io
import json
from pathlib import Path
import sys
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


if __name__ == "__main__":
    unittest.main()

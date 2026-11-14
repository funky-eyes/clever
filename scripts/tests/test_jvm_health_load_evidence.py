"""Contract tests for the bounded, intentionally loopback-only release measurement."""
import contextlib
import io
import json
import sys
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import measure_jvm_health_load as probe


class _Handler(BaseHTTPRequestHandler):
    status_code = 200

    def do_GET(self):
        self.send_response(self.status_code if self.path == "/health" else 404)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(b'{"ok":true}')

    def log_message(self, *args):
        pass


class LocalHealthEvidenceTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), _Handler)
        cls.worker = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.worker.start()
        cls.url = "http://127.0.0.1:%d/health" % cls.server.server_port

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.worker.join(timeout=5)
        cls.server.server_close()

    def test_external_hosts_credentials_and_nonhealth_paths_are_rejected(self):
        invalid = (
            "https://example.com:443/health",
            "http://192.168.1.2:8080/health",
            "http://localhost/health",
            "http://localhost:8080/other",
            "http://localhost:8080/health?token=secret",
            "http://user:pass@localhost:8080/health",
            "http://localhost:8080/health#fragment",
            "ftp://localhost:8080/health",
            "http://localhost:65536/health",
        )
        for target in invalid:
            with self.subTest(target=target), self.assertRaises(probe.LoadEvidenceError):
                probe.validate_target(target)

    def test_per_request_limits_and_tls_constraints(self):
        for kwargs in (
            dict(total=0, concurrency=1, timeout=1),
            dict(total=2001, concurrency=1, timeout=1),
            dict(total=4, concurrency=5, timeout=1),
            dict(total=40, concurrency=33, timeout=1),
            dict(total=4, concurrency=1, timeout=0.1),
            dict(total=4, concurrency=1, timeout=float("nan")),
            dict(total=4, concurrency=1, timeout=11),
            dict(total=4, concurrency=1, timeout=1, ca_file="/tmp/example.pem"),
        ):
            with self.subTest(kwargs=kwargs), self.assertRaises(probe.LoadEvidenceError):
                probe.measure(self.url, **kwargs)

    def test_percentile_uses_nearest_rank_not_linear_extrapolation(self):
        self.assertEqual(probe.percentile_ms([], 95), 0.0)
        self.assertEqual(probe.percentile_ms([1, 2, 3, 4, 5], 50), 3)
        self.assertEqual(probe.percentile_ms([1, 2, 3, 4, 5], 95), 5)
        self.assertEqual(probe.percentile_ms([1, 2, 3, 4, 5], 99), 5)

    def test_real_local_server_json_and_optional_thresholds(self):
        _Handler.status_code = 200
        try:
            results = probe.measure(self.url, total=8, concurrency=3, timeout=3)
            self.assertEqual(results["requests"], 8)
            self.assertEqual(results["errors"], 0)
            self.assertEqual(results["status_counts"], {"200": 8})
            self.assertGreater(results["throughput_requests_per_second"], 0)
            self.assertLessEqual(results["latency_ms"]["p50"], results["latency_ms"]["p99"])
            self.assertIn("single client machine", results["scope_limitations"][1])
            with contextlib.redirect_stdout(io.StringIO()) as output:
                self.assertEqual(probe.main([
                    "--url", self.url, "--requests", "4", "--concurrency", "2",
                    "--max-error-rate", "0",
                ]), 0)
            record = json.loads(output.getvalue())
            self.assertEqual(record["thresholds_met"], True)
            self.assertEqual(record["thresholds"]["max_error_rate"], 0.0)
        finally:
            _Handler.status_code = 200

    def test_failures_are_measured_without_false_green(self):
        _Handler.status_code = 503
        try:
            with contextlib.redirect_stdout(io.StringIO()) as output:
                status = probe.main([
                    "--url", self.url, "--requests", "4", "--concurrency", "2",
                    "--max-error-rate", "0",
                ])
            result = json.loads(output.getvalue())
            self.assertEqual(status, 2)
            self.assertEqual(result["errors"], 4)
            self.assertEqual(result["status_counts"], {"503": 4})
            self.assertFalse(result["thresholds_met"])
        finally:
            _Handler.status_code = 200

    def test_invalid_thresholds_do_not_trigger_requests(self):
        for flag, value in (("--max-error-rate", "-1"),
                            ("--max-error-rate", "nan"),
                            ("--max-p99-ms", "0"),
                            ("--max-p99-ms", "inf")):
            with self.subTest(flag=flag, value=value):
                with contextlib.redirect_stderr(io.StringIO()):
                    result = probe.main(["--url", self.url, flag, value])
                self.assertEqual(result, 2)


if __name__ == "__main__":
    unittest.main()

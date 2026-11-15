"""No-network contract tests for explicitly approved two-host MCP sampling."""
import sys
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import measure_jvm_mcp_load as single
import measure_jvm_mcp_two_host as dual


A = "https://jvm-a.staging.internal:8443/mcp"
B = "https://jvm-b.staging.internal:9443/mcp"


class TwoHostEvidenceContracts(unittest.TestCase):
    def test_local_probe_stays_local_only_by_default(self):
        with self.assertRaises(single.McpLoadError):
            single.validate_endpoint(A)
        self.assertEqual(single.validate_endpoint(A, "jvm-a.staging.internal"),
                         ("jvm-a.staging.internal", 8443))
        for bad in (
            "http://jvm-a.staging.internal:8443/mcp",
            "https://jvm-b.staging.internal:8443/mcp",
            "https://jvm-a.staging.internal:8443/mcp?secret=abc",
            "https://user:pass@jvm-a.staging.internal:8443/mcp",
            "https://jvm-a.staging.internal:8443/health",
        ):
            with self.subTest(bad=bad), self.assertRaises(single.McpLoadError):
                single.validate_endpoint(bad, "jvm-a.staging.internal")

    def test_requires_explicit_approval_two_unique_hosts_and_bounds(self):
        args = [A, B, "jvm-a.staging.internal", "jvm-b.staging.internal"]
        with self.assertRaises(dual.McpLoadError):
            dual.validate_plan(*args, False, 10, 2)
        dual.validate_plan(*args, True, 10, 2)
        for altered in (
            ([A, A, args[2], args[2]], True, 10, 2),
            ([A, B, args[3], args[2]], True, 10, 2),
            ([A, B, "localhost", args[3]], True, 10, 2),
            (["https://localhost:8443/mcp", B, args[2], args[3]], True, 10, 2),
            (args, True, 1001, 2),
            (args, True, 10, 17),
            (args, True, 3, 4),
        ):
            with self.subTest(altered=altered), self.assertRaises(dual.McpLoadError):
                dual.validate_plan(*altered[0], altered[1], altered[2], altered[3])

    def test_two_parallel_samples_preserve_host_identity_and_redact_token(self):
        def mocked_measure(url, token, method, tool, requests, concurrency, timeout,
                           ca_file, approved_host=None, include_samples=False):
            self.assertEqual(token, "secret-synthetic-token")
            self.assertEqual(url.split("/")[2].split(":")[0], approved_host)
            self.assertEqual(method, "tools/list")
            return {"endpoint": url, "errors": 0, "requests": requests,
                    "latency_ms": {"p99": 4.5}, "status_counts": {"200": requests}}
        with patch.object(dual, "measure", side_effect=mocked_measure) as called:
            report = dual.sample_pair(
                A, B, "jvm-a.staging.internal", "jvm-b.staging.internal",
                approved=True, token="secret-synthetic-token", method="tools/list",
                tool=None, requests=8, concurrency=2, timeout=2, ca_file=None)
        self.assertEqual(called.call_count, 2)
        self.assertEqual(report["total_errors"], 0)
        self.assertEqual(len(report["hosts"]), 2)
        self.assertEqual(set(x["endpoint"] for x in report["hosts"]), {A, B})
        self.assertNotIn("secret-synthetic-token", repr(report))

    def test_opt_in_raw_samples_propagate_to_both_approved_hosts(self):
        def mocked_measure(url, token, method, tool, requests, concurrency, timeout,
                           ca_file, approved_host=None, include_samples=False):
            self.assertTrue(include_samples)
            self.assertIn(approved_host, ("jvm-a.staging.internal", "jvm-b.staging.internal"))
            return {"endpoint": url, "errors": 0, "requests": requests,
                    "samples": [{"request_id": 1, "status": 200,
                                 "latency_ms": 1.25, "error_kind": None}]}
        with patch.object(dual, "measure", side_effect=mocked_measure) as called:
            report = dual.sample_pair(
                A, B, "jvm-a.staging.internal", "jvm-b.staging.internal",
                approved=True, token="synthetic-token", method="tools/list",
                tool=None, requests=1, concurrency=1, timeout=2,
                ca_file=None, include_samples=True)
        self.assertEqual(called.call_count, 2)
        self.assertEqual([x["samples"][0]["latency_ms"] for x in report["hosts"]],
                         [1.25, 1.25])
        self.assertNotIn("synthetic-token", repr(report))

    def test_missing_or_invalid_token_rejected_before_network(self):
        with patch.object(dual, "measure") as mocked:
            for token in ("", "invalid\nheader", "x" * 8193):
                with self.subTest(token=token[:10]), self.assertRaises(dual.McpLoadError):
                    dual.sample_pair(
                        A, B, "jvm-a.staging.internal", "jvm-b.staging.internal",
                        approved=True, token=token, method="tools/list", tool=None,
                        requests=8, concurrency=2, timeout=2, ca_file=None)
        mocked.assert_not_called()


if __name__ == "__main__":
    unittest.main()

"""Offline report verifier contracts: no network, no credentials."""
import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import verify_jvm_mcp_evidence as verifier


def good_host(name):
    return {
        "kind": "bounded_authenticated_staging_mcp_v1",
        "endpoint": "https://" + name + ":8443/mcp",
        "method": "tools/list",
        "requests": 3,
        "errors": 1,
        "error_rate": round(1 / 3, 6),
        "status_counts": {"200": 2, "503": 1},
        "latency_ms": {"p50": 2.0, "p95": 8.0, "p99": 8.0, "max": 8.0},
        "samples": [
            {"request_id": 1, "status": 200, "latency_ms": 1.0, "error_kind": None},
            {"request_id": 2, "status": 200, "latency_ms": 2.0, "error_kind": None},
            {"request_id": 3, "status": 503, "latency_ms": 8.0,
             "error_kind": "invalid_mcp_response"},
        ],
    }


def good_report():
    return {
        "kind": "bounded_two_host_mcp_staging_evidence_v1",
        "approval": "operator-explicit-isolated-staging",
        "method": "tools/list",
        "requests_per_host": 3,
        "concurrency_per_host": 2,
        "hosts": [good_host("jvm-a.staging.internal"), good_host("jvm-b.staging.internal")],
        "total_errors": 2,
    }


class McpEvidenceVerifierTest(unittest.TestCase):
    def test_consistent_two_host_report_is_not_mislabelled_ga(self):
        self.assertEqual(verifier.audit_report(good_report()),
                         {"host_count": 2, "samples_checked": 6, "errors": 2,
                          "consistent": True, "ga_approved": False})

    def test_rejects_falsified_or_incomplete_report(self):
        changes = [
            lambda r: r.update(total_errors=1),
            lambda r: r["hosts"][0]["latency_ms"].update(p99=2.0),
            lambda r: r["hosts"][0]["status_counts"].update({"503": 0}),
            lambda r: r["hosts"][0]["samples"].pop(),
            lambda r: r["hosts"][0]["samples"][1].update(request_id=1),
            lambda r: r["hosts"][0]["samples"][2].update(status=200),
            lambda r: r["hosts"][0]["samples"][2].update(error_kind=None),
            lambda r: r["hosts"][0]["samples"][0].update(latency_ms=float("nan")),
            lambda r: r["hosts"][0]["samples"][0].update(authorization="Bearer secret"),
            lambda r: r["hosts"][1].update(endpoint=r["hosts"][0]["endpoint"]),
            lambda r: r["hosts"][1].update(
                endpoint="https://jvm-a.staging.internal:9443/mcp"),
            lambda r: r["hosts"][0].update(
                endpoint="https://credential@jvm-a.staging.internal:8443/mcp"),
            lambda r: r.update(requests_per_host=1001),
            lambda r: r.update(concurrency_per_host=17),
            lambda r: r.update(approval="none"),
        ]
        for change in changes:
            report = good_report()
            change(report)
            with self.subTest(change=changes.index(change)), self.assertRaises(
                    verifier.EvidenceError):
                verifier.audit_report(report)

    def test_http_200_invalid_mcp_response_counts_as_error(self):
        report = good_report()
        for host in report["hosts"]:
            host["samples"][2]["status"] = 200
            host["status_counts"] = {"200": 3}
        self.assertEqual(verifier.audit_report(report)["errors"], 2)

    def test_file_rejects_duplicate_members_nonfinite_and_truncated_samples(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "report.json"
            path.write_text(json.dumps(good_report()), encoding="utf-8")
            self.assertTrue(verifier.load_report(str(path))["consistent"])
            path.write_text('{"kind":"a","kind":"b"}', encoding="utf-8")
            with self.assertRaises(verifier.EvidenceError):
                verifier.load_report(str(path))
            path.write_text('{"latency_ms":NaN}', encoding="utf-8")
            with self.assertRaises(verifier.EvidenceError):
                verifier.load_report(str(path))
            path.write_bytes(b"x" * (verifier.MAX_FILE_BYTES + 1))
            with self.assertRaises(verifier.EvidenceError):
                verifier.load_report(str(path))

    def test_non200_and_transport_failures_are_accounted_for(self):
        report = good_report()
        for host in report["hosts"]:
            host["samples"][0] = {"request_id": 1, "status": None,
                                  "latency_ms": 1.0, "error_kind": "transport_error"}
            host["errors"] = 2
            host["error_rate"] = round(2 / 3, 6)
            host["status_counts"] = {"transport": 1, "200": 1, "503": 1}
        report["total_errors"] = 4
        self.assertEqual(verifier.audit_report(report)["errors"], 4)


if __name__ == "__main__":
    unittest.main()

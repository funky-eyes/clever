"""Fail-closed contracts for the bounded authenticated JVM MCP sample."""
import json
import sys
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import measure_jvm_mcp_load as probe


class AuthenticatedMcpLoadTest(unittest.TestCase):
    def test_only_loopback_https_mcp_url_is_accepted(self):
        self.assertEqual(probe.validate_endpoint("https://localhost:8443/mcp"),
                         ("localhost", 8443))
        for bad in ("http://localhost:8443/mcp",
                    "https://example.com:443/mcp",
                    "https://127.0.0.2:8443/mcp",
                    "https://localhost/mcp",
                    "https://localhost:8443/health",
                    "https://user:pass@localhost:8443/mcp",
                    "https://localhost:8443/mcp?access_token=abc",
                    "https://localhost:8443/mcp#fragment",
                    "https://localhost:65536/mcp"):
            with self.subTest(bad=bad), self.assertRaises(probe.McpLoadError):
                probe.validate_endpoint(bad)

    def test_request_payload_is_bounded_and_synthetic(self):
        listing = json.loads(probe.request_payload("tools/list", 2, None))
        self.assertEqual(listing["method"], "tools/list")
        self.assertEqual(listing["params"]["_meta"][
            "io.modelcontextprotocol/protocolVersion"], "2026-07-28")
        self.assertEqual(listing["params"]["_meta"][
            "io.modelcontextprotocol/clientCapabilities"], {})
        call = json.loads(probe.request_payload("tools/call", 3, "sample_tool"))
        self.assertEqual(call["params"]["name"], "sample_tool")
        self.assertEqual(call["params"]["arguments"], {})
        self.assertEqual(call["params"]["_meta"][
            "io.modelcontextprotocol/protocolVersion"], "2026-07-28")
        for name in ("", "unsafe\nheader", "other/tool", "x" * 129):
            with self.subTest(name=name), self.assertRaises(probe.McpLoadError):
                probe.request_payload("tools/call", 1, name)
        with self.assertRaises(probe.McpLoadError):
            probe.request_payload("tasks/list", 1, None)

    def test_http_request_has_dual_accept_and_correlated_metadata(self):
        class Response:
            status = 200

            def getheader(self, name, default=""):
                return "application/json" if name == "content-type" else default

            def read(self, _):
                return b'{"jsonrpc":"2.0","id":7,"result":{"tools":[]}}'

        class Connection:
            headers = None
            body = None

            def request(self, method, path, body, headers):
                self.headers = headers
                self.body = json.loads(body)
                self.method = method
                self.path = path

            def getresponse(self):
                return Response()

            def close(self):
                pass

        connection = Connection()
        with patch.object(probe.http.client, "HTTPSConnection", return_value=connection):
            status, _, error = probe.send_once("127.0.0.1", 8443, object(),
                                                "test-token", "tools/list", None, 7, 1)
        self.assertEqual((status, error), (200, None))
        self.assertEqual((connection.method, connection.path), ("POST", "/mcp"))
        self.assertEqual(connection.headers["Accept"], "application/json, text/event-stream")
        self.assertEqual(connection.headers["MCP-Protocol-Version"], "2026-07-28")
        self.assertEqual(connection.headers["MCP-Method"], "tools/list")
        self.assertEqual(connection.body["params"]["_meta"][
            "io.modelcontextprotocol/protocolVersion"], "2026-07-28")
        self.assertEqual(connection.body["params"]["_meta"][
            "io.modelcontextprotocol/clientCapabilities"], {})

    def test_response_requires_correlated_jsonrpc_success(self):
        def body(request_id, result):
            return json.dumps({"jsonrpc": "2.0", "id": request_id,
                               "result": result}).encode("utf-8")
        self.assertTrue(probe.validate_response(
            200, "application/json", body(9, {"tools": []}), 9, "tools/list"))
        self.assertTrue(probe.validate_response(
            200, "application/json", body(10, {"content": []}), 10, "tools/call"))
        for status, mime, raw, method in (
            (401, "application/json", body(9, {"tools": []}), "tools/list"),
            (200, "text/plain", body(9, {"tools": []}), "tools/list"),
            (200, "application/json", body(8, {"tools": []}), "tools/list"),
            (200, "application/json", body(9, {"tools": {}}), "tools/list"),
            (200, "application/json", body(9, {"content": [], "isError": True}), "tools/call"),
            (200, "application/json", b"not-json", "tools/list"),
            (200, "application/json", b"[]" , "tools/list"),
            (200, "x-application/json", body(9, {"tools": []}), "tools/list"),
            (200, "application/json", b'{"jsonrpc":"2.0","id":9,"id":9,"result":{"tools":[]}}', "tools/list"),
            (200, "application/json", b'{"jsonrpc":"2.0","id":9,"result":{"tools":[],"tools":[]}}', "tools/list"),
            (200, "application/json", b'{"jsonrpc":"2.0","id":9,"result":{"tools":NaN}}', "tools/list"),
        ):
            with self.subTest(status=status, method=method, raw=raw):
                self.assertFalse(probe.validate_response(status, mime, raw, 9, method))
        self.assertFalse(probe.validate_response(200, "application/json",
                                                 b"x" * (probe.MAX_RESPONSE + 1),
                                                 1, "tools/list"))

    def test_rejects_unbounded_requests_and_bad_token(self):
        options = dict(url="https://localhost:8443/mcp", token="fixture-token",
                       method="tools/list", tool=None, requests=3,
                       concurrency=2, timeout=1.0, ca_file=None)
        for k, v in (("requests", 0), ("requests", 1001),
                     ("concurrency", 17), ("concurrency", 4),
                     ("timeout", 0.1), ("timeout", float("nan")),
                     ("token", ""), ("token", "bad\r\nsecret")):
            with self.subTest(k=k), self.assertRaises(probe.McpLoadError):
                probe.measure(**{**options, k: v})

    def test_opt_in_samples_preserve_request_identity_and_redact_data(self):
        # The request results can complete out of order under concurrency.
        # Stable request IDs, not completion order, identify independent samples.
        with patch.object(probe.ssl, "create_default_context", return_value=object()), \
             patch.object(probe, "send_once", side_effect=[
                 (200, 1.0, None), (503, 8.0, "invalid_mcp_response"),
                 (None, 12.0, "transport_error")
             ]):
            report = probe.measure("https://localhost:8443/mcp",
                                   "secret-synthetic-credential", "tools/list", None,
                                   3, 1, 1, None, include_samples=True)
        self.assertEqual(report["requests"], 3)
        self.assertEqual(report["errors"], 2)
        self.assertEqual([sample["request_id"] for sample in report["samples"]], [1, 2, 3])
        self.assertEqual(report["samples"], [
            {"request_id": 1, "status": 200, "latency_ms": 1.0, "error_kind": None},
            {"request_id": 2, "status": 503, "latency_ms": 8.0,
             "error_kind": "invalid_mcp_response"},
            {"request_id": 3, "status": None, "latency_ms": 12.0,
             "error_kind": "transport_error"},
        ])
        self.assertNotIn("secret-synthetic-credential", json.dumps(report))
        with patch.object(probe.ssl, "create_default_context", return_value=object()), \
             patch.object(probe, "send_once", return_value=(200, 1.0, None)):
            default_report = probe.measure("https://localhost:8443/mcp",
                                           "secret-synthetic-credential", "tools/list", None,
                                           1, 1, 1, None)
        self.assertNotIn("samples", default_report)

    def test_metrics_and_error_reporting_with_mocked_loopback(self):
        with patch.object(probe.ssl, "create_default_context", return_value=object()), \
             patch.object(probe, "send_once", side_effect=[
                 (200, 1.0, None), (200, 2.0, None),
                 (503, 8.0, "invalid_mcp_response"), (None, 12.0, "transport_error")
             ]):
            report = probe.measure("https://localhost:8443/mcp",
                                   "fixture-token", "tools/list", None,
                                   4, 1, 1, None)
        self.assertEqual(report["requests"], 4)
        self.assertEqual(report["errors"], 2)
        self.assertEqual(report["error_rate"], 0.5)
        self.assertEqual(report["status_counts"], {"200": 2, "503": 1, "transport": 1})
        self.assertEqual(report["latency_ms"]["p95"], 12)
        self.assertEqual(report["latency_ms"]["p50"], 2)
        self.assertNotIn("fixture-token", json.dumps(report))


if __name__ == "__main__":
    unittest.main()

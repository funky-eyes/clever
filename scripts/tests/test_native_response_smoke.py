"""Exact Native MCP/management response regressions, stdlib-only."""
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile
from threading import Thread
import unittest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from verify_native_smoke_response import ResponseError, ToolListPending, check_response, strict_object


def rpc(i, result):
    return {"jsonrpc": "2.0", "id": i, "result": result}


class NativeResponseVerifierTest(unittest.TestCase):
    def check(self, kind, status, payload, **kwargs):
        check_response(json.dumps(payload).encode(), kind, status, **kwargs)

    def test_health_requires_http_200_and_exact_unambiguous_json(self):
        self.check("health", 200, {"status": "UP", "protocol": "2026-07-28"})
        invalid = (
            (206, {"status": "UP", "protocol": "2026-07-28"}),
            (302, {"status": "UP", "protocol": "2026-07-28"}),
            (503, {"status": "UP", "protocol": "2026-07-28"}),
            (200, {"status": "DOWN", "protocol": "2026-07-28",
                   "detail": '"status":"UP"'}),
            (200, {"status": "UP", "protocol": "2025-11-25",
                   "detail": '"protocol":"2026-07-28"'}),
            (200, {"status": True, "protocol": "2026-07-28"}),
            (200, {"status": "UP", "protocol": "2026-07-28", "error": "unhealthy"}),
        )
        for status, payload in invalid:
            with self.subTest(status=status, payload=payload), self.assertRaises(ResponseError):
                self.check("health", status, payload)
        for raw in (
            b'{"status":"DOWN","status":"UP","protocol":"2026-07-28"}',
            b'{"status":"UP","protocol":"2026-07-28","protocol":"2025-11-25"}',
            b'{"status":"UP","protocol":"2026-07-28","extra":NaN}',
            b'not JSON',
        ):
            with self.subTest(raw=raw), self.assertRaises(ResponseError):
                check_response(raw, "health", 200)

    def test_valid_mcp_responses(self):
        self.check("mcp-discover", 200, rpc(1, {"resultType": "complete",
                   "supportedVersions": ["2026-07-28"]}), request_id=1)
        for i, name in ((2, None), (3, "native_smoke_local"), (5, "remote_smoke")):
            self.check("mcp-list", 200, rpc(i, {"resultType": "complete",
                       "tools": [{"name": name}] if name else []}),
                       request_id=i, expected_name=name)
        for i, source, schema in ((4, "native-smoke", False),
                                  (6, "federated-native-smoke", False),
                                  (7, "openapi-native-smoke", True)):
            result = {"resultType": "complete", "isError": False, "content": [],
                      "structuredContent": {"source": source}}
            if schema:
                result["_meta"] = {"outputSchemaValid": True}
            self.check("mcp-call", 200, rpc(i, result), request_id=i,
                       expected_source=source, require_output_schema=schema)

    def test_valid_management_responses(self):
        self.check("tool-create", 201, {"id": "uuid", "name": "native_smoke_local"},
                   expected_name="native_smoke_local")
        self.check("gateway-create", 200, {"id": "uuid", "name": "native_smoke_gateway",
                                           "tool_count": 1}, expected_name="native_smoke_gateway")
        self.check("openapi-import", 201, {"dry_run": False, "created": 1,
                "updated": 0, "tools": [{"name": "openapi_smoke", "action": "created"}]},
                expected_name="openapi_smoke")

    def test_non_json_duplicate_non_finite_and_oversize_are_rejected(self):
        for blob in (b'{"a":1,"a":2}', b'{"x":{"a":1,"a":2}}', b'{"x":NaN}',
                     b'{"x":Infinity}', b'{"x":1e999}', b'null', b'[]', b'not json', b'\xff',
                     b'{"x":"' + b'a' * (1024 * 1024) + b'"}'):
            with self.subTest(length=len(blob)), self.assertRaises(ResponseError):
                strict_object(blob)

    def test_rpc_must_match_id_and_be_successful(self):
        base = rpc(3, {"resultType": "complete", "tools": [{"name": "native_smoke_local"}]})
        for mutation in ({"id": True}, {"id": 2}, {"jsonrpc": "1.0"},
                         {"error": {"code": -32603}},
                         {"result": {"resultType": "partial", "tools": []}},
                         {"result": {"resultType": "complete", "tools": {}}},
                         {"result": {"resultType": "complete", "tools": [
                             {"name": "native_smoke_local"}, {"name": "native_smoke_local"}]}}):
            with self.subTest(mutation=mutation), self.assertRaises(ResponseError):
                self.check("mcp-list", 200, dict(base, **mutation), request_id=3,
                           expected_name="native_smoke_local")

    def test_call_source_and_openapi_schema_are_mandatory(self):
        result = {"resultType": "complete", "isError": False, "content": [],
                  "structuredContent": {"source": "openapi-native-smoke"},
                  "_meta": {"outputSchemaValid": True}}
        for mutation in ({"isError": True}, {"content": None},
                         {"structuredContent": {"source": "other"}},
                         {"_meta": {"outputSchemaValid": False}},
                         {"_meta": {"outputSchemaValid": 1}}, {"_meta": {}}):
            with self.subTest(mutation=mutation), self.assertRaises(ResponseError):
                self.check("mcp-call", 200, rpc(7, dict(result, **mutation)), request_id=7,
                           expected_source="openapi-native-smoke", require_output_schema=True)

    def test_management_false_positive_and_wrong_http_status_are_rejected(self):
        cases = (
            ("tool-create", 200, {"id": "uuid", "name": "native_smoke_local"}, "native_smoke_local"),
            ("tool-create", 201, {"id": "uuid", "name": "native_smoke_local", "error": "failed"}, "native_smoke_local"),
            ("gateway-create", 200, {"id": "uuid", "name": "native_smoke_gateway", "tool_count": True}, "native_smoke_gateway"),
            ("openapi-import", 200, {"dry_run": True, "created": 0, "updated": 0, "tools": []}, "openapi_smoke"),
            ("openapi-import", 201, {"dry_run": False, "created": True, "updated": 0, "tools": [
                {"name": "openapi_smoke", "action": "created"}]}, "openapi_smoke"),
        )
        for kind, status, payload, name in cases:
            with self.subTest(kind=kind, payload=payload), self.assertRaises(ResponseError):
                self.check(kind, status, payload, expected_name=name)
        valid = rpc(1, {"resultType": "complete", "supportedVersions": ["2026-07-28"]})
        for code in (201, 204, 302, 401, 403, 500):
            with self.subTest(code=code), self.assertRaises(ResponseError):
                self.check("mcp-discover", code, valid, request_id=1)

    def test_cli_success_and_failure(self):
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / "response.json"
            target.write_text(json.dumps(rpc(4, {"resultType": "complete", "isError": False,
                "content": [], "structuredContent": {"source": "native-smoke"}})))
            command = [sys.executable, str(ROOT / "verify_native_smoke_response.py"),
                       "--file", str(target), "--kind", "mcp-call", "--http-status", "200",
                       "--id", "4", "--expected-source", "native-smoke"]
            good = subprocess.run(command, capture_output=True, text=True, timeout=4)
            bad = subprocess.run(command[:-1] + ["wrong"], capture_output=True, text=True, timeout=4)
            self.assertEqual(0, good.returncode, good.stderr)
            self.assertEqual(1, bad.returncode, bad.stderr)
            self.assertNotIn("Traceback", bad.stderr)

    def test_snapshot_unavailable_is_pending_only_for_a_named_list_probe(self):
        body = b'{"detail":"Data-plane snapshot unavailable"}'
        probe = dict(request_id=8, expected_name="openapi_smoke", wait_for_tool=True)
        with self.assertRaises(ToolListPending):
            check_response(body, "mcp-list", 503, **probe)
        for kind, status, payload, kwargs in (
            ("mcp-call", 503, body, probe),
            ("openapi-import", 503, body, probe),
            ("mcp-list", 502, body, probe),
            ("mcp-list", 503, body, dict(probe, wait_for_tool=False)),
            ("mcp-list", 503, body, dict(probe, expected_name=None)),
            ("mcp-list", 503, body, dict(probe, request_id=True)),
            ("mcp-list", 503, b'{"detail":"Service unavailable"}', probe),
            ("mcp-list", 503, body[:-1] + b',"result":{}}', probe),
            ("mcp-list", 503, body[:-1] + b',"detail":"Data-plane snapshot unavailable"}', probe),
            ("mcp-list", 503, b'not json', probe),
        ):
            with self.subTest(kind=kind, status=status, body=payload, kwargs=kwargs):
                with self.assertRaises(ResponseError) as error:
                    check_response(payload, kind, status, **kwargs)
                self.assertNotIsInstance(error.exception, ToolListPending)

    def test_snapshot_wait_accepts_missing_tool_and_correlated_snapshot_change_as_pending(self):
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / "response.json"
            command = [sys.executable, str(ROOT / "verify_native_smoke_response.py"),
                       "--file", str(target), "--kind", "mcp-list", "--http-status", "200",
                       "--id", "3", "--expected-name", "fixture", "--wait-for-tool"]
            changed = {"jsonrpc": "2.0", "id": 3, "error": {
                "code": -32003, "message": "Caller snapshot changed during request"}}
            for body, expected in (
                (rpc(3, {"resultType": "complete", "tools": []}), 3),
                (rpc(3, {"resultType": "complete", "tools": [{"name": "fixture"}]}), 0),
                (rpc(3, {"resultType": "complete", "tools": [{"name": "fixture"}] * 2}), 1),
                (rpc(3, {"resultType": "complete", "tools": [None]}), 1),
                (rpc(4, {"resultType": "complete", "tools": []}), 1),
                (changed, 3),
                (dict(changed, id=4), 1),
                (dict(changed, jsonrpc="1.0"), 1),
                (dict(changed, result={}), 1),
                (dict(changed, error={"code": -32003, "message": "Forbidden"}), 1),
                (dict(changed, error=dict(changed["error"], code=-32003.0)), 1),
            ):
                with self.subTest(body=body):
                    target.write_text(json.dumps(body))
                    result = subprocess.run(command, capture_output=True, text=True, timeout=4)
                    self.assertEqual(expected, result.returncode, result.stderr)
            target.write_text(json.dumps(changed))
            result = subprocess.run(command[:-1], capture_output=True, text=True, timeout=4)
            self.assertEqual(1, result.returncode, result.stderr)


class NativeSmokeWiringTest(unittest.TestCase):
    def test_installed_smoke_waits_only_for_snapshot_visibility(self):
        shell = (ROOT / "smoke-native.sh").read_text()
        functions = "\n".join(re.findall(
            r"(?ms)^(?:smoke_curl|smoke_response|smoke_monotonic_ns|smoke_wait_for_tool)\(\) \{.*?^\}", shell))
        unavailable = {"detail": "Data-plane snapshot unavailable"}
        missing = rpc(8, {"resultType": "complete", "tools": []})
        visible = rpc(8, {"resultType": "complete", "tools": [{"name": "openapi_smoke"}]})
        requests = []

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                requests.append((self.path, request["method"], request["id"]))
                status, body = responses.pop(0) if responses else (500, {})
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(json.dumps(body).encode())

        with tempfile.TemporaryDirectory() as tmp, HTTPServer(("127.0.0.1", 0), Handler) as server:
            thread = Thread(target=server.serve_forever, args=(0.05,), daemon=True)
            thread.start()
            try:
                for first, elapsed_ms, second, expected, probes in (
                    ((503, unavailable), None, visible, 0, 2),
                    ((503, unavailable), 6000, visible, 1, 1),
                    ((503, {"detail": "overloaded"}), None, visible, 1, 1),
                    ((200, missing), 4900, visible, 0, 2),
                    ((200, missing), 4900, missing, 1, 2),
                ):
                    with self.subTest(first=first, elapsed_ms=elapsed_ms, second=second):
                        requests.clear()
                        responses = [first, (200, second)]
                        out = Path(tmp) / "list.json"
                        out.unlink(missing_ok=True)
                        pauses = Path(tmp) / "pauses"
                        pauses.unlink(missing_ok=True)
                        # Start at 10.9 s. A pending list at 15.8 s still has 100 ms
                        # to go, though timestamps rounded down differ by 5 seconds.
                        clock = "" if elapsed_ms is None else f"""
pauses=$2
smoke_monotonic_ns() {{
  if [ ! -s "$list_file" ]; then echo 10900000000
  elif [ -s "$pauses" ]; then echo 15900000000
  else echo {10_900_000_000 + elapsed_ms * 1_000_000}
  fi
}}
date() {{ echo $(( $(smoke_monotonic_ns) / 1000000000 )); }}
sleep() {{ echo "$1" >> "$pauses"; }}
"""
                        command = f"""set -eu
{functions}
BASE_URL=http://127.0.0.1:{server.server_port}
SMOKE_TOKEN=test
MCP_META='"_meta":{{}}'
{clock}
smoke_wait_for_tool "$1" 8 openapi_smoke
"""
                        result = subprocess.run(["sh", "-c", command, "smoke", str(out), str(pauses)],
                                                cwd=ROOT.parent, timeout=6, capture_output=True, text=True)
                        self.assertEqual(expected, result.returncode, result.stderr)
                        self.assertEqual([("/mcp", "tools/list", 8)] * probes, requests)
                        if elapsed_ms is not None and expected == 1:
                            self.assertIn("within the snapshot window", result.stderr)
                        if elapsed_ms == 4900:
                            self.assertEqual([0.1], list(map(float, pauses.read_text().split())))
            finally:
                server.shutdown()
                thread.join(timeout=2)

    def test_openapi_smoke_request_is_a_single_valid_json_document(self):
        # Verify the real shell fixture before it reaches packaged JVM or Native
        # acceptance. Previous lenient parsing hid an extra closing brace.
        shell = (ROOT / "smoke-native.sh").read_text()
        matches = [line for line in shell.splitlines()
                   if "--data " in line and "openapi-payload.json" in line]
        self.assertEqual(1, len(matches))
        match = re.search(r'--data "((?:\\.|[^"\\])*)"', matches[0])
        self.assertIsNotNone(match)
        wire_json = match.group(1).replace(r'\"', '"').replace("$MOCK_PORT", "18081")

        def unique_pairs(pairs):
            result = {}
            for name, value in pairs:
                if name in result:
                    raise ValueError("duplicate field in OpenAPI smoke fixture: " + name)
                result[name] = value
            return result

        spec = json.loads(wire_json, object_pairs_hook=unique_pairs,
                          parse_constant=lambda value: self.fail("non-finite JSON: " + value))
        self.assertEqual("3.0.3", spec["openapi"])
        self.assertEqual("openapi_smoke",
                         spec["paths"]["/openapi-payload.json"]["get"]["operationId"])
        schema = (spec["paths"]["/openapi-payload.json"]["get"]
                  ["responses"]["200"]["content"]["application/json"]["schema"])
        self.assertEqual("string", schema["properties"]["source"]["type"])
        self.assertEqual("boolean", schema["properties"]["ok"]["type"])
        self.assertEqual(["source", "ok"], schema["required"])

    def test_exact_candidate_validates_health_and_each_positive_response(self):
        shell = (ROOT / "smoke-native.sh").read_text()
        items = (("MCP_DISCOVERY", "mcp-discover", 1), ("MCP_TOOLS", "mcp-list", 2),
                 ("TOOL_CREATE", "tool-create", None),
                 ("TOOL_CALL", "mcp-call", 4), ("GATEWAY_CREATE", "gateway-create", None),
                 ("FEDERATED_CALL", "mcp-call", 6),
                 ("OPENAPI_IMPORT", "openapi-import", None), ("OPENAPI_CALL", "mcp-call", 7))
        self.assertEqual(len(items) + 2, shell.count("python3 scripts/verify_native_smoke_response.py"))
        health_check = 'python3 scripts/verify_native_smoke_response.py --file "$HEALTH" --kind health --http-status 200'
        self.assertIn(health_check, shell)
        self.assertIn("health_status=$(smoke_curl -sS -o", shell)
        self.assertIn('if [ "$health_status" = "200" ]; then', shell)
        self.assertLess(shell.index(health_check),
                        shell.index("python3 scripts/verify_logback_startup.py"))
        for name, kind, request_id in items:
            with self.subTest(name=name):
                self.assertIn('smoke_response "$' + name + '" ', shell)
                self.assertIn('--file "$' + name + '" --kind ' + kind, shell)
                if request_id is not None:
                    self.assertIn('--kind ' + kind + ' --id ' + str(request_id), shell)
                self.assertNotRegex(shell, r'(?m)^[ \t]*grep -q [^\n]*"\$' + name + '"')
        for command in ('smoke_wait_for_tool "$TOOL_LIST" 3 native_smoke_local',
                        'smoke_wait_for_tool "$FEDERATED_LIST" 5 remote_smoke',
                        'smoke_wait_for_tool "$OPENAPI_LIST" 8 openapi_smoke'):
            self.assertIn(command, shell)
        self.assertIn('--expected-source openapi-native-smoke --require-output-schema', shell)
        self.assertIn('if [ "$actual_status" != "$expected_status" ]; then', shell)


if __name__ == "__main__":
    unittest.main()

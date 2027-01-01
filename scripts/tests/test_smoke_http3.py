"""Stdlib-only HTTP/3 smoke result contract checks; no UDP service required."""

import asyncio
import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from smoke_http3 import (MAX_RESPONSE_BYTES, PendingResponse, SmokeFailure,
                         mcp_request, parse_http3_status, validate_discovery, validate_health,
                         validate_tools_list, validate_tool_call)


class Http3SmokeResponseContractTest(unittest.TestCase):
    def test_health_accepts_expected_version(self):
        validate_health(200, b'{"status":"UP","protocol":"2026-07-28"}')

    def test_health_rejects_status_or_version_drift(self):
        for status, payload in [(503, b'{"status":"UP","protocol":"2026-07-28"}'),
                                (200, b'{"status":"DOWN","protocol":"2026-07-28"}'),
                                (200, b'{"status":"UP","protocol":"2025-11-25"}')]:
            with self.subTest(status=status, payload=payload), self.assertRaises(SmokeFailure):
                validate_health(status, payload)

    def test_health_rejects_non_json_and_excessive_body(self):
        for payload in (b'<html>not json</html>', b'null', b'[' + b' ' * (1024 * 1024) + b']'):
            with self.subTest(size=len(payload)), self.assertRaises(SmokeFailure):
                validate_health(200, payload)

    def test_rejects_duplicate_json_members_and_non_finite_values(self):
        invalid = (
            b'{"status":"DOWN","status":"UP","protocol":"2026-07-28"}',
            b'{"status":"UP","protocol":"2026-07-28","extra":NaN}',
            b'{"status":"UP","protocol":"2026-07-28","extra":Infinity}',
            b'{"status":"UP","protocol":"2026-07-28","extra":-Infinity}',
        )
        for payload in invalid:
            with self.subTest(payload=payload), self.assertRaises(SmokeFailure):
                validate_health(200, payload)

    def test_discovery_accepts_complete_mcp_result(self):
        validate_discovery(200, json.dumps({"jsonrpc": "2.0", "id": 1, "result": {
            "resultType": "complete", "supportedVersions": ["2026-07-28"]}}).encode())

    def test_discovery_rejects_http_failure_rpc_error_and_missing_version(self):
        base = {"jsonrpc": "2.0", "id": 1, "result": {
            "resultType": "complete", "supportedVersions": ["2026-07-28"]}}
        cases = [
            (500, base),
            (200, {"jsonrpc": "2.0", "id": 1, "error": {"code": -32603}}),
            (200, {"jsonrpc": "2.0", "id": 2, "result": base["result"]}),
            (200, {"jsonrpc": "2.0", "id": 1, "result": {"resultType": "complete", "supportedVersions": ["2025-11-25"]}}),
            (200, {"jsonrpc": "2.0", "id": 1, "result": {"resultType": "partial", "supportedVersions": ["2026-07-28"]}}),
        ]
        for status, payload in cases:
            with self.subTest(status=status, payload=payload), self.assertRaises(SmokeFailure):
                validate_discovery(status, json.dumps(payload).encode())



class Http3SmokeFailClosedContractTest(unittest.TestCase):
    def test_enabled_http3_requires_explicit_probe_port_before_server_start(self):
        import os
        import subprocess
        root = Path(__file__).resolve().parents[2]
        env = os.environ.copy()
        env.update(CLEVER_HTTP3_ENABLED="true", CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN="test-only")
        env.pop("CLEVER_SMOKE_HTTP3_PORT", None)
        result = subprocess.run(
            ["sh", str(root / "scripts/smoke-native.sh"), sys.executable],
            cwd=root, env=env, capture_output=True, text=True, timeout=3,
        )
        self.assertEqual(2, result.returncode)
        self.assertIn("CLEVER_SMOKE_HTTP3_PORT was not configured", result.stderr)

    def test_missing_http3_client_fails_before_starting_native_executable(self):
        import os
        import subprocess
        root = Path(__file__).resolve().parents[2]
        env = os.environ.copy()
        env.update(CLEVER_HTTP3_ENABLED="true", CLEVER_HTTP3_PORT="8443", CLEVER_SMOKE_HTTP3_PORT="8443",
                   CLEVER_SMOKE_PYTHON="/not/a/python-interpreter",
                   CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN="test-only")
        result = subprocess.run(
            ["sh", str(root / "scripts/smoke-native.sh"), sys.executable],
            cwd=root, env=env, capture_output=True, text=True, timeout=3,
        )
        self.assertEqual(2, result.returncode)
        self.assertIn("requires aioquic", result.stderr)

    def native_probe_preflight(self, **overrides):
        import os
        import subprocess
        root = Path(__file__).resolve().parents[2]
        env = os.environ.copy()
        for key in ("CLEVER_TLS_CERT", "CLEVER_TLS_KEY", "CLEVER_JWT_SECRET",
                    "CLEVER_BOOTSTRAP_ADMIN_USERNAME", "CLEVER_BOOTSTRAP_ADMIN_PASSWORD"):
            env.pop(key, None)
        env.update(
            CLEVER_PORT="8080",
            CLEVER_HTTP3_PORT="8443",
            CLEVER_SMOKE_BASE_URL="http://127.0.0.1:8080",
            CLEVER_HTTP3_ENABLED="true",
            CLEVER_SMOKE_HTTP3_PORT="8443",
            CLEVER_SMOKE_HTTP3_HOST="127.0.0.1",
            CLEVER_SMOKE_PYTHON="/not/a/python-interpreter",
            CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN="test-only",
            CLEVER_AUTH_REQUIRED="true",
            CLEVER_SMOKE_SESSION_LOGIN="false",
            CLEVER_SMOKE_INSECURE_TLS="false",
        )
        env.update(overrides)
        return subprocess.run(
            ["sh", str(root / "scripts/smoke-native.sh"), sys.executable],
            cwd=root, env=env, capture_output=True, text=True, timeout=3,
        )

    def test_native_smoke_rejects_mismatched_quic_listener_port(self):
        result = self.native_probe_preflight(CLEVER_HTTP3_PORT="18443")
        self.assertEqual(2, result.returncode, result.stderr)
        self.assertIn("probe port must match CLEVER_HTTP3_PORT", result.stderr)
        self.assertNotIn("requires aioquic", result.stderr)

    def test_native_smoke_defaults_quic_probe_to_tcp_port(self):
        result = self.native_probe_preflight(CLEVER_HTTP3_PORT="", CLEVER_SMOKE_HTTP3_PORT="8080")
        self.assertEqual(2, result.returncode, result.stderr)
        self.assertIn("requires aioquic", result.stderr)
        self.assertNotIn("probe port must match", result.stderr)

        result = self.native_probe_preflight(CLEVER_PORT="", CLEVER_HTTP3_PORT="",
                                             CLEVER_SMOKE_BASE_URL="http://127.0.0.1:6011",
                                             CLEVER_SMOKE_HTTP3_PORT="6011")
        self.assertEqual(2, result.returncode, result.stderr)
        self.assertIn("requires aioquic", result.stderr)
        self.assertNotIn("probe port must match", result.stderr)

    def test_native_smoke_rejects_invalid_quic_listener_ports(self):
        for port in ("0", "65536", "-1", "not-a-port", "9999999999999999999999"):
            with self.subTest(port=port):
                result = self.native_probe_preflight(CLEVER_HTTP3_PORT=port)
                self.assertEqual(2, result.returncode, result.stderr)
                self.assertIn("Invalid CLEVER_HTTP3_PORT", result.stderr)
                self.assertNotIn("requires aioquic", result.stderr)

    def test_native_smoke_rejects_non_loopback_quic_probe_host(self):
        for host in ("example.org", "::1", "192.168.1.1"):
            with self.subTest(host=host):
                result = self.native_probe_preflight(CLEVER_SMOKE_HTTP3_HOST=host)
                self.assertEqual(2, result.returncode, result.stderr)
                self.assertIn("must target the loopback host 127.0.0.1", result.stderr)

    def test_native_smoke_rejects_wrong_tcp_listener_or_remote_target(self):
        for base_url in ("http://127.0.0.1:18080", "http://example.org:8080",
                         "http://localhost:18080", "http://127.0.0.1:8080/health"):
            with self.subTest(base_url=base_url):
                result = self.native_probe_preflight(CLEVER_SMOKE_BASE_URL=base_url)
                self.assertEqual(2, result.returncode, result.stderr)
                self.assertIn("must use the configured loopback TCP port", result.stderr)
                self.assertNotIn("requires aioquic", result.stderr)

    def test_exact_probe_target_reaches_real_http3_dependency_preflight(self):
        # A valid target proceeds to the existing fail-closed aioquic gate.
        result = self.native_probe_preflight()
        self.assertEqual(2, result.returncode, result.stderr)
        self.assertIn("requires aioquic", result.stderr)

    def test_both_native_workflows_install_same_pinned_protocol_client(self):
        root = Path(__file__).resolve().parents[2]
        for name in ("native-image.yml", "release-candidate.yml"):
            with self.subTest(workflow=name):
                text = (root / ".github/workflows" / name).read_text()
                self.assertIn("'aioquic==1.3.0'", text)
                self.assertIn("CLEVER_SMOKE_PYTHON=", text)



class Http3SmokeStreamResponseTest(unittest.IsolatedAsyncioTestCase):
    def pending(self):
        return PendingResponse(asyncio.get_running_loop().create_future())

    async def test_split_body_and_stream_finish(self):
        pending = self.pending()
        pending.on_headers([(b":status", b"200"), (b"content-type", b"application/json")], False)
        pending.on_data(b"first", False)
        pending.on_data(b"second", True)
        self.assertEqual((200, b"firstsecond"), await pending.future)

    async def test_headers_only_response_can_end_stream(self):
        pending = self.pending()
        pending.on_headers([(b":status", b"204")], True)
        self.assertEqual((204, b""), await pending.future)

    async def test_missing_duplicate_and_malformed_status_rejected(self):
        for headers in (
            [],
            [(b"content-type", b"text/plain")],
            [(b":status", b"200"), (b":status", b"200")],
            [(b":status", b"20")],
            [(b":status", b"+200")],
            [(b":status", b"700")],
        ):
            with self.subTest(headers=headers), self.assertRaises(SmokeFailure):
                self.pending().on_headers(headers, False)

    async def test_data_before_headers_rejected(self):
        with self.assertRaisesRegex(SmokeFailure, "DATA before"):
            self.pending().on_data(b"data", True)

    async def test_oversized_body_rejected_before_growth(self):
        pending = self.pending()
        pending.on_headers([(b":status", b"200")], False)
        pending.on_data(b"x" * MAX_RESPONSE_BYTES, False)
        with self.assertRaisesRegex(SmokeFailure, "exceeded"):
            pending.on_data(b"y", True)
        self.assertEqual(MAX_RESPONSE_BYTES, len(pending.body))

    async def test_pseudo_header_in_trailers_rejected(self):
        pending = self.pending()
        pending.on_headers([(b":status", b"200")], False)
        with self.assertRaises(SmokeFailure):
            pending.on_headers([(b":status", b"202")], True)

    async def test_data_or_second_trailers_after_first_trailers_is_rejected(self):
        pending = self.pending()
        pending.on_headers([(b":status", b"200")], False)
        pending.on_headers([(b"x-trace", b"some-id")], False)
        with self.assertRaisesRegex(SmokeFailure, "DATA after trailing"):
            pending.on_data(b"late data", True)
        with self.assertRaisesRegex(SmokeFailure, "repeated trailing"):
            pending.on_headers([(b"x-second", b"invalid")], True)

    async def test_unexpected_initial_pseudo_header_is_rejected(self):
        with self.assertRaisesRegex(SmokeFailure, "only one :status"):
            self.pending().on_headers(
                [(b":status", b"200"), (b":method", b"GET")], False)

    async def test_regular_trailers_complete_stream(self):
        pending = self.pending()
        pending.on_headers([(b":status", b"200")], False)
        pending.on_data(b"ok", False)
        pending.on_headers([(b"x-trace", b"some-id")], True)
        self.assertEqual((200, b"ok"), await pending.future)

    async def test_terminated_connection_fails_pending_request(self):
        pending = self.pending()
        pending.fail("QUIC connection terminated")
        with self.assertRaisesRegex(SmokeFailure, "terminated"):
            await pending.future
        pending.fail("another termination")

    async def test_status_parser_exact_ascii_digits(self):
        self.assertEqual(200, parse_http3_status(b"200"))
        for raw in (b"", b"20", b"0200", b"+20", b" 200", b"700", bytes([0xc3, 0xa9])):
            with self.subTest(raw=raw), self.assertRaises(SmokeFailure):
                parse_http3_status(raw)

    async def test_json_rpc_boolean_id_and_ambiguous_error_rejected(self):
        result = {"resultType": "complete", "supportedVersions": ["2026-07-28"]}
        for payload in (
            {"jsonrpc": "2.0", "id": True, "result": result},
            {"jsonrpc": "2.0", "id": 1, "result": result, "error": {"code": -32603}},
        ):
            with self.subTest(payload=payload), self.assertRaises(SmokeFailure):
                validate_discovery(200, json.dumps(payload).encode())


class Http3SmokeToolsListContractTest(unittest.TestCase):
    def test_tools_list_accepts_complete_array_including_empty(self):
        for tools in ([], [{"name": "smoke_tool", "inputSchema": {"type": "object"}}]):
            with self.subTest(tools=tools):
                validate_tools_list(200, json.dumps({"jsonrpc": "2.0", "id": 2,
                    "result": {"resultType": "complete", "tools": tools}}).encode())

    def test_tools_list_rejects_invalid_rpc_and_shape(self):
        cases = [
            (401, {"jsonrpc": "2.0", "id": 2, "result": {"resultType": "complete", "tools": []}}),
            (200, {"jsonrpc": "2.0", "id": True, "result": {"resultType": "complete", "tools": []}}),
            (200, {"jsonrpc": "2.0", "id": 1, "result": {"resultType": "complete", "tools": []}}),
            (200, {"jsonrpc": "2.0", "id": 2, "result": {"resultType": "complete", "tools": []},
                   "error": {"code": -32603}}),
            (200, {"jsonrpc": "2.0", "id": 2, "result": {"resultType": "partial", "tools": []}}),
            (200, {"jsonrpc": "2.0", "id": 2, "result": {"resultType": "complete", "tools": {}}}),
        ]
        for status, payload in cases:
            with self.subTest(payload=payload), self.assertRaises(SmokeFailure):
                validate_tools_list(status, json.dumps(payload).encode())

    def test_mcp_wire_envelope_contains_protocol_capabilities(self):
        request = json.loads(mcp_request("tools/list", 2))
        self.assertEqual("tools/list", request["method"])
        self.assertEqual(2, request["id"])
        meta = request["params"]["_meta"]
        self.assertEqual("2026-07-28", meta["io.modelcontextprotocol/protocolVersion"])
        self.assertEqual({}, meta["io.modelcontextprotocol/clientCapabilities"])



class NativeQuicBuildContractTest(unittest.TestCase):
    def test_os_activated_quic_dependencies_pass_static_guard(self):
        import subprocess
        root = Path(__file__).resolve().parents[2]
        check = subprocess.run(
            [sys.executable, "scripts/check-native-transport-dependencies.py"],
            cwd=root, capture_output=True, text=True, timeout=5,
        )
        self.assertEqual(0, check.returncode, check.stderr)
        self.assertIn("QUIC runtime dependency activation: OK", check.stdout)

    def test_native_client_preflight_runs_before_expensive_build_in_both_workflows(self):
        root = Path(__file__).resolve().parents[2]
        for filename, build in (
            ("native-image.yml", "      - name: Build Native Image on demand"),
            ("release-candidate.yml", "      - name: Build exact Native Image"),
        ):
            with self.subTest(filename=filename):
                workflow = (root / ".github/workflows" / filename).read_text()
                self.assertLess(
                    workflow.index("      - name: Prepare pinned HTTP/3 client"),
                    workflow.index(build),
                )

    def test_release_candidate_checks_packaged_jvm_http3_before_native(self):
        root = Path(__file__).resolve().parents[2]
        workflow = (root / ".github/workflows/release-candidate.yml").read_text()
        smoke = (root / "scripts/smoke-native.sh").read_text()
        self.assertIn("CLEVER_SMOKE_RUNTIME: jvm", workflow)
        self.assertIn("CLEVER_HTTP3_ENABLED: 'true'", workflow)
        self.assertIn("CLEVER_SMOKE_HTTP3_PORT: '18443'", workflow)
        self.assertLess(
            workflow.index('./scripts/smoke-native.sh "$jvm_launcher"'),
            workflow.index("      - name: Build exact Native Image"),
        )
        # RC delegates protocol evidence to the same strict JVM/Native gate.
        self.assertIn('scripts/smoke_http3.py', smoke)
        self.assertIn('--ca-cert "$CLEVER_TLS_CERT"', smoke)
        self.assertIn('health_status=$(smoke_curl -sS -o "$HEALTH" -w', smoke)
        self.assertIn('if [ "$health_status" = "200" ]; then', smoke)



class Http3SmokeToolCallContractTest(unittest.TestCase):
    def test_list_requires_registered_fixture_tool(self):
        result = {"jsonrpc": "2.0", "id": 2, "result": {
            "resultType": "complete", "tools": [
                {"name": "native_smoke_local", "inputSchema": {"type": "object"}}]}}
        payload = json.dumps(result).encode()
        validate_tools_list(200, payload, required_name="native_smoke_local")
        with self.assertRaisesRegex(SmokeFailure, "required registered tool"):
            validate_tools_list(200, payload, required_name="not_registered")

    def test_tool_call_requires_matching_rpc_id_and_fixture_source(self):
        result = {"jsonrpc": "2.0", "id": 3, "result": {
            "resultType": "complete", "isError": False, "content": [],
            "structuredContent": {"source": "native-smoke", "ok": True}}}
        validate_tool_call(200, json.dumps(result).encode(), expected_source="native-smoke")
        for mutation in (
            {"id": True},
            {"id": 2},
            {"error": {"code": -32603}},
            {"result": {"resultType": "task", "isError": False, "content": [],
                        "structuredContent": {"source": "native-smoke"}}},
            {"result": {"resultType": "complete", "isError": True, "content": [],
                        "structuredContent": {"source": "native-smoke"}}},
            {"result": {"resultType": "complete", "isError": False, "content": [],
                        "structuredContent": {"source": "not-the-fixture"}}},
        ):
            with self.subTest(mutation=mutation):
                malformed = dict(result, **mutation)
                with self.assertRaises(SmokeFailure):
                    validate_tool_call(200, json.dumps(malformed).encode(), expected_source="native-smoke")

    def test_tool_call_request_uses_empty_arguments_and_meta(self):
        request = json.loads(mcp_request("tools/call", 3, tool_name="native_smoke_local"))
        self.assertEqual("tools/call", request["method"])
        self.assertEqual(3, request["id"])
        self.assertEqual("native_smoke_local", request["params"]["name"])
        self.assertEqual({}, request["params"]["arguments"])
        self.assertEqual("2026-07-28",
            request["params"]["_meta"]["io.modelcontextprotocol/protocolVersion"])

    def test_certificate_verification_is_mandatory_for_http3(self):
        script = (Path(__file__).resolve().parents[1] / "smoke_http3.py").read_text()
        self.assertIn("configuration.verify_mode = ssl.CERT_REQUIRED", script)
        self.assertNotIn("ssl.CERT_NONE", script)
        self.assertIn("configuration.load_verify_locations(cafile=ca_cert)", script)



class Http3PinnedCertificateCliTest(unittest.TestCase):
    def test_missing_or_invalid_ca_cert_fails_before_aioquic_import(self):
        import subprocess
        root = Path(__file__).resolve().parents[2]
        script = str(root / "scripts/smoke_http3.py")
        for args, message in (
            ([], "--ca-cert"),
            (["--ca-cert", "/definitely/not/a/certificate.pem"], "existing readable"),
        ):
            with self.subTest(args=args):
                result = subprocess.run(
                    [sys.executable, script, "--port", "8443", *args],
                    cwd=root, capture_output=True, text=True, timeout=3,
                )
                self.assertEqual(2, result.returncode, result.stderr)
                self.assertIn(message, result.stderr)


class Http3NativeCertificateAndToolSmokeTest(unittest.TestCase):
    def test_missing_cert_trust_anchor_fails_before_server_startup(self):
        import os
        import subprocess
        import tempfile
        root = Path(__file__).resolve().parents[2]
        with tempfile.TemporaryDirectory() as directory:
            fake_python = Path(directory) / "fake-python"
            fake_python.write_text("#!/bin/sh\nexit 0\n")
            fake_python.chmod(0o755)
            env = os.environ.copy()
            env.update(
                CLEVER_PORT="8080",
                CLEVER_HTTP3_PORT="8443",
                CLEVER_HTTP3_ENABLED="true",
                CLEVER_SMOKE_HTTP3_PORT="8443",
                CLEVER_SMOKE_PYTHON=str(fake_python),
                CLEVER_TLS_CERT=str(Path(directory) / "missing-cert.pem"),
                CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN="test-only",
            )
            check = subprocess.run(
                ["sh", str(root / "scripts/smoke-native.sh"), sys.executable],
                cwd=root, env=env, capture_output=True, text=True, timeout=3,
            )
        self.assertEqual(2, check.returncode)
        self.assertIn("readable CLEVER_TLS_CERT trust anchor", check.stderr)

    def test_native_smoke_enforces_mcp_tool_call_over_verified_http3(self):
        root = Path(__file__).resolve().parents[2]
        shell = (root / "scripts/smoke-native.sh").read_text()
        self.assertEqual(2, shell.count("scripts/smoke_http3.py"))
        self.assertEqual(2, shell.count('--ca-cert "$CLEVER_TLS_CERT"'))
        self.assertIn("--expect-tool native_smoke_local", shell)
        self.assertIn("--expect-source native-smoke", shell)


class Http3ExactCandidateTrustContractTest(unittest.TestCase):
    def test_rc_packaged_jvm_probe_requires_generated_trust_anchor(self):
        root = Path(__file__).resolve().parents[2]
        workflow = (root / ".github/workflows/release-candidate.yml").read_text()
        smoke = (root / "scripts/smoke-native.sh").read_text()
        client = (root / "scripts/smoke_http3.py").read_text()
        self.assertIn("CLEVER_TLS_CERT: ${{ runner.temp }}/clever-release-jvm-http3.crt", workflow)
        self.assertIn("openssl req -x509 -newkey rsa:2048", workflow)
        self.assertIn('-keyout "$CLEVER_TLS_KEY" -out "$CLEVER_TLS_CERT"', workflow)
        self.assertLess(workflow.index('./scripts/smoke-native.sh "$jvm_launcher"'),
                        workflow.index("      - name: Build exact Native Image"))
        self.assertIn('if [ -z "${CLEVER_TLS_CERT:-}" ] || [ ! -r "$CLEVER_TLS_CERT" ]; then', smoke)
        self.assertIn('--ca-cert "$CLEVER_TLS_CERT"', smoke)
        self.assertIn("configuration.verify_mode = ssl.CERT_REQUIRED", client)
        self.assertIn("configuration.load_verify_locations(cafile=ca_cert)", client)


class NativeTcpTlsTrustContractTest(unittest.TestCase):
    def _preflight(self, **overrides):
        import os
        import subprocess
        root = Path(__file__).resolve().parents[2]
        env = os.environ.copy()
        env.pop("CLEVER_TLS_CERT", None)
        env.pop("CLEVER_TLS_KEY", None)
        env.pop("CLEVER_SMOKE_HTTP3_PORT", None)
        env.update(
            CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN="test-only",
            CLEVER_SMOKE_BASE_URL="http://127.0.0.1:8080",
            CLEVER_HTTP3_ENABLED="false",
            CLEVER_SMOKE_INSECURE_TLS="false",
        )
        env.update(overrides)
        return subprocess.run(
            ["sh", str(root / "scripts/smoke-native.sh"), sys.executable],
            cwd=root, env=env, capture_output=True, text=True, timeout=3,
        )

    def test_https_requires_explicit_readable_trust_anchor_before_start(self):
        result = self._preflight(
            CLEVER_SMOKE_BASE_URL="https://127.0.0.1:8080",
            CLEVER_TLS_CERT="/definitely/missing/cert.pem",
        )
        self.assertEqual(2, result.returncode)
        self.assertIn("HTTPS smoke requires a readable CLEVER_TLS_CERT", result.stderr)

    def test_legacy_insecure_tls_escape_hatch_fails_closed(self):
        # This must fail rather than silently disable peer validation.
        import os
        import subprocess
        root = Path(__file__).resolve().parents[2]
        env = os.environ.copy()
        env.update(CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN="test-only",
                   CLEVER_HTTP3_ENABLED="false",
                   CLEVER_SMOKE_BASE_URL="http://127.0.0.1:8080",
                   CLEVER_SMOKE_INSECURE_TLS="true")
        env.pop("CLEVER_SMOKE_HTTP3_PORT", None)
        result = subprocess.run(
            ["sh", str(root / "scripts/smoke-native.sh"), sys.executable],
            cwd=root, env=env, capture_output=True, text=True, timeout=3,
        )
        self.assertEqual(2, result.returncode)
        self.assertIn("Insecure TLS bypass is forbidden", result.stderr)

    def test_tls_config_cannot_be_smoked_as_plain_http(self):
        result = self._preflight(
            CLEVER_TLS_CERT="/fixture/server.crt",
            CLEVER_TLS_KEY="/fixture/server.key",
        )
        self.assertEqual(2, result.returncode)
        self.assertIn("TLS is configured but CLEVER_SMOKE_BASE_URL uses HTTP", result.stderr)

    def test_curl_verifies_tcp_certificate_and_hostname(self):
        root = Path(__file__).resolve().parents[2]
        shell = (root / "scripts/smoke-native.sh").read_text()
        self.assertIn('command curl --cacert "$CLEVER_TLS_CERT" "$@"', shell)
        self.assertNotIn("command curl -k ", shell)
        self.assertNotIn("command curl --insecure ", shell)

    def test_ga_and_diagnostics_never_disable_tcp_tls_verification(self):
        root = Path(__file__).resolve().parents[2]
        manual = (root / ".github/workflows/native-image.yml").read_text()
        rc = (root / ".github/workflows/release-candidate.yml").read_text()
        smoke = (root / "scripts/smoke-native.sh").read_text()
        for workflow in (manual, rc):
            self.assertNotIn("CLEVER_SMOKE_INSECURE_TLS: 'true'", workflow)
            self.assertIn("CLEVER_SMOKE_BASE_URL: https://127.0.0.1:8080", workflow)
        self.assertIn("CLEVER_SMOKE_BASE_URL: https://127.0.0.1:18080", rc)
        self.assertIn('./scripts/smoke-native.sh "$jvm_launcher"', rc)
        self.assertNotIn("curl -kfsS", rc)
        self.assertIn('command curl --cacert "$CLEVER_TLS_CERT" "$@"', smoke)
        self.assertIn('if [ "${CLEVER_SMOKE_INSECURE_TLS:-false}" = "true" ]; then', smoke)
        self.assertIn('health_status=$(smoke_curl -sS -o "$HEALTH" -w', smoke)
        self.assertIn('if [ "$health_status" = "200" ]; then', smoke)
        self.assertIn('smoke_curl -fsS "$BASE_URL/console/"', smoke)


if __name__ == "__main__":
    unittest.main()

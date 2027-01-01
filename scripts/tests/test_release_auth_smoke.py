"""Release smoke must reject anonymous and invalid credentials on every MCP transport.

All checks are stdlib-only; the fake aioquic modules exercise the real Python
probe without opening UDP sockets or building a Native Image executable.
"""

import asyncio
from contextlib import asynccontextmanager
import json
import os
from pathlib import Path
import subprocess
import sys
import types
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
from smoke_http3 import SmokeFailure, probe, validate_unauthorized


class FakeQuicClient:
    def __init__(self, *, missing_status=401, invalid_status=401):
        self.negotiated_h3 = True
        self.missing_status = missing_status
        self.invalid_status = invalid_status
        self.requests = []

    async def request(self, method, path, body=b"", headers=()):
        if method == "GET":
            self.requests.append("health")
            return 200, b'{"status":"UP","protocol":"2026-07-28"}'
        authorization = dict(headers).get(b"authorization")
        if authorization is None:
            self.requests.append("missing")
            return self.missing_status, b'{"detail":"Authentication required"}'
        if authorization == b"Bearer clever-smoke-invalid-token":
            self.requests.append("invalid")
            return self.invalid_status, b'{"detail":"Invalid token"}'
        self.requests.append("authenticated")
        request = json.loads(body)
        if request["method"] == "server/discover":
            response = {"jsonrpc": "2.0", "id": 1, "result": {
                "resultType": "complete", "supportedVersions": ["2026-07-28"]}}
        elif request["method"] == "tools/list":
            response = {"jsonrpc": "2.0", "id": 2, "result": {
                "resultType": "complete", "tools": []}}
        else:
            raise AssertionError("unexpected test request")
        return 200, json.dumps(response).encode()


def fake_aioquic_modules(client):
    modules = {}
    for name in (
        "aioquic", "aioquic.asyncio", "aioquic.asyncio.client",
        "aioquic.asyncio.protocol", "aioquic.h3", "aioquic.h3.connection",
        "aioquic.h3.events", "aioquic.quic", "aioquic.quic.configuration",
        "aioquic.quic.events",
    ):
        modules[name] = types.ModuleType(name)

    @asynccontextmanager
    async def connect(*_args, **_kwargs):
        yield client

    class QuicConfiguration:
        def __init__(self, **kwargs):
            self.options = kwargs
            self.verify_mode = None
            self.cafile = None

        def load_verify_locations(self, *, cafile):
            self.cafile = cafile

    modules["aioquic.asyncio.client"].connect = connect
    modules["aioquic.asyncio.protocol"].QuicConnectionProtocol = type("QuicConnectionProtocol", (), {})
    modules["aioquic.h3.connection"].H3Connection = type("H3Connection", (), {})
    for name in ("DataReceived", "HeadersReceived"):
        setattr(modules["aioquic.h3.events"], name, type(name, (), {}))
    modules["aioquic.quic.configuration"].QuicConfiguration = QuicConfiguration
    for name in ("ConnectionTerminated", "ProtocolNegotiated"):
        setattr(modules["aioquic.quic.events"], name, type(name, (), {}))
    return modules


class Http3AuthenticationRegressionTest(unittest.TestCase):
    def execute(self, *, missing_status=401, invalid_status=401):
        client = FakeQuicClient(missing_status=missing_status, invalid_status=invalid_status)
        with patch.dict(sys.modules, fake_aioquic_modules(client)):
            asyncio.run(probe("127.0.0.1", 8443, "good-bootstrap-token", 2.0, "/test/cert"))
        return client.requests

    def test_both_negative_auth_probes_run_before_positive_requests(self):
        self.assertEqual(
            ["health", "missing", "invalid", "authenticated", "authenticated"],
            self.execute(),
        )

    def test_anonymous_http3_mcp_bypass_fails_release_gate(self):
        with self.assertRaisesRegex(SmokeFailure, "missing Bearer token"):
            self.execute(missing_status=200)

    def test_invalid_http3_mcp_token_bypass_fails_release_gate(self):
        with self.assertRaisesRegex(SmokeFailure, "invalid Bearer token"):
            self.execute(invalid_status=200)

    def test_only_http_401_counts_as_rejected_authentication(self):
        validate_unauthorized(401, label="missing")
        for code in (0, 200, 204, 302, 400, 403, 404, 500):
            with self.subTest(code=code), self.assertRaisesRegex(SmokeFailure, "expected HTTP/3 401"):
                validate_unauthorized(code, label="missing")


class NativeAuthenticationContractTest(unittest.TestCase):
    def test_native_preflight_rejects_disabled_auth(self):
        env = os.environ.copy()
        env.update(
            CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN="test-bootstrap-token",
            CLEVER_AUTH_REQUIRED="false",
            CLEVER_SMOKE_BASE_URL="http://127.0.0.1:8080",
            CLEVER_HTTP3_ENABLED="false",
        )
        result = subprocess.run(
            ["sh", str(ROOT / "scripts" / "smoke-native.sh"), sys.executable],
            cwd=ROOT, env=env, capture_output=True, text=True, timeout=4,
        )
        self.assertEqual(2, result.returncode, result.stderr)
        self.assertIn("requires CLEVER_AUTH_REQUIRED=true", result.stderr)

    def test_tcp_native_smoke_requires_401_for_mcp_and_management(self):
        shell = (ROOT / "scripts" / "smoke-native.sh").read_text()
        self.assertIn('expect_unauthorized "MCP without Bearer" "$unauth_mcp"', shell)
        self.assertIn('expect_unauthorized "MCP with invalid Bearer" "$invalid_mcp"', shell)
        self.assertIn('expect_unauthorized "Management without Bearer" "$unauth_management"', shell)
        self.assertLess(shell.index('expect_unauthorized "MCP without Bearer"'),
                        shell.index('  -H "authorization: Bearer $SMOKE_TOKEN"'))

    def test_native_and_rc_workflows_force_auth_on(self):
        release = (ROOT / ".github/workflows/release-candidate.yml").read_text()
        manual = (ROOT / ".github/workflows/native-image.yml").read_text()
        smoke = (ROOT / "scripts/smoke-native.sh").read_text()
        # Verify the explicit runtime acceptance steps, not the global number
        # of YAML matches: adding a new REQUIRED auth-enabled recovery step
        # must not invalidate unrelated protocol smoke contracts.
        def required_step(workflow: str, name: str) -> str:
            marker = "      - name: " + name + "\n"
            self.assertEqual(workflow.count(marker), 1, name)
            return workflow.split(marker, 1)[1].split("\n      - name:", 1)[0]

        for step_name in (
                "Smoke packaged JVM artifact on GraalVM 25",
                "Verify JVM crash recovery before Native compilation",
                "Verify isolated MySQL backup restoration on JVM archive",
                "Smoke Native Image against fresh PostgreSQL"):
            with self.subTest(step=step_name):
                body = required_step(release, step_name)
                self.assertIn("CLEVER_AUTH_REQUIRED: 'true'", body)
                self.assertNotIn("CLEVER_AUTH_REQUIRED: 'false'", body)
        self.assertEqual(1, manual.count("CLEVER_AUTH_REQUIRED: 'true'"))
        shared = './scripts/smoke-native.sh "$jvm_launcher"'
        self.assertIn(shared, release)
        self.assertLess(release.index(shared),
                        release.index("      - name: Build exact Native Image"))
        self.assertIn('expect_unauthorized "Management without Bearer"', smoke)
        self.assertIn('expect_unauthorized "MCP without Bearer"', smoke)
        self.assertIn('expect_unauthorized "MCP with invalid Bearer"', smoke)


if __name__ == "__main__":
    unittest.main()

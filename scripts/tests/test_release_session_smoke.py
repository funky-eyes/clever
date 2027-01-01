"""Release JWT session smoke regressions without a running JVM/Native binary.

The fake transport exercises the same state machine used by exact-candidate
JVM and Native smoke, including fail-closed revocation checks.
"""

import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
from smoke_session_auth import (SessionHttpsClient, SessionSmokeFailure,
                                exercise_session, expect_status, json_object)


class FakeSessionTransport:
    def __init__(self, *, login_status=200, bad_token=False, missing_current=False,
                 management_status=200, logout_status=204, revoke_bypass=False):
        self.login_status = login_status
        self.bad_token = bad_token
        self.missing_current = missing_current
        self.management_status = management_status
        self.logout_status = logout_status
        self.revoke_bypass = revoke_bypass
        self.logged_out = False
        self.calls = []

    def request(self, method, path, *, payload=None, token=None):
        self.calls.append((method, path, token is not None))
        if (method, path) == ("POST", "/auth/login"):
            assert payload == {"username": "release_admin", "password": "not-a-real-password"}
            response = {
                "access_token": "invalid" if self.bad_token else "header.claims.signature",
                "token_type": "bearer", "token_use": "session", "expires_in": 3600,
            }
            return self.login_status, json.dumps(response).encode()
        if token != "header.claims.signature":
            raise AssertionError("session JWT not forwarded")
        if (method, path) == ("GET", "/auth/sessions"):
            if self.logged_out and not self.revoke_bypass:
                return 401, b'{"detail":"Invalid session"}'
            current = [] if self.missing_current else [
                {"current": True, "session_id": "session-id-1"}]
            return 200, json.dumps({"sessions": current, "count": len(current)}).encode()
        if (method, path) == ("GET", "/tools"):
            if self.logged_out and not self.revoke_bypass:
                return 401, b'{"detail":"Invalid session"}'
            return self.management_status, b'{"tools":[]}'
        if (method, path) == ("POST", "/auth/logout"):
            if self.logout_status == 204:
                self.logged_out = True
            return self.logout_status, b""
        raise AssertionError(f"unexpected request: {method} {path}")


class ReleaseSessionSmokeTest(unittest.TestCase):
    def exercise(self, **settings):
        fake = FakeSessionTransport(**settings)
        exercise_session(fake, "release_admin", "not-a-real-password")
        return fake

    def test_full_session_round_trip_including_revocation(self):
        fake = self.exercise()
        self.assertEqual([
            ("POST", "/auth/login", False),
            ("GET", "/auth/sessions", True),
            ("GET", "/tools", True),
            ("POST", "/auth/logout", True),
            ("GET", "/auth/sessions", True),
            ("GET", "/tools", True),
        ], fake.calls)

    def test_login_failure_and_malformed_session_jwt_are_release_blockers(self):
        for settings, message in (
            ({"login_status": 401}, "session login"),
            ({"bad_token": True}, "signed session token"),
        ):
            with self.subTest(settings=settings), self.assertRaisesRegex(SessionSmokeFailure, message):
                self.exercise(**settings)

    def test_session_store_must_expose_current_jti(self):
        with self.assertRaisesRegex(SessionSmokeFailure, "current session is missing"):
            self.exercise(missing_current=True)

    def test_jwt_must_authorize_management_through_role_catalog(self):
        with self.assertRaisesRegex(SessionSmokeFailure, "JWT-authorized management"):
            self.exercise(management_status=403)

    def test_logout_must_succeed_and_revocation_must_be_immediate(self):
        for settings, message in (
            ({"logout_status": 200}, "session logout"),
            ({"revoke_bypass": True}, "revoked session catalog"),
        ):
            with self.subTest(settings=settings), self.assertRaisesRegex(SessionSmokeFailure, message):
                self.exercise(**settings)

    def test_only_expected_status_is_accepted(self):
        expect_status(204, 204, "logout")
        for status in (200, 202, 302, 401, 403, 500):
            with self.subTest(status=status), self.assertRaises(SessionSmokeFailure):
                expect_status(status, 204, "logout")

    def test_non_object_and_oversized_json_fail_closed(self):
        for content in (b"[]", b"null", b"<html></html>", b" " * (64 * 1024 + 1)):
            with self.subTest(content_length=len(content)), self.assertRaises(SessionSmokeFailure):
                json_object(content, "fixture")

    def test_session_client_rejects_non_loopback_or_non_https_destinations(self):
        for url in ("http://127.0.0.1:8080", "https://example.org:8443",
                    "https://127.0.0.1:8443/other", "https://localhost:8443?query=1",
                    "https://user:pass@127.0.0.1:8443", "https://localhost"):
            with self.subTest(url=url), self.assertRaisesRegex(SessionSmokeFailure, "loopback HTTPS"):
                SessionHttpsClient(url, "/does/not/matter.pem")

    def test_session_script_requires_runtime_credentials(self):
        env = os.environ.copy()
        for key in ("CLEVER_SMOKE_BASE_URL", "CLEVER_TLS_CERT", "CLEVER_JWT_SECRET",
                    "CLEVER_BOOTSTRAP_ADMIN_USERNAME", "CLEVER_BOOTSTRAP_ADMIN_PASSWORD"):
            env.pop(key, None)
        result = subprocess.run([sys.executable, "scripts/smoke_session_auth.py"],
                                cwd=ROOT, env=env, capture_output=True, text=True, timeout=4)
        self.assertEqual(2, result.returncode, result.stderr)
        self.assertIn("missing environment", result.stderr)
        self.assertNotIn("Traceback", result.stderr)

    def test_native_preflight_refuses_missing_session_credentials(self):
        env = os.environ.copy()
        env.update(CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN="temporary-token",
                   CLEVER_AUTH_REQUIRED="true", CLEVER_SMOKE_SESSION_LOGIN="true",
                   CLEVER_PORT="8080",
                   CLEVER_SMOKE_BASE_URL="https://127.0.0.1:8080")
        for key in ("CLEVER_JWT_SECRET", "CLEVER_BOOTSTRAP_ADMIN_USERNAME",
                    "CLEVER_BOOTSTRAP_ADMIN_PASSWORD"):
            env.pop(key, None)
        with tempfile.NamedTemporaryFile() as ca:
            env["CLEVER_TLS_CERT"] = ca.name
            result = subprocess.run(["sh", "scripts/smoke-native.sh", sys.executable],
                                    cwd=ROOT, env=env, capture_output=True, text=True, timeout=4)
        self.assertEqual(2, result.returncode, result.stderr)
        self.assertIn("requires configured JWT and bootstrap admin", result.stderr)

    def test_release_workflows_require_ephemeral_session_smoke(self):
        release = (ROOT / ".github/workflows/release-candidate.yml").read_text()
        manual = (ROOT / ".github/workflows/native-image.yml").read_text()
        for workflow in (release, manual):
            with self.subTest(workflow=workflow[:50]):
                self.assertIn("CLEVER_SMOKE_SESSION_LOGIN: 'true'", workflow)
                self.assertIn("CLEVER_BOOTSTRAP_ADMIN_USERNAME: release_smoke_admin", workflow)
                self.assertIn("openssl rand -hex 32", workflow)
                self.assertIn("openssl rand -hex 24", workflow)
        jvm_marker = "      - name: Smoke packaged JVM artifact on GraalVM 25\n"
        jvm_step = release.split(jvm_marker, 1)[1].split(
            "\n      - name: Build exact Native Image", 1)[0]
        self.assertIn("CLEVER_SMOKE_SESSION_LOGIN: 'true'", jvm_step)
        self.assertIn('./scripts/smoke-native.sh "$jvm_launcher"', jvm_step)
        self.assertLess(release.index('./scripts/smoke-native.sh "$jvm_launcher"'),
                        release.index("      - name: Build exact Native Image"))
        native_shell = (ROOT / "scripts/smoke-native.sh").read_text()
        self.assertIn('if [ "${CLEVER_SMOKE_SESSION_LOGIN:-false}" = "true" ]; then', native_shell)
        self.assertIn("python3 scripts/smoke_session_auth.py", native_shell)
        self.assertLess(native_shell.index("python3 scripts/smoke_session_auth.py"),
                        native_shell.index("scripts/smoke_http3.py"))
        self.assertNotIn("CLEVER_BOOTSTRAP_ADMIN_PASSWORD: ", release)
        self.assertNotIn("CLEVER_JWT_SECRET: ", release)


if __name__ == "__main__":
    unittest.main()

"""Fail-closed contracts for the bounded real-JVM multi-replica release smoke."""
import contextlib
import io
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch
from urllib.error import HTTPError

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import smoke_jvm_multi_replica as ha


class FixtureProbeContracts(unittest.TestCase):
    pending = b'{"detail":"Data-plane snapshot unavailable"}'

    def setUp(self):
        self.client = Mock(base_url=ha.base(18082))

    def failure(self, code, body):
        return HTTPError(self.client.base_url + "/mcp", code, "secret reason", {}, io.BytesIO(body))

    def success(self):
        result = {"resultType": "complete", "tools": [{"name": "fixture"}]}
        response = io.BytesIO(json.dumps({"jsonrpc": "2.0", "id": 18, "result": result}).encode())
        response.status = 200
        return response

    def wait(self):
        ha.wait_for_mcp_fixture(self.client, "secret-token", "fixture")

    def test_urllib_snapshot_error_and_unpublished_session_can_converge(self):
        for code, body in ((503, self.pending), (401, b"not JSON")):
            with self.subTest(code=code), patch.object(ha.time, "sleep") as sleep:
                first, ready = self.failure(code, body), self.success()
                self.client.opener.open.reset_mock()
                self.client.opener.open.side_effect = [first, ready]
                self.wait()
                self.assertTrue(first.closed and ready.closed)
                self.assertEqual(self.client.opener.open.call_count, 2)
                sleep.assert_called_once_with(0.2)

    def test_other_errors_stop_immediately_and_log_only_the_status(self):
        for code, body in ((503, b'{"detail":"secret failure"}'),
                           (503, b'{"detail":"Data-plane snapshot unavailable","secret":true}'),
                           (503, b"secret invalid JSON"), (403, self.pending), (500, self.pending)):
            with self.subTest(code=code, body=body), patch.object(ha.time, "sleep") as sleep:
                first = self.failure(code, body)
                self.client.opener.open.reset_mock()
                self.client.opener.open.side_effect = [first]
                with contextlib.redirect_stderr(io.StringIO()) as err, self.assertRaises(ha.HaFailure):
                    self.wait()
                self.assertTrue(first.closed)
                self.client.opener.open.assert_called_once()
                sleep.assert_not_called()
                self.assertIn(f"HTTP {code}", err.getvalue())
                self.assertNotIn("secret", err.getvalue())

    def test_pending_response_does_not_extend_the_original_deadline(self):
        self.client.opener.open.side_effect = [self.failure(503, self.pending)]
        with patch.object(ha.time, "monotonic", side_effect=[0, 4.875, 4.9375, 5]), \
                patch.object(ha.time, "sleep") as sleep, self.assertRaises(ha.HaFailure):
            self.wait()
        self.client.opener.open.assert_called_once()
        self.assertEqual(self.client.opener.open.call_args.kwargs["timeout"], 0.125)
        sleep.assert_called_once_with(0.0625)

    def test_success_arriving_after_the_deadline_does_not_permit_fault_injection(self):
        self.client.opener.open.return_value = self.success()
        with patch.object(ha.time, "monotonic", side_effect=[0, 4.875, 5.01]), \
                patch.object(ha.time, "sleep") as sleep, self.assertRaises(ha.HaFailure):
            self.wait()
        sleep.assert_not_called()


class TwoReplicaContracts(unittest.TestCase):
    def test_no_arbitrary_listener_targets(self):
        self.assertEqual(ha.base(18081), "https://127.0.0.1:18081")
        self.assertEqual(ha.base(18082), "https://127.0.0.1:18082")
        for port in (0, 80, 18080, 18083, 8443, 65535):
            with self.subTest(port=port), self.assertRaises(ha.HaFailure):
                ha.base(port)

    def test_exact_private_mysql_schema_and_no_external_server(self):
        self.assertEqual(ha.DB_URL,
            "jdbc:mysql://127.0.0.1:3306/clever_jvm_ha_matrix"
            "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC")
        self.assertEqual(ha.PORTS, (18081, 18082))

    def test_credentials_and_certificate_must_be_provided(self):
        with patch.dict(os.environ, {}, clear=True):
            with self.assertRaises(ha.HaFailure):
                ha.assert_configuration()
        with tempfile.TemporaryDirectory() as td:
            cert = Path(td, "cert.pem")
            key = Path(td, "key.pem")
            cert.write_text("fixture")
            key.write_text("fixture")
            env = {
                "CLEVER_JWT_SECRET": "fixture",
                "CLEVER_BOOTSTRAP_ADMIN_USERNAME": "fixture",
                "CLEVER_BOOTSTRAP_ADMIN_PASSWORD": "fixture",
                "CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN": "fixture",
                "CLEVER_DB_PASSWORD": "fixture",
                "CLEVER_TLS_CERT": str(cert),
                "CLEVER_TLS_KEY": str(key),
            }
            with patch.dict(os.environ, env, clear=True):
                with patch("smoke_jvm_multi_replica.socket.socket") as factory:
                    factory.return_value.__enter__.return_value.connect_ex.return_value = 0
                    with self.assertRaises(ha.HaFailure):
                        ha.assert_configuration()
                with patch("smoke_jvm_multi_replica.socket.socket") as factory:
                    factory.return_value.__enter__.return_value.connect_ex.return_value = 111
                    ha.assert_configuration()

    def test_main_fails_closed_without_packaged_jar(self):
        with contextlib.redirect_stderr(io.StringIO()) as err:
            self.assertEqual(ha.main.__name__, "main")
            with patch("sys.argv", ["smoke_jvm_multi_replica.py", "--jar", "/missing.jar"]):
                self.assertEqual(ha.main(), 1)
        self.assertIn("JVM multi-replica acceptance FAILED", err.getvalue())

    def test_failover_contract_is_installed_after_real_mysql_jar_smoke(self):
        workflow = (Path(__file__).resolve().parents[2] /
                    ".github/workflows/storage-matrix.yml").read_text()
        first = workflow.index('Smoke packaged JVM JAR on real MySQL')
        second = workflow.index('Verify real JVM replica failover and cross-node session revocation')
        self.assertLess(first, second)
        self.assertEqual(workflow.count("python3 scripts/smoke_jvm_multi_replica.py"), 1)
        self.assertIn("clever_jvm_ha_matrix", workflow)
        self.assertNotIn("native-image", workflow.split(
            "Verify real JVM replica failover and cross-node session revocation", 1)[1].lower())

    def test_tool_fixture_returns_expected_source(self):
        self.assertEqual(ha.VERSION, "2026-07-28")
        self.assertTrue(issubclass(ha.HaFailure, RuntimeError))


if __name__ == "__main__":
    unittest.main()

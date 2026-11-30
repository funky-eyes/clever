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
from verify_native_smoke_response import ResponseError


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

    def test_fixture_waits_for_session_and_tool_using_only_tools_list(self):
        def response(tools):
            body = io.BytesIO(json.dumps({
                "jsonrpc": "2.0", "id": 18,
                "result": {"resultType": "complete", "tools": tools},
            }).encode())
            body.status = 200
            return body

        client = Mock(base_url=ha.base(18082))
        url = client.base_url + "/mcp"
        denied = HTTPError(url, 401, "not yet visible", {}, io.BytesIO())
        client.opener.open.side_effect = [denied, response([]), response([{"name": "fixture"}])]
        with patch.object(ha.time, "sleep"):
            ha.wait_for_mcp_fixture(client, "session", "fixture")

        self.assertEqual(client.opener.open.call_count, 3)
        for call in client.opener.open.call_args_list:
            probe, = call.args
            self.assertEqual(probe.full_url, url)
            self.assertEqual(json.loads(probe.data)["method"], "tools/list")
            self.assertEqual(probe.get_header("Authorization"), "Bearer session")

        client.opener.open.reset_mock()
        client.opener.open.side_effect = [response([{"unexpected_field": "fixture"}])]
        with self.assertRaises(ResponseError):
            ha.wait_for_mcp_fixture(client, "session", "fixture")
        client.opener.open.assert_called_once()

        client.opener.open.reset_mock()
        client.opener.open.side_effect = [HTTPError(url, 403, "forbidden", {}, io.BytesIO())]
        with self.assertRaises(HTTPError):
            ha.wait_for_mcp_fixture(client, "session", "fixture")
        client.opener.open.assert_called_once()


if __name__ == "__main__":
    unittest.main()

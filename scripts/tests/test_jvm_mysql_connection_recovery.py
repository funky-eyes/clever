"""Safety and fail-closed contracts for the isolated real MySQL fault gate."""
from pathlib import Path
import contextlib
import io
import os
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import smoke_jvm_mysql_connection_recovery as fault


class MySqlConnectionFaultContracts(unittest.TestCase):
    def test_only_full_ci_container_id_accepted(self):
        self.assertEqual(fault.validate_container("a" * 64), "a" * 64)
        for target in ("", "a" * 63, "a" * 65, "x" * 64,
                       "abcd;docker stop db", "latest", "../../mysql"):
            with self.subTest(target=target), self.assertRaises(fault.SqlFaultError):
                fault.validate_container(target)

    def test_scope_and_session_limits(self):
        self.assertEqual(fault.EXPECTED_SCHEMA, "clever_jvm_ha_matrix")
        self.assertIn("/clever_jvm_ha_matrix?", fault.DB_URL)
        self.assertEqual(fault.MAX_TARGET_SESSIONS, 48)
        self.assertEqual(fault.MAX_RECONNECT_SECONDS, 50)

    def test_session_enumeration_rejects_unsafe_counts_and_identifiers(self):
        def result(stdout, returncode=0):
            from subprocess import CompletedProcess
            return CompletedProcess([], returncode, stdout, "")
        with patch.object(fault, "mysql", return_value=result("11")):
            with self.assertRaises(fault.SqlFaultError):
                fault.active_session_ids("a" * 64)
        with patch.object(fault, "mysql", return_value=result("11\n12\n")):
            self.assertEqual(fault.active_session_ids("a" * 64), [11, 12])
        for bad in ("11\n11\n", "11\n2;DROP\n", "0\n12\n",
                    "1\n" * 49, ""):
            with self.subTest(bad=bad), patch.object(fault, "mysql",
                    return_value=result(bad)):
                with self.assertRaises(fault.SqlFaultError):
                    fault.active_session_ids("a" * 64)

    def test_fault_is_targeted_and_no_global_kill(self):
        from subprocess import CompletedProcess
        calls = []
        def sql(_container, command):
            calls.append(command)
            return CompletedProcess([], 0, "", "")
        with patch.object(fault, "active_session_ids", return_value=[11, 12]), \
             patch.object(fault, "mysql", side_effect=sql):
            self.assertEqual(fault.terminate_isolated_connections("a" * 64), (2, 2))
        self.assertEqual(calls, ["KILL CONNECTION 11", "KILL CONNECTION 12"])
        self.assertTrue(all("DROP" not in s and "SHUTDOWN" not in s for s in calls))

    def test_all_disappeared_connections_are_not_false_success(self):
        from subprocess import CompletedProcess
        with patch.object(fault, "active_session_ids", return_value=[11, 12]), \
             patch.object(fault, "mysql", return_value=CompletedProcess(
                 [], 1, "", "Unknown thread id")):
            with self.assertRaises(fault.SqlFaultError):
                fault.terminate_isolated_connections("a" * 64)

    def test_contract_step_after_real_failover_and_no_native_build(self):
        workflow = (Path(__file__).resolve().parents[2] /
                    ".github/workflows/storage-matrix.yml").read_text()
        self.assertLess(workflow.index("Verify real JVM replica failover and cross-node"),
                        workflow.index("Verify dual JVM recovery after scoped MySQL"))
        self.assertEqual(workflow.count("python3 scripts/smoke_jvm_mysql_connection_recovery.py"), 1)
        suffix = workflow.split("Verify dual JVM recovery after scoped MySQL", 1)[1].lower()
        self.assertNotIn("native-image", suffix)

    def test_cli_fails_without_valid_fixture(self):
        with patch("sys.argv", [
                "smoke_jvm_mysql_connection_recovery.py", "--jar", "/nonexistent.jar",
                "--mysql-container", "invalid"]), \
             contextlib.redirect_stderr(io.StringIO()) as stderr:
            self.assertEqual(fault.main(), 1)
        self.assertIn("FAILED", stderr.getvalue())


if __name__ == "__main__":
    unittest.main()

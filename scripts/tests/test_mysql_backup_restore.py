"""Deterministic JVM RC MySQL backup/restore acceptance contracts (no Docker needed)."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
from smoke_jvm_restart import EXPECTED_MYSQL_URL, EXPECTED_RESTORED_MYSQL_URL
from smoke_mysql_backup_restore import RestoreEvidenceError, verify_backup_restore

CONTAINER = "a" * 64
SQL_DATA = b"-- fake disposable backup, never a real secret\n" * 60


class MySqlBackupRestoreTest(unittest.TestCase):
    def fake_env(self, root):
        return {
            "RUNNER_TEMP": str(root),
            "CLEVER_DB_DIALECT": "mysql",
            "CLEVER_DB_URL": EXPECTED_MYSQL_URL,
            "CLEVER_DB_USER": "root",
            "CLEVER_DB_PASSWORD": "test-secret-not-for-command-lines",
            "CLEVER_AUTH_REQUIRED": "true",
        }

    def exercise(self, failed_step=None):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            jar = root / "exact.jar"
            launcher = root / "bin" / "clever"
            commands = []
            runtime_calls = []

            def run(command, **options):
                commands.append((list(command), options))
                if "mysqldump" in command:
                    options["stdout"].write(SQL_DATA)
                phase = ("dump" if "mysqldump" in command
                         else "prepare" if "--execute" in command else "restore")
                return subprocess.CompletedProcess(command, 7 if phase == failed_step else 0)

            def smoke(used_jar, used_log, launcher=None, *, restored=False):
                runtime_calls.append((used_jar, used_log, launcher, restored))
                self.assertEqual(os.environ["CLEVER_DB_URL"], EXPECTED_RESTORED_MYSQL_URL)
                self.assertTrue(restored)

            with (patch.dict("os.environ", self.fake_env(root)),
                  patch("smoke_mysql_backup_restore.subprocess.run", side_effect=run),
                  patch("smoke_mysql_backup_restore.restart", side_effect=smoke)):
                if failed_step is not None:
                    with self.assertRaisesRegex(RestoreEvidenceError, "failed|Cannot restore|Cannot prepare"):
                        verify_backup_restore(CONTAINER, jar, root / "runtime.log", launcher)
                else:
                    result = verify_backup_restore(CONTAINER, jar, root / "runtime.log", launcher)
                    self.assertEqual(len(result), 64)
                    self.assertEqual(len(runtime_calls), 1)
                    self.assertEqual(runtime_calls[0], (jar, root / "runtime.log", launcher, True))
                self.assertEqual(os.environ["CLEVER_DB_URL"], EXPECTED_MYSQL_URL)

            self.assertFalse(list(root.glob("clever-restore-*")))
            self.assertEqual(len(commands), {"dump": 1, "prepare": 2, "restore": 3}.get(failed_step, 3))
            for args, opts in commands:
                self.assertEqual(args[:2], ["docker", "exec"])
                self.assertNotIn("test-secret-not-for-command-lines", " ".join(args))
                self.assertEqual(opts["env"]["MYSQL_PWD"], "test-secret-not-for-command-lines")
                self.assertIn("MYSQL_PWD", args)
                self.assertNotIn("clever_release_jvm", " ".join(args[:5]))
            if failed_step is None:
                dump, ddl, restore = [args for args, _ in commands]
                self.assertIn("--single-transaction", dump)
                self.assertIn("--set-gtid-purged=OFF", dump)
                self.assertEqual(dump[-1], "clever_release_jvm")
                self.assertIn("DROP DATABASE IF EXISTS clever_release_restore", " ".join(ddl))
                self.assertNotIn("DROP DATABASE IF EXISTS clever_release_jvm", " ".join(ddl))
                self.assertIn("--interactive", restore)
                self.assertEqual(restore[-1], "clever_release_restore")
                self.assertTrue(hasattr(commands[-1][1]["stdin"], "read"))
            else:
                self.assertFalse(runtime_calls)

    def test_identical_candidate_runs_once_from_restored_isolated_schema(self):
        self.exercise()

    def test_failed_backup_blocks_restored_runtime(self):
        self.exercise(failed_step="dump")

    def test_failed_schema_preparation_blocks_restored_runtime(self):
        self.exercise(failed_step="prepare")

    def test_failed_import_blocks_restored_runtime(self):
        self.exercise(failed_step="restore")

    def test_rejects_database_url_drift_and_untrusted_container_before_docker(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            for container, url in (
                ("; rm -rf /", EXPECTED_MYSQL_URL),
                ("not-a-container-id", EXPECTED_MYSQL_URL),
                (CONTAINER, EXPECTED_RESTORED_MYSQL_URL),
                (CONTAINER, EXPECTED_MYSQL_URL.replace("3306", "3307")),
            ):
                env = self.fake_env(root)
                env["CLEVER_DB_URL"] = url
                with (self.subTest(container=container, url=url),
                      patch.dict("os.environ", env),
                      patch("smoke_mysql_backup_restore.subprocess.run") as run):
                    with self.assertRaises((RestoreEvidenceError, ValueError)):
                        verify_backup_restore(container, root / "jar", root / "log")
                    run.assert_not_called()

    def test_jvm_and_dual_rc_require_backup_restore_before_final_release(self):
        for workflow in ("jvm-release-candidate.yml", "release-candidate.yml"):
            source = (ROOT / ".github/workflows" / workflow).read_text()
            marker = "      - name: Verify isolated MySQL backup restoration on JVM archive"
            self.assertEqual(source.count(marker), 1)
            step = source.split(marker, 1)[1].split("\n      - name:", 1)[0]
            self.assertIn("python3 scripts/smoke_mysql_backup_restore.py", step)
            self.assertIn("job.services.mysql.id", step)
            self.assertIn("CLEVER_AUTH_REQUIRED: 'true'", step)
            self.assertIn("CLEVER_DB_URL: " + EXPECTED_MYSQL_URL, step)
            self.assertNotIn("continue-on-error", step)
            self.assertNotIn("upload-artifact", step)
            self.assertLess(source.index("scripts/smoke_jvm_restart.py"),
                            source.index("scripts/smoke_mysql_backup_restore.py"))
            if workflow == "release-candidate.yml":
                self.assertLess(source.index("scripts/smoke_mysql_backup_restore.py"),
                                source.index("      - name: Build exact Native Image"))


if __name__ == "__main__":
    unittest.main()

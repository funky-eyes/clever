"""Offline contracts for the isolated PostgreSQL logical restore GA gate."""
from pathlib import Path
import os
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
from smoke_postgres_backup_restore import (
    SOURCE_URL, RESTORED_URL, PostgresRestoreError, verify_backup_restore,
)

CONTAINER = "b" * 64
FAKE_SNAPSHOT = b"PGDMP" + (b"synthetic snapshot, never a real password\n" * 90)


class PostgreSqlBackupRestoreTest(unittest.TestCase):
    def case(self, root):
        jar = root / "candidate.jar"
        jar.write_bytes(b"exact binary for a synthetic test")
        launcher = root / "bin" / "clever"
        launcher.parent.mkdir()
        launcher.write_text("#!/bin/sh\n")
        cert = root / "cert.pem"
        key = root / "key.pem"
        cert.write_text("synthetic certificate")
        key.write_text("synthetic key")
        env = {
            "RUNNER_TEMP": str(root),
            "CLEVER_DB_DIALECT": "postgresql",
            "CLEVER_DB_URL": SOURCE_URL,
            "CLEVER_DB_USER": "clever",
            "CLEVER_DB_PASSWORD": "secret-not-for-argv",
            "CLEVER_AUTH_REQUIRED": "true",
            "CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN": "synthetic-test-token",
            "CLEVER_PORT": "18080",
            "CLEVER_SMOKE_BASE_URL": "https://127.0.0.1:18080",
            "CLEVER_TLS_CERT": str(cert),
            "CLEVER_TLS_KEY": str(key),
        }
        return jar, launcher, env

    def exercise(self, failing=None):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            jar, launcher, env = self.case(root)
            executed = []
            restored_probes = []

            def fake_run(argv, **kwargs):
                cmd = list(argv)
                executed.append((cmd, kwargs))
                if "pg_dump" in cmd:
                    kwargs["stdout"].write(FAKE_SNAPSHOT)
                    name = "dump"
                elif "pg_restore" in cmd:
                    name = "restore"
                else:
                    name = "create"
                return subprocess.CompletedProcess(cmd, 11 if name == failing else 0)

            def fake_probe(used_launcher, used_workdir, used_log):
                self.assertEqual(os.environ["CLEVER_DB_URL"], RESTORED_URL)
                restored_probes.append((used_launcher, used_workdir, used_log))

            with (patch.dict(os.environ, env),
                  patch("smoke_postgres_backup_restore.validate_distribution_launcher",
                        return_value=(launcher, root)),
                  patch("smoke_postgres_backup_restore.subprocess.run", side_effect=fake_run),
                  patch("smoke_postgres_backup_restore.probe_restored",
                        side_effect=fake_probe)):
                if failing:
                    with self.assertRaisesRegex(PostgresRestoreError, "failed|Cannot"):
                        verify_backup_restore(CONTAINER, jar, launcher, root / "jvm.log")
                else:
                    digest = verify_backup_restore(CONTAINER, jar, launcher, root / "jvm.log")
                    self.assertEqual(len(digest), 64)
                    self.assertEqual(restored_probes, [(launcher, root, root / "jvm.log")])
                self.assertEqual(os.environ["CLEVER_DB_URL"], SOURCE_URL)

            self.assertFalse(list(root.glob("clever-postgres-restore-*")))
            self.assertEqual(len(executed), {"dump": 1, "create": 2, "restore": 3}.get(failing, 3))
            for argv, opts in executed:
                self.assertEqual(argv[:2], ["docker", "exec"])
                self.assertIn("PGPASSWORD", argv)
                self.assertEqual(opts["env"]["PGPASSWORD"], "secret-not-for-argv")
                self.assertNotIn("secret-not-for-argv", " ".join(argv))
                self.assertNotIn("DROP DATABASE", " ".join(argv))
                self.assertNotIn("TRUNCATE", " ".join(argv))
            if failing:
                self.assertFalse(restored_probes)
            else:
                dump, create, restore = [c for c, _ in executed]
                self.assertIn("--format=custom", dump)
                self.assertIn("--dbname=clever_release_pg", dump)
                self.assertNotIn("clever_release_pg_restore", " ".join(dump))
                self.assertIn("--command=CREATE DATABASE clever_release_pg_restore OWNER clever",
                              create)
                self.assertIn("--single-transaction", restore)
                self.assertIn("--exit-on-error", restore)
                self.assertIn("--interactive", restore)
                self.assertIn("--dbname=clever_release_pg_restore", restore)
                self.assertTrue(hasattr(executed[-1][1]["stdin"], "read"))

    def test_restored_runtime_uses_exact_candidate_once_and_keeps_source_url(self):
        self.exercise()

    def test_failed_dump_never_creates_or_launches_restored_database(self):
        self.exercise(failing="dump")

    def test_failed_database_creation_never_restores_or_launches(self):
        self.exercise(failing="create")

    def test_failed_restore_never_launches_candidate(self):
        self.exercise(failing="restore")

    def test_bad_container_or_source_url_is_rejected_before_docker(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            jar, launcher, base = self.case(root)
            for invalid, changed in (
                ("oops;rm -rf /", {}),
                (CONTAINER, {"CLEVER_DB_URL": RESTORED_URL}),
                (CONTAINER, {"CLEVER_DB_URL": SOURCE_URL.replace("5432", "5433")}),
                (CONTAINER, {"CLEVER_DB_DIALECT": "mysql"}),
                (CONTAINER, {"CLEVER_DB_USER": "postgres"}),
                (CONTAINER, {"CLEVER_AUTH_REQUIRED": "false"}),
                (CONTAINER, {"CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN": ""}),
            ):
                env = {**base, **changed}
                with (self.subTest(container=invalid, env_change=changed),
                      patch.dict(os.environ, env),
                      patch("smoke_postgres_backup_restore.subprocess.run") as run):
                    with self.assertRaises((PostgresRestoreError, ValueError)):
                        verify_backup_restore(invalid, jar, launcher, root / "jvm.log")
                    run.assert_not_called()

    def test_missing_or_symlinked_tls_and_candidate_are_rejected_before_docker(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            jar, launcher, env = self.case(root)
            alias = root / "linked.jar"
            alias.symlink_to(jar)
            for kwargs, j in (
                ({}, alias),
                ({"CLEVER_TLS_CERT": str(root / "absent.pem")}, jar),
            ):
                with (self.subTest(changes=kwargs, jar=j),
                      patch.dict(os.environ, {**env, **kwargs}),
                      patch("smoke_postgres_backup_restore.subprocess.run") as run):
                    with self.assertRaises(PostgresRestoreError):
                        verify_backup_restore(CONTAINER, j, launcher, root / "jvm.log")
                    run.assert_not_called()

    def test_actual_gha_postgres_restore_gate_runs_only_after_seed_smoke(self):
        for workflow in ("storage-matrix.yml", "jvm-release-candidate.yml"):
            with self.subTest(workflow=workflow):
                text = (ROOT / ".github/workflows" / workflow).read_text()
                smoke = "Smoke packaged JVM artifact on real PostgreSQL"
                restore = "Verify isolated PostgreSQL backup restoration"
                self.assertEqual(text.count("      - name: " + smoke), 1)
                self.assertEqual(text.count("      - name: " + restore), 1)
                self.assertLess(text.index("      - name: " + smoke),
                                text.index("      - name: " + restore))
                section = text.split("      - name: " + restore, 1)[1].split(
                    "\n      - name:", 1)[0]
                self.assertIn("scripts/smoke_postgres_backup_restore.py", section)
                self.assertIn("job.services.postgres.id", section)
                self.assertIn("CLEVER_DB_DIALECT: postgresql", section)
                self.assertIn("CLEVER_AUTH_REQUIRED: 'true'", section)
                self.assertIn("CLEVER_DB_URL: " + SOURCE_URL, section)
                self.assertIn("CLEVER_MYSQL_DRIVER_JAR: ''", section)
                self.assertNotIn("continue-on-error", section)
                self.assertNotIn("upload-artifact", section)
        # A combined Native RC already stops its PostgreSQL service before
        # the JVM smoke. Do not silently claim it ran the JVM-only PG gate.
        native = (ROOT / ".github/workflows/release-candidate.yml").read_text()
        self.assertNotIn("scripts/smoke_postgres_backup_restore.py", native)


if __name__ == "__main__":
    unittest.main()

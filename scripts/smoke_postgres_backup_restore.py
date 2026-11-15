#!/usr/bin/env python3
"""JVM GA: same-candidate PostgreSQL logical backup/restore on isolated CI data.

Only run after strict authenticated MCP smoke populated clever_release_pg.
A bounded pg_dump snapshot is restored into a *different* disposable
PostgreSQL database; the exact previously tested JVM distribution must
start on the restored copy, serve the persisted Gateway/Tools and deny
anonymous management. This is NOT PITR, cross-version upgrade, HA or soak.
The dump may contain credentials and is never uploaded or printed.
"""
from __future__ import annotations

import argparse
import hashlib
import os
from pathlib import Path
import re
import ssl
import subprocess
import sys
import tempfile
from urllib import request

from smoke_jvm_restart import (
    RestartEvidenceError, check_port_absent, validate_base_url,
    validate_distribution_launcher, verify_persisted_state,
)

SOURCE_DATABASE = "clever_release_pg"
RESTORED_DATABASE = "clever_release_pg_restore"
SOURCE_URL = "jdbc:postgresql://127.0.0.1:5432/" + SOURCE_DATABASE
RESTORED_URL = "jdbc:postgresql://127.0.0.1:5432/" + RESTORED_DATABASE
CONTAINER_ID = re.compile(r"^[0-9a-f]{12,64}$")
MAX_DUMP_BYTES = 256 * 1024 * 1024


class PostgresRestoreError(ValueError):
    """Input, backup, restore or exact candidate runtime evidence is invalid."""


def verify_configuration(container: str, jar: Path, launcher: Path) -> tuple[Path, Path]:
    if not CONTAINER_ID.fullmatch(container):
        raise PostgresRestoreError("Expected an exact disposable PostgreSQL service container ID")
    if SOURCE_DATABASE == RESTORED_DATABASE:
        raise PostgresRestoreError("Refusing to overwrite source PostgreSQL database")
    if os.environ.get("CLEVER_DB_DIALECT") != "postgresql":
        raise PostgresRestoreError("PostgreSQL restore requires the PostgreSQL dialect")
    if os.environ.get("CLEVER_DB_URL") != SOURCE_URL:
        raise PostgresRestoreError("PostgreSQL restore requires the exact isolated source URL")
    if os.environ.get("CLEVER_DB_USER") != "clever" or not os.environ.get("CLEVER_DB_PASSWORD"):
        raise PostgresRestoreError("PostgreSQL restore requires the disposable service account")
    if os.environ.get("CLEVER_AUTH_REQUIRED") != "true":
        raise PostgresRestoreError("PostgreSQL restore requires authentication")
    if not os.environ.get("CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN"):
        raise PostgresRestoreError("PostgreSQL restore requires the existing smoke token")
    validate_base_url(os.environ["CLEVER_SMOKE_BASE_URL"], os.environ["CLEVER_PORT"])
    cert = Path(os.environ["CLEVER_TLS_CERT"])
    key = Path(os.environ["CLEVER_TLS_KEY"])
    if (cert.is_symlink() or key.is_symlink()
            or not cert.is_file() or not key.is_file()):
        raise PostgresRestoreError("Missing original TLS identity")
    if jar.suffix != ".jar" or jar.is_symlink() or not jar.is_file():
        raise PostgresRestoreError("Exact candidate JAR is missing or unsafe")
    return validate_distribution_launcher(launcher, jar)


def probe_restored(launcher: Path, workdir: Path, log: Path) -> None:
    base = os.environ["CLEVER_SMOKE_BASE_URL"].rstrip("/")
    port = int(os.environ["CLEVER_PORT"])
    check_port_absent(port)
    cert = Path(os.environ["CLEVER_TLS_CERT"])
    client = request.build_opener(
        request.ProxyHandler({}),
        request.HTTPSHandler(context=ssl.create_default_context(cafile=str(cert))),
    )
    log.parent.mkdir(parents=True, exist_ok=True)
    with log.open("wb") as output:
        process = subprocess.Popen(
            [str(launcher), "run"], cwd=workdir,
            stdout=output, stderr=subprocess.STDOUT, close_fds=True,
        )
        try:
            verify_persisted_state(
                process, client, base, os.environ["CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN"],
            )
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=5)


def verify_backup_restore(container: str, jar: Path, launcher: Path, log: Path) -> str:
    checked_launcher, workdir = verify_configuration(container, jar, launcher)
    root = Path(os.environ["RUNNER_TEMP"])
    if root.is_symlink() or not root.is_dir():
        raise PostgresRestoreError("Missing trusted ephemeral CI directory")

    # Docker -e NAME forwards a value from the caller environment. Passwords
    # never appear in argv, an SQL statement, a printed log or an artifact.
    child_env = {**os.environ, "PGPASSWORD": os.environ["CLEVER_DB_PASSWORD"]}
    docker = ["docker", "exec", "-e", "PGPASSWORD", container]
    with tempfile.TemporaryDirectory(prefix="clever-postgres-restore-", dir=root) as td:
        dump = Path(td) / "postgres-release-snapshot.dump"
        with dump.open("xb") as output:
            result = subprocess.run(
                docker + ["pg_dump", "--username=clever", "--format=custom",
                          "--no-owner", "--no-privileges", "--dbname=" + SOURCE_DATABASE],
                env=child_env, stdout=output, stderr=subprocess.PIPE,
                check=False, timeout=90,
            )
        if result.returncode:
            raise PostgresRestoreError("Isolated pg_dump failed")
        size = dump.stat().st_size
        if not 1024 <= size <= MAX_DUMP_BYTES:
            raise PostgresRestoreError("PostgreSQL snapshot empty or over the bounded size")
        with dump.open("rb") as snapshot:
            digest = hashlib.file_digest(snapshot, "sha256").hexdigest()

        # No DROP, TRUNCATE, or arbitrary database name. A pre-existing restore
        # destination causes an error rather than overwriting evidence.
        prepared = subprocess.run(
            docker + ["psql", "--username=clever", "--dbname=postgres", "--no-psqlrc",
                      "--set=ON_ERROR_STOP=1", "--command=CREATE DATABASE "
                      + RESTORED_DATABASE + " OWNER clever"],
            env=child_env, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE,
            check=False, timeout=20,
        )
        if prepared.returncode:
            raise PostgresRestoreError("Cannot create isolated PostgreSQL restore database")

        with dump.open("rb") as snapshot:
            imported = subprocess.run(
                ["docker", "exec", "--interactive", "-e", "PGPASSWORD", container,
                 "pg_restore", "--username=clever", "--dbname=" + RESTORED_DATABASE,
                 "--no-owner", "--no-privileges", "--single-transaction",
                 "--exit-on-error"],
                env=child_env, stdin=snapshot, stdout=subprocess.DEVNULL,
                stderr=subprocess.PIPE, check=False, timeout=90,
            )
        if imported.returncode:
            raise PostgresRestoreError("Cannot import isolated PostgreSQL snapshot")

        original_url = os.environ["CLEVER_DB_URL"]
        try:
            os.environ["CLEVER_DB_URL"] = RESTORED_URL
            probe_restored(checked_launcher, workdir, log)
        finally:
            os.environ["CLEVER_DB_URL"] = original_url

        print("Same-candidate PostgreSQL restore PASS: snapshot sha256="
              + digest + "; preserved Gateway/Tools and anonymous 401")
        return digest


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--postgres-container", required=True)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--launcher", type=Path, required=True)
    parser.add_argument("--log", type=Path, required=True)
    args = parser.parse_args()
    try:
        verify_backup_restore(args.postgres_container, args.jar, args.launcher, args.log)
    except (PostgresRestoreError, RestartEvidenceError, KeyError, OSError,
            subprocess.SubprocessError, ValueError) as exc:
        print("PostgreSQL backup/restore acceptance FAILED: "
              + str(exc), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())

#!/usr/bin/env python3
"""Release-only MySQL backup/restore acceptance with the SAME JVM candidate.

Run only after the strict JVM smoke and SIGKILL recovery have stopped.
Backup the populated, disposable clever_release_jvm database using MySQL
8.4's own mysqldump, restore to a distinct disposable schema, then start the
same already-verified binary ONCE. The restored instance must pass the
persisted MCP management and anonymous 401 checks.

This tests logical backup restoration of a same-version candidate, NOT an
older binary, downgrade, automated production backup policy or point-in-time
recovery. The transient dump contains credentials; never upload it as an
artifact, print it to CI logs or retain it after verification.
"""
from __future__ import annotations

import argparse
import hashlib
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

from smoke_jvm_restart import (
    EXPECTED_RESTORED_MYSQL_URL, RestartEvidenceError,
    restart, validate_release_mysql_url,
)

SOURCE_SCHEMA = "clever_release_jvm"
RESTORED_SCHEMA = "clever_release_restore"
CONTAINER_ID = re.compile(r"^[0-9a-f]{12,64}$")
MAX_DUMP_BYTES = 256 * 1024 * 1024


class RestoreEvidenceError(ValueError):
    """Release backup, import or restored-runtime evidence is not trustworthy."""


def verify_backup_restore(container: str, jar: Path, log: Path,
                          launcher: Path | None = None) -> str:
    if not CONTAINER_ID.fullmatch(container):
        raise RestoreEvidenceError("Expected the exact GitHub MySQL service container ID")
    if SOURCE_SCHEMA == RESTORED_SCHEMA:
        raise RestoreEvidenceError("Refusing to restore over the source database")
    if os.environ.get("CLEVER_DB_DIALECT") != "mysql":
        raise RestoreEvidenceError("MySQL restore acceptance requires the configured MySQL dialect")
    validate_release_mysql_url(os.environ.get("CLEVER_DB_URL", ""))
    if os.environ.get("CLEVER_DB_USER") != "root":
        raise RestoreEvidenceError("Release backup must use the expected disposable DB account")
    password = os.environ.get("CLEVER_DB_PASSWORD")
    if not password:
        raise RestoreEvidenceError("Missing disposable MySQL service password")
    if os.environ.get("CLEVER_AUTH_REQUIRED") != "true":
        raise RestoreEvidenceError("Release backup restore requires management authentication")

    # Docker forwards -e MYSQL_PWD from the CLI environment: the password is
    # neither a command-line argument nor part of the SQL dump command.
    child_env = {**os.environ, "MYSQL_PWD": password}
    common = ["docker", "exec", "-e", "MYSQL_PWD", container]
    mysql = common + ["mysql", "--user=root"]
    tmp_root = Path(os.environ["RUNNER_TEMP"])
    if not tmp_root.is_dir() or tmp_root.is_symlink():
        raise RestoreEvidenceError("Missing trusted ephemeral runner directory")

    with tempfile.TemporaryDirectory(prefix="clever-restore-", dir=tmp_root) as directory:
        dump = Path(directory) / "release-snapshot.sql"
        with dump.open("xb") as output:
            result = subprocess.run(
                common + [
                    "mysqldump", "--user=root", "--single-transaction", "--quick",
                    "--no-tablespaces", "--set-gtid-purged=OFF", "--routines",
                    "--events", "--triggers", SOURCE_SCHEMA,
                ],
                env=child_env, stdout=output, stderr=subprocess.PIPE, check=False,
            )
        if result.returncode:
            raise RestoreEvidenceError(f"mysqldump failed (exit {result.returncode})")
        size = dump.stat().st_size
        if not 1024 <= size <= MAX_DUMP_BYTES:
            raise RestoreEvidenceError("MySQL snapshot was empty or exceeded the permitted size")
        with dump.open("rb") as snapshot:
            snapshot_sha = hashlib.file_digest(snapshot, "sha256").hexdigest()

        # Dedicated fixed schema; never DROP/CREATE the already-smoked source.
        ddl = (f"DROP DATABASE IF EXISTS {RESTORED_SCHEMA}; "
               f"CREATE DATABASE {RESTORED_SCHEMA} CHARACTER SET utf8mb4;")
        prepared = subprocess.run(
            mysql + ["--execute", ddl],
            env=child_env, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, check=False,
        )
        if prepared.returncode:
            raise RestoreEvidenceError(f"Cannot prepare isolated restore schema (exit {prepared.returncode})")

        with dump.open("rb") as snapshot:
            imported = subprocess.run(
                ["docker", "exec", "--interactive", "-e", "MYSQL_PWD", container,
                 "mysql", "--user=root", RESTORED_SCHEMA],
                env=child_env, stdin=snapshot, stdout=subprocess.DEVNULL,
                stderr=subprocess.PIPE, check=False,
            )
        if imported.returncode:
            raise RestoreEvidenceError(f"Cannot restore MySQL snapshot (exit {imported.returncode})")

        # The only startup probe runs the SAME candidate with the restored DB.
        # Modify the child process environment solely for this bounded operation.
        original_url = os.environ["CLEVER_DB_URL"]
        try:
            os.environ["CLEVER_DB_URL"] = EXPECTED_RESTORED_MYSQL_URL
            restart(jar, log, launcher=launcher, restored=True)
        finally:
            os.environ["CLEVER_DB_URL"] = original_url

        print(f"MySQL logical restore PASS: sha256={snapshot_sha}; "
              "isolated schema booted with persisted MCP Gateway/Tools and HTTP 401")
        return snapshot_sha


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mysql-container", required=True)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--launcher", type=Path)
    parser.add_argument("--log", type=Path, required=True)
    args = parser.parse_args()
    try:
        verify_backup_restore(args.mysql_container, args.jar, args.log, args.launcher)
    except (RestoreEvidenceError, RestartEvidenceError, subprocess.SubprocessError,
            OSError, KeyError) as exc:
        print(f"MySQL backup/restore acceptance FAILED: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())

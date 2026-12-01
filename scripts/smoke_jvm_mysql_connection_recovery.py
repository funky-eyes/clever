#!/usr/bin/env python3
"""CI-only dual JVM recovery after terminating SQL connections in isolated MySQL.

This tests a bounded, transient **connection interruption**, not a database
shutdown, network partition, failover cluster, traffic soak or GA capacity.
The target database name and JVM listeners are fixed; the Docker container ID
must come from the Storage Matrix job's own MySQL service.
"""
from __future__ import annotations

import argparse
import http.server
import os
from pathlib import Path
import re
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import time
from urllib import error

from smoke_jvm_multi_replica import (
    DB_URL, PORTS, Fixture, HaFailure, assert_configuration, base,
    inspect, launch, mcp_call, ready, session, shutdown, wait_for_mcp_fixture,
)
from smoke_session_auth import SessionHttpsClient

EXPECTED_SCHEMA = "clever_jvm_ha_matrix"
MAX_TARGET_SESSIONS = 48
MAX_RECONNECT_SECONDS = 50
CONTAINER_ID = re.compile(r"\A[0-9a-f]{64}\Z")


class SqlFaultError(HaFailure):
    """The isolated live SQL fault cannot be applied or recovered safely."""


def validate_container(value: str) -> str:
    if not CONTAINER_ID.fullmatch(value):
        raise SqlFaultError("only an exact 64-character CI MySQL container ID is allowed")
    return value


def mysql(container_id: str, statement: str) -> subprocess.CompletedProcess[str]:
    validate_container(container_id)
    if not statement:
        raise SqlFaultError("MySQL maintenance command was empty")
    # Password is inherited as an environment variable, never placed in argv
    # or echoed; no arbitrary shell, database name or remote address is accepted.
    env = os.environ.copy()
    env["MYSQL_PWD"] = os.environ["CLEVER_DB_PASSWORD"]
    return subprocess.run(
        ["docker", "exec", "-e", "MYSQL_PWD", container_id,
         "mysql", "-uroot", "--batch", "--skip-column-names", "-e", statement],
        env=env, capture_output=True, text=True, timeout=12, check=False,
    )


def active_session_ids(container_id: str) -> list[int]:
    result = mysql(container_id,
        "SELECT ID FROM information_schema.PROCESSLIST "
        "WHERE DB='clever_jvm_ha_matrix' AND USER='root' "
        "AND ID<>CONNECTION_ID() ORDER BY ID")
    if result.returncode:
        raise SqlFaultError("cannot enumerate isolated CI MySQL sessions")
    entries = [x.strip() for x in result.stdout.splitlines() if x.strip()]
    if not 2 <= len(entries) <= MAX_TARGET_SESSIONS:
        raise SqlFaultError("unexpected isolated CI session count; refusing fault injection")
    if any(not re.fullmatch(r"[1-9][0-9]{0,12}", x) for x in entries):
        raise SqlFaultError("unexpected MySQL session identifier")
    ids = [int(x) for x in entries]
    if len(ids) != len(set(ids)):
        raise SqlFaultError("duplicate MySQL sessions; refusing fault injection")
    return ids


def terminate_isolated_connections(container_id: str) -> tuple[int, int]:
    ids = active_session_ids(container_id)
    terminated = 0
    for session_id in ids:
        # SQL only terminates enumerated numeric connection IDs from our own
        # freshly-created schema. No DROP/DELETE, global kill or Docker restart.
        result = mysql(container_id, f"KILL CONNECTION {session_id}")
        if result.returncode == 0:
            terminated += 1
        elif "Unknown thread id" not in result.stderr:
            raise SqlFaultError("targeted MySQL connection kill failed")
    if terminated == 0:
        raise SqlFaultError("no isolated SQL connection was terminated")
    return terminated, len(ids)


def must_be_unauthorized(client: SessionHttpsClient, token: str | None) -> None:
    status, _ = client.request("GET", "/tools", token=token)
    if status != 401:
        raise SqlFaultError("unauthorized management request escaped session fence")


def recover_node(client: SessionHttpsClient, proc: subprocess.Popen,
                 token: str, tool: str, ca: str, port: int) -> float:
    started = time.monotonic()
    deadline = started + MAX_RECONNECT_SECONDS
    last_error: Exception | None = None
    while time.monotonic() < deadline:
        if proc.poll() is not None:
            raise SqlFaultError("JVM exited during SQL connection fault/recovery")
        try:
            inspect(client, token, tool)
            mcp_call(base(port), token, ca, tool)
            return round((time.monotonic() - started) * 1000, 3)
        except (HaFailure, ValueError, OSError, TimeoutError, ssl.SSLError,
                error.URLError) as exc:
            last_error = exc
        time.sleep(0.5)
    raise SqlFaultError("JVM did not recover authenticated Tool+MCP within bounded deadline") from last_error


def run(jar: Path, container_id: str) -> None:
    validate_container(container_id)
    if not jar.is_file() or jar.is_symlink() or jar.suffix != ".jar":
        raise SqlFaultError("a regular packaged JVM JAR is required")
    assert_configuration()
    if EXPECTED_SCHEMA not in DB_URL:
        raise SqlFaultError("unexpected MySQL schema")
    ca = os.environ["CLEVER_TLS_CERT"]
    a, b = [SessionHttpsClient(base(port), ca) for port in PORTS]
    fixture = http.server.ThreadingHTTPServer(("127.0.0.1", 18083), Fixture)
    thread = threading.Thread(target=fixture.serve_forever, daemon=True)
    thread.start()
    procs: list[subprocess.Popen | None] = [None, None]
    logs = []
    with tempfile.TemporaryDirectory(prefix="clever-sql-reconnect-") as tmp:
        try:
            for n, port in enumerate(PORTS):
                procs[n], log = launch(jar, port, Path(tmp))
                logs.append(log)
                ready(procs[n], (a, b)[n])
            token = session(a)
            name = "ha_sql_reconnect_local"
            status, body = a.request("POST", "/tools", token=token, payload={
                "name": name, "url": "http://127.0.0.1:18083/ha-payload.json",
                "request_type": "GET", "visibility": "public",
                "input_schema": {"type": "object", "properties": {},
                                 "additionalProperties": False},
            })
            from verify_native_smoke_response import check_response
            check_response(body, "tool-create", status, expected_name=name)
            for client, port in ((a, PORTS[0]), (b, PORTS[1])):
                inspect(client, token, name)
                wait_for_mcp_fixture(client, token, name)
                mcp_call(base(port), token, ca, name)
                must_be_unauthorized(client, None)
                must_be_unauthorized(client, "invalid-test-token")

            killed, targeted = terminate_isolated_connections(container_id)
            recovery = {}
            for client, port, proc in zip((a, b), PORTS, procs):
                if proc is None:
                    raise SqlFaultError("JVM was unexpectedly absent")
                recovery[str(port)] = recover_node(client, proc, token, name, ca, port)
                must_be_unauthorized(client, None)

            status, _ = b.request("POST", "/auth/logout", token=token)
            if status != 204:
                raise SqlFaultError("cross-replica logout failed after SQL fault")
            for client in (a, b):
                must_be_unauthorized(client, token)
            print("JVM isolated SQL connection-fault recovery PASS: "
                  f"targeted_sessions={targeted},terminated_sessions={killed},"
                  f"recovery_ms={recovery},auth_fence=401,cross_replica_logout=204")
        finally:
            for proc in procs:
                shutdown(proc)
            for log in logs:
                log.close()
            fixture.shutdown()
            thread.join(timeout=5)
            fixture.server_close()


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", required=True, type=Path)
    parser.add_argument("--mysql-container", required=True)
    args = parser.parse_args()
    try:
        run(args.jar, args.mysql_container)
    except (HaFailure, OSError, ValueError, subprocess.SubprocessError) as exc:
        print("JVM SQL connection-fault acceptance FAILED: "
              + type(exc).__name__, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())

#!/usr/bin/env python3
"""Real two-process JVM/MySQL session and MCP failover acceptance.

Runs only on a dedicated CI runner with the ephemeral database and credentials
created by Storage Matrix. Never operates on a user-supplied network target.
"""
from __future__ import annotations

import argparse
import contextlib
import http.server
import json
import os
from pathlib import Path
import signal
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import time
from urllib import error, request

from smoke_session_auth import SessionHttpsClient, SESSION_TOKEN
from measure_jvm_mcp_load import measure as measure_mcp
from smoke_jvm_restart import strict_json
from jvm_driver_command import jvm_command
from verify_native_smoke_response import MAX_BYTES, ToolListPending, check_response

VERSION = "2026-07-28"
PORTS = (18081, 18082)
SCHEMA = "clever_jvm_ha_matrix"
DB_URL = ("jdbc:mysql://127.0.0.1:3306/" + SCHEMA +
          "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC")


class HaFailure(RuntimeError):
    pass


def assert_configuration() -> None:
    expected = ("CLEVER_JWT_SECRET", "CLEVER_BOOTSTRAP_ADMIN_USERNAME",
                "CLEVER_BOOTSTRAP_ADMIN_PASSWORD", "CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN",
                "CLEVER_DB_PASSWORD", "CLEVER_TLS_CERT", "CLEVER_TLS_KEY")
    if any(not os.environ.get(k) for k in expected):
        raise HaFailure("missing ephemeral CI credentials or TLS identity")
    for name in ("CLEVER_TLS_CERT", "CLEVER_TLS_KEY"):
        if not Path(os.environ[name]).is_file():
            raise HaFailure("TLS certificate/key not available")
    for port in (*PORTS, 18083):
        with socket.socket() as s:
            s.settimeout(1)
            if s.connect_ex(("127.0.0.1", port)) == 0:
                raise HaFailure("expected dedicated loopback port is occupied")


def base(port: int) -> str:
    if port not in PORTS:
        raise HaFailure("unknown fixture JVM port")
    return f"https://127.0.0.1:{port}"


def session(client: SessionHttpsClient) -> str:
    status, body = client.request("POST", "/auth/login", payload={
        "username": os.environ["CLEVER_BOOTSTRAP_ADMIN_USERNAME"],
        "password": os.environ["CLEVER_BOOTSTRAP_ADMIN_PASSWORD"]})
    data = strict_json(body) if status == 200 else {}
    token = data.get("access_token") if isinstance(data, dict) else None
    if status != 200 or not isinstance(token, str) or not SESSION_TOKEN.fullmatch(token):
        raise HaFailure("bootstrap Session login failed")
    return token


def inspect(client: SessionHttpsClient, token: str, tool: str) -> None:
    status, body = client.request("GET", "/tools?include_inactive=true", token=token)
    data = strict_json(body) if status == 200 else None
    if (status != 200 or not isinstance(data, list)
            or sum(isinstance(t, dict) and t.get("name") == tool for t in data) != 1):
        raise HaFailure("cross-node persisted Tool was not visible")


def wait_for_mcp_fixture(client: SessionHttpsClient, token: str, tool: str) -> None:
    """Observe the new session and Tool on the serving snapshot before fault injection."""
    call = request.Request(client.base_url + "/mcp", data=json.dumps({
        "jsonrpc": "2.0", "id": 18, "method": "tools/list",
        "params": {"_meta": {
            "io.modelcontextprotocol/protocolVersion": VERSION,
            "io.modelcontextprotocol/clientCapabilities": {},
        }},
    }).encode("utf-8"), headers={
        "authorization": "Bearer " + token,
        "content-type": "application/json; charset=utf-8",
        "accept": "application/json, text/event-stream",
        "mcp-protocol-version": VERSION,
        "mcp-method": "tools/list",
    })
    # The default serving snapshot has a five-second freshness window. An initial
    # 401 can precede publication of the just-created session to the replica.
    deadline = time.monotonic() + 5
    while (remaining := deadline - time.monotonic()) > 0:
        try:
            response = client.opener.open(call, timeout=min(remaining, 2))
            status = response.status
        except error.HTTPError as exc:
            response = exc
            status = exc.code
        with response:
            # Only the shared validator can classify a 503 as a pending snapshot.
            body = response.read(MAX_BYTES + 1) if status in (200, 503) else b""
        if status != 401:
            try:
                check_response(body, "mcp-list", status, request_id=18,
                               expected_name=tool, wait_for_tool=True)
            except ToolListPending:
                pass
            except (ValueError, RecursionError):
                print(f"MCP fixture probe rejected HTTP {status}", file=sys.stderr)
                raise HaFailure("invalid MCP fixture response") from None
            else:
                if time.monotonic() < deadline:
                    return
                break
        time.sleep(min(0.2, max(0, deadline - time.monotonic())))
    raise HaFailure("fixture session and Tool did not become visible before fault injection")


def mcp_call(endpoint: str, token: str, ca: str, tool: str) -> None:
    payload = {
        "jsonrpc": "2.0", "id": 7, "method": "tools/call",
        "params": {"name": tool, "arguments": {}, "_meta": {
            "io.modelcontextprotocol/protocolVersion": VERSION,
            "io.modelcontextprotocol/clientCapabilities": {},
        }},
    }
    data = json.dumps(payload, separators=(",", ":")).encode("utf-8")
    req = request.Request(endpoint + "/mcp", data=data, method="POST", headers={
        "authorization": "Bearer " + token,
        "content-type": "application/json; charset=utf-8",
        "accept": "application/json, text/event-stream",
        "mcp-protocol-version": VERSION,
        "mcp-method": "tools/call",
        "mcp-name": tool,
    })
    opener = request.build_opener(request.ProxyHandler({}),
                                  request.HTTPSHandler(context=ssl.create_default_context(cafile=ca)))
    try:
        response = opener.open(req, timeout=8)
    except error.HTTPError as exc:
        response = exc
    with response:
        if response.geturl() != endpoint + "/mcp":
            raise HaFailure("unexpected MCP redirect")
        status = response.status
        raw = response.read(1024 * 1024 + 1)
    check_response(raw, "mcp-call", status, request_id=7,
                   expected_source="ha-fixture")


def ready(proc: subprocess.Popen, client: SessionHttpsClient) -> None:
    deadline = time.monotonic() + 75
    while time.monotonic() < deadline:
        if proc.poll() is not None:
            raise HaFailure("JVM exited before becoming healthy")
        try:
            status, body = client.request("GET", "/health")
            data = strict_json(body) if status == 200 else {}
            if status == 200 and data.get("status") == "UP" and data.get("protocol") == VERSION:
                return
        except (OSError, ValueError, error.URLError):
            pass
        time.sleep(0.5)
    raise HaFailure("JVM readiness deadline exceeded")


def launch(jar: Path, port: int, directory: Path) -> tuple[subprocess.Popen, object]:
    env = os.environ.copy()
    env.update({
        "CLEVER_PORT": str(port),
        "CLEVER_DB_DIALECT": "mysql",
        "CLEVER_DB_URL": DB_URL,
        "CLEVER_DB_USER": "root",
        "CLEVER_AUTH_REQUIRED": "true",
        "CLEVER_HTTP3_ENABLED": "false",
        "CLEVER_UPSTREAM_ALLOWED_PRIVATE_HOSTS": "127.0.0.1",
    })
    env.pop("CLEVER_HTTP3_PORT", None)
    log = (directory / f"node-{port}.log").open("wb")
    try:
        proc = subprocess.Popen(
            jvm_command(jar), env=env,
            stdout=log, stderr=subprocess.STDOUT, start_new_session=True)
    except BaseException:
        log.close()
        raise
    return proc, log


def shutdown(proc: subprocess.Popen | None, *, force: bool = False) -> None:
    if proc is None or proc.poll() is not None:
        return
    if force:
        proc.kill()
    else:
        proc.terminate()
    try:
        proc.wait(timeout=12)
    except subprocess.TimeoutExpired:
        proc.kill()
        proc.wait(timeout=8)


class Fixture(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path != "/ha-payload.json":
            self.send_error(404)
            return
        payload = b'{"source":"ha-fixture","ok":true}'
        self.send_response(200)
        self.send_header("content-type", "application/json")
        self.send_header("content-length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, *_):
        return


def run(jar: Path) -> None:
    if not jar.is_file() or jar.is_symlink() or jar.suffix != ".jar":
        raise HaFailure("verified packaged JVM JAR required")
    assert_configuration()
    ca = os.environ["CLEVER_TLS_CERT"]
    a, b = [SessionHttpsClient(base(port), ca) for port in PORTS]
    fixture = http.server.ThreadingHTTPServer(("127.0.0.1", 18083), Fixture)
    server_thread = threading.Thread(target=fixture.serve_forever, daemon=True)
    server_thread.start()
    procs: list[subprocess.Popen | None] = [None, None]
    logs: list[object] = []
    with tempfile.TemporaryDirectory(prefix="clever-ha-") as temp:
        directory = Path(temp)
        try:
            procs[0], stream = launch(jar, PORTS[0], directory)
            logs.append(stream)
            ready(procs[0], a)
            procs[1], stream = launch(jar, PORTS[1], directory)
            logs.append(stream)
            ready(procs[1], b)
            token = session(a)
            name = "ha_recovery_local"
            status, body = a.request("POST", "/tools", token=token, payload={
                "name": name, "url": "http://127.0.0.1:18083/ha-payload.json",
                "request_type": "GET", "visibility": "public",
                "input_schema": {"type": "object", "properties": {},
                                 "additionalProperties": False},
            })
            check_response(body, "tool-create", status, expected_name=name)
            inspect(b, token, name)
            wait_for_mcp_fixture(b, token, name)
            mcp_call(base(PORTS[1]), token, ca, name)
            # Check the manual MCP measurement client against a real JVM before
            # treating its metrics as meaningful. Two low-rate calls per method
            # here are a protocol smoke, never load/soak or capacity evidence.
            for method, sampled_tool in (("tools/list", None), ("tools/call", name)):
                report = measure_mcp(
                    base(PORTS[1]) + "/mcp", token, method, sampled_tool,
                    requests=2, concurrency=1, timeout=8, ca_file=ca)
                if report["errors"] != 0 or report["status_counts"] != {"200": 2}:
                    raise HaFailure("authenticated MCP measurement protocol smoke failed")
            shutdown(procs[0], force=True)
            if procs[0].returncode != -signal.SIGKILL:
                raise HaFailure("faulted replica did not exit via SIGKILL")
            procs[0] = None
            inspect(b, token, name)
            mcp_call(base(PORTS[1]), token, ca, name)
            procs[0], stream = launch(jar, PORTS[0], directory)
            logs.append(stream)
            ready(procs[0], a)
            inspect(a, token, name)
            mcp_call(base(PORTS[0]), token, ca, name)
            status, _ = b.request("POST", "/auth/logout", token=token)
            if status != 204:
                raise HaFailure("revocation on second replica failed")
            for client in (a, b):
                status, _ = client.request("GET", "/tools", token=token)
                if status != 401:
                    raise HaFailure("revoked Session remained valid on a replica")
            print("JVM two-replica failover PASS: shared MySQL Tool/Session, "
                  "authenticated MCP, node SIGKILL, survivor availability, "
                  "restart, cross-replica logout revocation")
        finally:
            for proc in procs:
                shutdown(proc)
            for stream in logs:
                stream.close()
            fixture.shutdown()
            server_thread.join(timeout=5)
            fixture.server_close()
            # Runner-local JVM process logs are never uploaded as artifacts.
            # Print only a brief, secret-free error indicator on failure.


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", required=True, type=Path)
    args = parser.parse_args()
    try:
        run(args.jar)
    except (HaFailure, OSError, ValueError, subprocess.SubprocessError) as exc:
        print("JVM multi-replica acceptance FAILED: " + type(exc).__name__, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())

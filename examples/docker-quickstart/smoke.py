#!/usr/bin/env python3
"""Verify an already healthy Docker quickstart from its host (stdlib only)."""

import http.client
import json
import os
import re
import subprocess
import sys
import time

HOST = "127.0.0.1"
PORT = 6011
ORIGIN = f"http://{HOST}:{PORT}"
CONTAINER = "clever-local-demo"
VERSION = "2026-07-28"
TOOL = "hello_clever"
GREETING = {"message": "Hello from Clever!"}
MAX_RESPONSE_BYTES = 1_048_576


class SmokeError(Exception):
    """A fixed diagnostic safe to put in CI logs."""


def docker_stdout(arguments, env=None):
    try:
        return subprocess.run(
            ["docker", *arguments], env=env, close_fds=True, check=True,
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=10,
        ).stdout.decode("utf-8").rstrip("\n")
    except (OSError, subprocess.SubprocessError, UnicodeError):
        raise SmokeError("Docker could not read the quickstart credential") from None


def password():
    if os.environ.get("DOCKER_HOST"):
        raise SmokeError("Use the same local Docker context as the quickstart")
    context = docker_stdout(["context", "show"])
    if not re.fullmatch(r"[A-Za-z0-9_.-]+", context) or context.startswith("-"):
        raise SmokeError("Docker did not return a valid local context name")
    endpoint = docker_stdout(["context", "inspect", "--format", "{{.Endpoints.docker.Host}}", context])
    if not endpoint.startswith("unix:///") or any(ord(c) < 32 or ord(c) == 127 for c in endpoint):
        raise SmokeError("The quickstart must use a local Unix-socket Docker endpoint")
    env = {key: value for key, value in os.environ.items() if key != "DOCKER_CONTEXT"}
    result = docker_stdout(
        ["--host", endpoint, "exec", CONTAINER, "cat", "/tmp/clever-local-demo/admin-password"], env,
    )
    if not re.fullmatch(r"[0-9a-f]{32}", result):
        raise SmokeError("Docker did not return a valid quickstart credential")
    return result


def request(stage, path, *, payload=None, headers=None, timeout=4, read_json=True):
    # Connect directly to the fixed loopback port: no proxies, redirects or
    # external destinations, even if a response tries to redirect credentials.
    connection = http.client.HTTPConnection(HOST, PORT, timeout=timeout)
    try:
        request_headers = {"Accept": "application/json", **(headers or {})}
        if payload is not None:
            request_headers["Content-Type"] = "application/json"
        connection.request(
            "GET" if payload is None else "POST", path,
            body=None if payload is None else json.dumps(payload), headers=request_headers,
        )
        with connection.getresponse() as response:
            status = response.status
            if not read_json or not (200 <= status < 300 or status == 401):
                return status, {}
            raw = response.read(MAX_RESPONSE_BYTES + 1)
            if len(raw) > MAX_RESPONSE_BYTES:
                raise SmokeError(f"{stage} response was too large")
            try:
                result = json.loads(raw)
            except (ValueError, RecursionError):
                raise SmokeError(f"{stage} returned invalid JSON (HTTP {status})") from None
            if not isinstance(result, dict):
                raise SmokeError(f"{stage} did not return a JSON object (HTTP {status})")
            return status, result
    except (OSError, http.client.HTTPException):
        raise SmokeError(f"{stage} could not reach the quickstart on {ORIGIN}") from None
    finally:
        connection.close()


def call(token, timeout=4, *, discover=False):
    method = "tools/list" if discover else "tools/call"
    headers = {
        "Origin": ORIGIN,
        "Accept": "application/json, text/event-stream",
        "Mcp-Protocol-Version": VERSION,
        "Mcp-Method": method,
    }
    params = {"_meta": {
        "io.modelcontextprotocol/protocolVersion": VERSION,
        "io.modelcontextprotocol/clientCapabilities": {},
    }}
    if not discover:
        headers["Mcp-Name"] = TOOL
        params.update(name=TOOL, arguments={})
    if token is not None:
        headers["Authorization"] = "Bearer " + token
    return request(
        "MCP " + method, "/mcp", headers=headers, timeout=timeout,
        payload={"jsonrpc": "2.0", "id": 2 if discover else 1, "method": method, "params": params},
    )


def require_status(stage, actual, expected):
    if actual != expected:
        raise SmokeError(f"{stage}: expected HTTP {expected}, got {actual}")


def run():
    status, health = request("Health", "/health")
    require_status("Health", status, 200)
    if health.get("status") != "UP":
        raise SmokeError("Health did not report UP")
    status, _ = request("Console", "/console/", read_json=False)
    require_status("Console", status, 200)

    status, _ = call(None)
    require_status("Anonymous MCP tools/call", status, 401)

    status, login = request(
        "Login", "/auth/login", headers={"Origin": ORIGIN},
        payload={"username": "admin", "password": password()},
    )
    require_status("Login", status, 200)
    token = login.get("access_token")
    if not isinstance(token, str) or not re.fullmatch(r"[A-Za-z0-9_.-]{1,8192}", token):
        raise SmokeError("Login returned no valid session token")

    # Only discovery can be retried while a new session reaches the snapshot.
    deadline = time.monotonic() + 10
    while True:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise SmokeError("The new session was not visible within 10 seconds")
        status, reply = call(token, min(4, remaining), discover=True)
        if status != 401 or reply.get("detail") not in ("Invalid session", "Unauthorized"):
            break
        time.sleep(min(0.5, max(0, deadline - time.monotonic())))
    require_status("Authenticated MCP tools/list", status, 200)
    result = reply.get("result")
    if (reply.get("jsonrpc") != "2.0" or type(reply.get("id")) is not int or reply["id"] != 2
            or "error" in reply or not isinstance(result, dict) or not isinstance(result.get("tools"), list)
            or not any(isinstance(tool, dict) and tool.get("name") == TOOL for tool in result["tools"])):
        raise SmokeError("Authenticated MCP tools/list did not return the demo tool")

    status, reply = call(token)
    require_status("Authenticated MCP tools/call", status, 200)
    result = reply.get("result")
    if (reply.get("jsonrpc") != "2.0" or type(reply.get("id")) is not int or reply["id"] != 1
            or "error" in reply or not isinstance(result, dict)
            or result.get("isError") is not False or result.get("structuredContent") != GREETING):
        raise SmokeError("Authenticated MCP tools/call returned an unexpected result")
    print("Quickstart smoke: health UP, console HTTP 200, anonymous MCP HTTP 401")
    print('MCP tools/call: {"message": "Hello from Clever!"}')


if __name__ == "__main__":
    try:
        run()
    except SmokeError as error:
        print(f"Quickstart smoke failed: {error}", file=sys.stderr)
        sys.exit(1)

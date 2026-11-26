#!/usr/bin/env python3
"""Release-only same-version cross-build JVM upgrade acceptance.

An old, SHA-pinned, previously verified Draft JVM candidate (0.3.41, commit
b7cf117c...) creates MCP Gateway/Tool fixtures in an isolated MySQL schema.
The *current* exact-candidate JVM is then booted against that SAME schema.
It must retain the fixtures, stable database identity and migration history,
reject unauthenticated management requests, and execute persisted Local and
Federated MCP tools over authenticated TCP/TLS after the upgrade. It also
verifies that an old JWT session survives the upgrade and one current-binary
restart, can be revoked afterwards, and that restart is migration-idempotent.

This does NOT prove an older semantic-version binary/schema upgrades, or that
schema downgrade/automatic rollback is supported. It is never daily CI.
The real MySQL old->new transition must also install exact v22/v23 core
migrations, the Gateway mode column, and an empty MRTR table/expiry index.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
from jvm_driver_command import jvm_command
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Thread
import re
import ssl
import subprocess
import sys
import tempfile
import time
from urllib import error, request

from smoke_jvm_restart import (
    EXPECTED_PROTOCOL, MAX_JSON_BYTES, RestartEvidenceError,
    check_port_absent, http_response, require_names, strict_json,
    validate_base_url, validate_distribution_launcher,
)

PREVIOUS_SHA = "b7cf117c3c0acce0b1a5c8b4fbd146a993b41321"
PREVIOUS_RELEASE_ID = 410252568
PREVIOUS_ASSET_ID = 632883172
PREVIOUS_JAR_SHA256 = "2a2a71cf6980666eb2e7d1b96b8dc10ba006cfe5cbf66e5f529ebf67d981bd99"
PREVIOUS_JAR_SIZE = 54577327
PREVIOUS_TAG = f"candidate-jvm-0.3.41-{PREVIOUS_SHA}"
REPO = "funky-eyes/clever"
UPGRADE_SCHEMA = "clever_release_upgrade"
UPGRADE_DB_URL = (
    "jdbc:mysql://127.0.0.1:3306/clever_release_upgrade"
    "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC"
)
GATEWAY_NAME = "upgrade_candidate_gateway"
TOOL_NAME = "upgrade_candidate_tool"
REMOTE_TOOL_NAME = "remote_upgrade_probe"
CONTAINER_ID = re.compile(r"^[a-f0-9]{12,64}$")
SESSION_TOKEN = re.compile(r"^[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+$")
HISTORY_ENTRY = re.compile(
    r"^(?:migration:[A-Za-z0-9_.-]+|legacy-core):[1-9][0-9]*:[0-9a-f]{64}:[0-9]+$"
)
MCP_META = {
    "io.modelcontextprotocol/protocolVersion": EXPECTED_PROTOCOL,
    "io.modelcontextprotocol/clientCapabilities": {},
}


class UpgradeEvidenceError(ValueError):
    """Old-candidate identity, seeded schema or new-candidate evidence is invalid."""


class NoRedirects(request.HTTPRedirectHandler):
    """Never forward a bootstrap/JWT Bearer or password to a redirected host."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def verify_previous_release(metadata: dict) -> None:
    """Pin the actual previous *Draft* release and exact digest, not a tag name alone."""
    if (metadata.get("id") != PREVIOUS_RELEASE_ID
            or metadata.get("tag_name") != PREVIOUS_TAG
            or metadata.get("draft") is not True
            or metadata.get("prerelease") is not True):
        raise UpgradeEvidenceError("Prior candidate release identity or Draft state changed")
    matches = [a for a in metadata.get("assets", [])
               if a.get("id") == PREVIOUS_ASSET_ID]
    if (len(matches) != 1 or matches[0].get("name") != "clever-core-0.3.41.jar"
            or matches[0].get("size") != PREVIOUS_JAR_SIZE
            or matches[0].get("digest") != "sha256:" + PREVIOUS_JAR_SHA256
            or matches[0].get("state") != "uploaded"):
        raise UpgradeEvidenceError("Previous JVM asset no longer matches pinned release evidence")


def github_api(path: str, token: str, *, accept: str):
    """Only known absolute GitHub API endpoints may be used as asset sources."""
    if path not in (f"releases/{PREVIOUS_RELEASE_ID}",
                    f"releases/assets/{PREVIOUS_ASSET_ID}"):
        raise UpgradeEvidenceError("Untrusted previous release path")
    url = f"https://api.github.com/repos/{REPO}/{path}"
    return request.urlopen(request.Request(url, headers={
        "Accept": accept,
        "Authorization": "Bearer " + token,
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": "clever-rc-upgrade-evidence",
    }), timeout=35)


def fetch_previous_jar(target: Path, token: str) -> None:
    if not token:
        raise UpgradeEvidenceError("Release asset download requires GitHub token")
    with github_api(f"releases/{PREVIOUS_RELEASE_ID}", token,
                    accept="application/vnd.github+json") as response:
        raw = response.read(256 * 1024 + 1)
    if len(raw) > 256 * 1024:
        raise UpgradeEvidenceError("Previous release metadata too large")
    metadata = strict_json(raw)
    if not isinstance(metadata, dict):
        raise UpgradeEvidenceError("Previous release metadata malformed")
    verify_previous_release(metadata)
    digest = hashlib.sha256()
    total = 0
    with github_api(f"releases/assets/{PREVIOUS_ASSET_ID}", token,
                    accept="application/octet-stream") as response, target.open("xb") as output:
        while block := response.read(1024 * 1024):
            total += len(block)
            if total > PREVIOUS_JAR_SIZE:
                raise UpgradeEvidenceError("Previous JVM asset exceeded pinned size")
            digest.update(block)
            output.write(block)
    if total != PREVIOUS_JAR_SIZE or digest.hexdigest() != PREVIOUS_JAR_SHA256:
        raise UpgradeEvidenceError("Previous JVM bytes differ from pinned exact SHA-256")


class UpgradeUpstreamHandler(BaseHTTPRequestHandler):
    """A loopback-only one-tool MCP fixture identical in shape to JVM smoke."""

    def log_message(self, _format: str, *args) -> None:
        pass

    def send_json(self, status: int, payload: dict) -> None:
        raw = json.dumps(payload, separators=(",", ":")).encode("utf-8")
        self.send_response(status)
        self.send_header("content-type", "application/json")
        self.send_header("content-length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self) -> None:
        if self.path == "/payload.json":
            self.send_json(200, {"source": "upgrade-candidate", "ok": True})
        else:
            self.send_json(404, {"error": "not found"})

    def do_POST(self) -> None:
        try:
            size = int(self.headers.get("content-length", "0"))
            if size < 1 or size > 1024 * 64:
                raise ValueError("invalid request length")
            body = json.loads(self.rfile.read(size))
            method = body.get("method")
            if method == "server/discover":
                result = {
                    "resultType": "complete", "ttlMs": 0, "cacheScope": "private",
                    "supportedVersions": [EXPECTED_PROTOCOL],
                    "capabilities": {"tools": {}},
                }
            elif method == "tools/list":
                result = {
                    "resultType": "complete", "ttlMs": 0, "cacheScope": "private",
                    "tools": [{"name": REMOTE_TOOL_NAME,
                               "description": "Release upgrade witness",
                               "inputSchema": {"type": "object", "properties": {},
                                               "additionalProperties": False}}],
                }
            elif method == "tools/call":
                params = body.get("params")
                if not isinstance(params, dict) or params.get("name") != REMOTE_TOOL_NAME:
                    self.send_json(200, {"jsonrpc": "2.0", "id": body.get("id"),
                                         "error": {"code": -32601, "message": "unknown tool"}})
                    return
                result = {
                    "resultType": "complete",
                    "content": [{"type": "text", "text": "upgrade-candidate-remote-call"}],
                    "structuredContent": {"source": "upgrade-candidate-remote-call"},
                    "isError": False,
                }
            else:
                self.send_json(200, {"jsonrpc": "2.0", "id": body.get("id"),
                                     "error": {"code": -32601, "message": "unsupported method"}})
                return
            self.send_json(200, {"jsonrpc": "2.0", "id": body.get("id"), "result": result})
        except (ValueError, KeyError, AttributeError, json.JSONDecodeError):
            self.send_json(400, {"error": "invalid request"})


def mysql_query(container: str, statement: str, password: str) -> list[str]:
    command = ["docker", "exec", "-e", "MYSQL_PWD", container,
               "mysql", "--user=root", "--batch", "--skip-column-names",
               "--raw", "--execute", statement]
    result = subprocess.run(command, env={**os.environ, "MYSQL_PWD": password},
                            capture_output=True, check=False, timeout=45)
    if result.returncode or len(result.stdout) > 256 * 1024:
        raise UpgradeEvidenceError("Isolated MySQL query failed or output exceeded limit")
    return result.stdout.decode("utf-8").splitlines()


def migration_history(container: str, password: str) -> list[str]:
    """Fingerprint *all* immutable history fields in both module and legacy tables.

    Comparing just module_id + version silently overlooks an overwritten
    description or applied_at. SQL hashes the description, avoiding raw schema
    comments in workflow evidence, while preserving an exact change witness.
    """
    module = mysql_query(
        container,
        "SELECT CONCAT('migration:', module_id, ':', version, ':', "
        "SHA2(description,256), ':', applied_at) FROM " + UPGRADE_SCHEMA
        + ".clever_schema_migration ORDER BY module_id,version",
        password,
    )
    legacy = mysql_query(
        container,
        "SELECT CONCAT('legacy-core:', version, ':', SHA2(description,256), "
        "':', applied_at) FROM " + UPGRADE_SCHEMA
        + ".clever_schema_version ORDER BY version",
        password,
    )
    entries = module + legacy
    if (not module or not legacy or len(set(entries)) != len(entries)
            or not all(HISTORY_ENTRY.fullmatch(row) for row in entries)
            or not any(row.startswith("migration:core:") for row in module)):
        raise UpgradeEvidenceError("Upgrade schema has missing or inconsistent migration history")
    return sorted(entries)


def snapshot(container: str, password: str) -> tuple[list[str], list[str]]:
    """Compare all three persistent catalog entities across the binary transition.

    /tools creates a LOCAL tool in clever_local_tool. The discovered MCP tool
    belongs to clever_tool and is linked to its parent clever_gateway. Confusing
    these two tool tables previously caused a false RC upgrade failure.
    """
    rows = mysql_query(
        container,
        "SELECT CONCAT('federated-tool:', t.id, ':', t.name) FROM " + UPGRADE_SCHEMA
        + ".clever_tool t JOIN " + UPGRADE_SCHEMA
        + ".clever_gateway g ON g.id=t.gateway_id"
        + " WHERE g.name='" + GATEWAY_NAME + "' AND t.name='" + REMOTE_TOOL_NAME + "'"
        + " UNION ALL SELECT CONCAT('gateway:', id, ':', name) FROM " + UPGRADE_SCHEMA
        + ".clever_gateway WHERE name='" + GATEWAY_NAME + "'"
        + " UNION ALL SELECT CONCAT('local-tool:', id, ':', name) FROM " + UPGRADE_SCHEMA
        + ".clever_local_tool WHERE name='" + TOOL_NAME + "' ORDER BY 1",
        password,
    )
    expected = {"federated-tool": REMOTE_TOOL_NAME, "gateway": GATEWAY_NAME,
                "local-tool": TOOL_NAME}
    found: dict[str, str] = {}
    for row in rows:
        parts = row.split(":", 2)
        if (len(parts) != 3 or parts[0] not in expected or parts[0] in found
                or not parts[1] or parts[2] != expected[parts[0]]):
            raise UpgradeEvidenceError("Persisted Gateway/Local/Federated Tool identities invalid")
        found[parts[0]] = parts[1]
    if len(rows) != 3 or set(found) != set(expected):
        raise UpgradeEvidenceError("Persisted Gateway/Local/Federated Tool identities missing")
    return sorted(rows), migration_history(container, password)


def require_migration_history_upgrade(old: list[str] | None, current: list[str]) -> None:
    # New migrations are legal, rewriting or deleting an already-applied row is not.
    if not old or not set(old).issubset(set(current)):
        raise UpgradeEvidenceError("Migration history lost or mutated across candidate upgrade")



# The independently pinned old JVM exposes core migrations only through v21.
# A successful restart is not enough: assert the real binary transition
# installed *both* exact additive migrations, not just the previous history.
REQUIRED_UPGRADE_CORE = {
    22: "persist Gateway catalog versus direct-proxy mode",
    23: "encrypted one-use Direct Proxy MRTR continuations",
}
EXPECTED_MRTR_COLUMNS = {
    "id", "gateway_id", "gateway_version", "tool_name",
    "arguments_fingerprint", "creator_subject", "credential_type",
    "creator_workload_id", "upstream_state_enc", "input_requests_enc",
    "created_at", "expires_at", "consumed_at",
}


def require_v23_mrtr_upgrade(old: list[str] | None, current: list[str],
                            container: str, password: str) -> None:
    """Evidence that the *real* old -> new MySQL candidate transition applied v22/v23.

    This does not exercise rollback to the old binary, nor assert MRTR is
    enabled: the continuation table must start empty with MRTR default off.
    """
    if not old:
        raise UpgradeEvidenceError("Missing historical migration history")
    for stem in ("migration:core:", "legacy-core:"):
        if sum(row.startswith(stem + "21:") for row in old) != 1:
            raise UpgradeEvidenceError("Pinned historical JVM did not reach core migration v21")
        for version, description in REQUIRED_UPGRADE_CORE.items():
            prefix = f"{stem}{version}:"
            if any(row.startswith(prefix) for row in old):
                raise UpgradeEvidenceError("Pinned historical JVM unexpectedly already applied v22/v23")
            digest = hashlib.sha256(description.encode("utf-8")).hexdigest()
            expected = f"{prefix}{digest}:"
            matching = [row for row in current if row.startswith(prefix)]
            if len(matching) != 1 or not matching[0].startswith(expected):
                raise UpgradeEvidenceError("Core v22/v23 migration evidence is absent or altered")

    # INFORMATION_SCHEMA evidence checks the actual MySQL upgrade target,
    # rather than trusting migration-history rows alone (MySQL DDL autocommits).
    cols = mysql_query(container,
        "SELECT COLUMN_NAME FROM information_schema.COLUMNS "
        "WHERE TABLE_SCHEMA='" + UPGRADE_SCHEMA + "' "
        "AND TABLE_NAME='clever_direct_mrtr_binding' ORDER BY ORDINAL_POSITION",
        password)
    if len(cols) != len(EXPECTED_MRTR_COLUMNS) or set(cols) != EXPECTED_MRTR_COLUMNS:
        raise UpgradeEvidenceError("Real MySQL v23 MRTR table columns are missing or unexpected")
    mode = mysql_query(container,
        "SELECT COLUMN_NAME FROM information_schema.COLUMNS "
        "WHERE TABLE_SCHEMA='" + UPGRADE_SCHEMA + "' "
        "AND TABLE_NAME='clever_gateway' AND COLUMN_NAME='gateway_mode'",
        password)
    if mode != ["gateway_mode"]:
        raise UpgradeEvidenceError("Real MySQL v22 Gateway mode column is absent")
    index = mysql_query(container,
        "SELECT CONCAT(SEQ_IN_INDEX, ':', COLUMN_NAME) "
        "FROM information_schema.STATISTICS "
        "WHERE TABLE_SCHEMA='" + UPGRADE_SCHEMA + "' "
        "AND TABLE_NAME='clever_direct_mrtr_binding' "
        "AND INDEX_NAME='idx_clever_direct_mrtr_expiry' ORDER BY SEQ_IN_INDEX",
        password)
    if index != ["1:expires_at", "2:id"]:
        raise UpgradeEvidenceError("Real MySQL v23 MRTR expiry index is missing or altered")
    rows = mysql_query(container,
        "SELECT COUNT(*) FROM " + UPGRADE_SCHEMA + ".clever_direct_mrtr_binding",
        password)
    if rows != ["0"]:
        raise UpgradeEvidenceError("Newly migrated MRTR table must start empty and default-off")


def post_json(opener, base: str, suffix: str, token: str, payload: dict, expected: int) -> None:
    url = base + suffix
    content = json.dumps(payload, separators=(",", ":")).encode("utf-8")
    req = request.Request(url, data=content, method="POST", headers={
        "Content-Type": "application/json", "Accept": "application/json",
        "Authorization": "Bearer " + token,
    })
    try:
        response = opener.open(req, timeout=8)
    except error.HTTPError as exc:
        response = exc
    with response:
        if response.geturl() != url:
            raise UpgradeEvidenceError("Seed API redirected away from exact loopback endpoint")
        status = response.status
        raw = response.read(MAX_JSON_BYTES + 1)
        if status != expected or len(raw) > MAX_JSON_BYTES:
            raise UpgradeEvidenceError(f"Previous JVM could not seed {suffix} (HTTP {status})")
        obj = strict_json(raw)
        if (not isinstance(obj, dict) or obj.get("name") != payload["name"]
                or not isinstance(obj.get("id"), str) or not obj["id"]):
            raise UpgradeEvidenceError(f"Previous JVM seed API returned wrong {suffix} identity")
        if suffix == "/gateways" and obj.get("tool_count") != 1:
            raise UpgradeEvidenceError("Previous JVM Gateway did not discover its MCP fixture tool")


def probe_mcp_call(opener, base: str, token: str, name: str,
                   expected_source: str, rpc_id: int) -> None:
    """Prove persisted Local/Federated Tools still execute after the binary upgrade."""
    url = base + "/mcp"
    body = json.dumps({
        "jsonrpc": "2.0", "id": rpc_id, "method": "tools/call",
        "params": {"name": name, "arguments": {}, "_meta": MCP_META},
    }, separators=(",", ":")).encode("utf-8")
    req = request.Request(url, data=body, method="POST", headers={
        "Authorization": "Bearer " + token,
        "Content-Type": "application/json; charset=utf-8",
        "Accept": "application/json, text/event-stream",
        "Mcp-Protocol-Version": EXPECTED_PROTOCOL,
        "Mcp-Method": "tools/call",
        "Mcp-Name": name,
    })
    try:
        response = opener.open(req, timeout=8)
    except error.HTTPError as exc:
        response = exc
    with response:
        if response.geturl() != url:
            raise UpgradeEvidenceError("Post-upgrade MCP call redirected off loopback")
        status = response.status
        raw = response.read(MAX_JSON_BYTES + 1)
        if (status != 200 or len(raw) > MAX_JSON_BYTES
                or "application/json" not in response.headers.get("content-type", "").lower()):
            raise UpgradeEvidenceError(f"Post-upgrade MCP {name} returned invalid HTTP evidence")
    data = strict_json(raw)
    if (not isinstance(data, dict) or data.get("jsonrpc") != "2.0"
            or type(data.get("id")) is not int or data["id"] != rpc_id
            or "error" in data or not isinstance(data.get("result"), dict)):
        raise UpgradeEvidenceError(f"Post-upgrade MCP {name} returned invalid JSON-RPC")
    result = data["result"]
    if (result.get("resultType") != "complete" or result.get("isError") is not False
            or not isinstance(result.get("content"), list) or not result["content"]
            or not isinstance(result.get("structuredContent"), dict)
            or result["structuredContent"].get("source") != expected_source):
        raise UpgradeEvidenceError(f"Post-upgrade MCP {name} failed execution continuity")


def session_post(opener, base: str, suffix: str, *,
                 token: str | None = None, payload: dict | None = None) -> tuple[int, bytes]:
    """No redirects, bounded bodies, and exact loopback destination for auth POSTs."""
    url = base + suffix
    headers = {"Accept": "application/json"}
    if token is not None:
        headers["Authorization"] = "Bearer " + token
    data = b"" if payload is None else json.dumps(
        payload, separators=(",", ":")).encode("utf-8")
    if payload is not None:
        headers["Content-Type"] = "application/json"
    req = request.Request(url, data=data, method="POST", headers=headers)
    try:
        response = opener.open(req, timeout=8)
    except error.HTTPError as exc:
        response = exc
    with response:
        if response.geturl() != url:
            raise UpgradeEvidenceError("Upgrade session API redirected off loopback")
        status = response.status
        raw = response.read(MAX_JSON_BYTES + 1)
        if len(raw) > MAX_JSON_BYTES:
            raise UpgradeEvidenceError("Upgrade session API returned oversized body")
        if status == 200 and "application/json" not in response.headers.get(
                "content-type", "").lower():
            raise UpgradeEvidenceError("Upgrade session API returned non-JSON success")
    return status, raw


def check_session_active(opener, base: str, token: str,
                         expected_jti: str | None = None) -> str:
    """Require a DB-backed active JTI and authorized management via the exact JWT."""
    status, raw = http_response(opener, base + "/auth/sessions", token)
    if status != 200:
        raise UpgradeEvidenceError("Historical JWT session not active after binary transition")
    body = strict_json(raw)
    if not isinstance(body, dict) or not isinstance(body.get("sessions"), list):
        raise UpgradeEvidenceError("Historical session listing is malformed")
    current = [s for s in body["sessions"] if isinstance(s, dict)
               and s.get("current") is True and isinstance(s.get("session_id"), str)
               and bool(s["session_id"])]
    if len(current) != 1:
        raise UpgradeEvidenceError("Historical JWT session JTI is missing or ambiguous")
    session_id = current[0]["session_id"]
    if expected_jti is not None and session_id != expected_jti:
        raise UpgradeEvidenceError("Historical JWT session JTI changed across binaries")
    status, _ = http_response(opener, base + "/tools", token)
    if status != 200:
        raise UpgradeEvidenceError("Historical JWT no longer authorizes management")
    return session_id


def seed_old_session(opener, base: str, username: str, password: str) -> tuple[str, str]:
    """Create one real historic-login session and prove it is stored before shutdown."""
    status, raw = session_post(opener, base, "/auth/login",
                               payload={"username": username, "password": password})
    if status != 200:
        raise UpgradeEvidenceError("Historical JVM bootstrap-admin login failed")
    login = strict_json(raw)
    if not isinstance(login, dict):
        raise UpgradeEvidenceError("Historical JVM login returned a malformed response")
    token = login.get("access_token")
    token_type = login.get("token_type")
    if (not isinstance(token, str) or SESSION_TOKEN.fullmatch(token) is None
            or not isinstance(token_type, str) or token_type.lower() != "bearer"
            or login.get("token_use") != "session"
            or type(login.get("expires_in")) is not int or login["expires_in"] < 60):
        raise UpgradeEvidenceError("Historical JVM login did not produce a valid JWT session")
    return token, check_session_active(opener, base, token)


def revoke_upgraded_session(opener, base: str, token: str) -> None:
    """Logout must revoke the old JTI in the upgraded database immediately."""
    status, _ = session_post(opener, base, "/auth/logout", token=token)
    if status != 204:
        raise UpgradeEvidenceError("Upgrade JWT logout failed")
    for route in ("/auth/sessions", "/tools"):
        status, _ = http_response(opener, base + route, token)
        if status != 401:
            raise UpgradeEvidenceError("Revoked historical JWT still authorized " + route)


def wait_ready(process: subprocess.Popen, opener, base: str) -> None:
    deadline = time.monotonic() + 70
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise UpgradeEvidenceError("Upgrade candidate exited before readiness")
        try:
            status, raw = http_response(opener, base + "/health")
            obj = strict_json(raw) if status == 200 else None
            if (status == 200 and isinstance(obj, dict) and obj.get("status") == "UP"
                    and obj.get("protocol") == EXPECTED_PROTOCOL):
                return
        except (OSError, error.URLError, TimeoutError, ConnectionError):
            pass
        time.sleep(0.5)
    raise UpgradeEvidenceError("Upgrade candidate JVM never became healthy")


def verify_authorization_and_fixtures(opener, base: str, token: str) -> None:
    status, _ = http_response(opener, base + "/gateways")
    if status != 401:
        raise UpgradeEvidenceError("Anonymous Gateway management bypassed authentication")
    for suffix, name in (("/gateways?include_inactive=true", GATEWAY_NAME),
                         ("/tools?include_inactive=true", TOOL_NAME)):
        status, raw = http_response(opener, base + suffix, token)
        if status != 200:
            raise UpgradeEvidenceError(f"Upgraded management API {suffix} returned HTTP {status}")
        require_names(raw, (name,), "Upgraded MCP management")
    # Durable SQL/catalog rows are insufficient: execute both persisted routes
    # over the upgraded JVM's authenticated TCP/TLS MCP endpoint. HTTP/3 is
    # intentionally left to the existing one-pass release protocol smoke.
    probe_mcp_call(opener, base, token, TOOL_NAME, "upgrade-candidate", 21)
    probe_mcp_call(opener, base, token, REMOTE_TOOL_NAME,
                   "upgrade-candidate-remote-call", 22)


def upgrade(new_jar: Path, log: Path, container: str,
            launcher: Path | None = None) -> str:
    if not CONTAINER_ID.fullmatch(container):
        raise UpgradeEvidenceError("Expected exact GitHub MySQL service container ID")
    if (os.environ.get("CLEVER_DB_DIALECT") != "mysql"
            or os.environ.get("CLEVER_DB_USER") != "root"
            or not os.environ.get("CLEVER_DB_PASSWORD")):
        raise UpgradeEvidenceError("Upgrade must use the disposable MySQL service credentials")
    if (os.environ.get("CLEVER_DB_URL") != UPGRADE_DB_URL
            or os.environ.get("CLEVER_AUTH_REQUIRED") != "true"
            or not os.environ.get("CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN")
            or not os.environ.get("CLEVER_JWT_SECRET")
            or not os.environ.get("CLEVER_BOOTSTRAP_ADMIN_USERNAME")
            or not os.environ.get("CLEVER_BOOTSTRAP_ADMIN_PASSWORD")):
        raise UpgradeEvidenceError("Upgrade must use exact isolated database and authentication")
    if (not new_jar.is_file() or new_jar.suffix != ".jar" or new_jar.is_symlink()
            or not os.environ.get("GH_TOKEN")):
        raise UpgradeEvidenceError("Missing exact current candidate or GitHub asset token")
    base = os.environ["CLEVER_SMOKE_BASE_URL"].rstrip("/")
    port = os.environ["CLEVER_PORT"]
    validate_base_url(base, port)
    cert = Path(os.environ["CLEVER_TLS_CERT"])
    key = Path(os.environ["CLEVER_TLS_KEY"])
    if not cert.is_file() or not key.is_file():
        raise UpgradeEvidenceError("Upgrade must reuse the trusted loopback TLS identity")
    if launcher is not None:
        exe, new_cwd = validate_distribution_launcher(launcher, new_jar)
        new_command = [str(exe), "run"]
    else:
        new_command = jvm_command(new_jar)
        new_cwd = Path(__file__).resolve().parents[1]
    with new_jar.open("rb") as stream:
        new_digest = hashlib.file_digest(stream, "sha256").hexdigest()
    if new_digest == PREVIOUS_JAR_SHA256:
        raise UpgradeEvidenceError("Old and new JARs must be distinct builds")

    client = request.build_opener(
        request.ProxyHandler({}), NoRedirects(),
        request.HTTPSHandler(context=ssl.create_default_context(cafile=str(cert))),
    )
    password = os.environ["CLEVER_DB_PASSWORD"]
    token = os.environ["CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN"]
    tmp_root = Path(os.environ["RUNNER_TEMP"])
    if not tmp_root.is_dir() or tmp_root.is_symlink():
        raise UpgradeEvidenceError("Missing private Runner temporary directory")
    if log.parent.resolve() != tmp_root.resolve() or log.is_symlink():
        raise UpgradeEvidenceError("Upgrade log must remain inside the Runner temp directory")
    log.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="clever-prior-jvm-", dir=tmp_root) as td:
        old_jar = Path(td) / "previous-candidate.jar"
        fetch_previous_jar(old_jar, os.environ["GH_TOKEN"])
        # On a disposable RC runner only: never touch clever_release_jvm or clever_native.
        mysql_query(container, f"DROP DATABASE IF EXISTS {UPGRADE_SCHEMA}; "
                    f"CREATE DATABASE {UPGRADE_SCHEMA} CHARACTER SET utf8mb4", password)
        commands = [
            ("previous-candidate", jvm_command(old_jar), Path(td)),
            ("current-candidate", new_command, new_cwd),
            ("current-candidate-restart", new_command, new_cwd),
        ]
        old_rows: list[str] | None = None
        old_history: list[str] | None = None
        upgraded_rows: list[str] | None = None
        upgraded_history: list[str] | None = None
        historical_session: tuple[str, str] | None = None
        # The same one-tool MCP fixture used by the existing strict JVM smoke.
        check_port_absent(18081)
        with ThreadingHTTPServer(("127.0.0.1", 18081), UpgradeUpstreamHandler) as upstream:
            daemon = Thread(target=upstream.serve_forever, daemon=True)
            daemon.start()
            try:
                with log.open("wb") as output:
                    for phase, command, cwd in commands:
                        check_port_absent(int(port))
                        output.write(f"\n=== {phase} ===\n".encode("ascii"))
                        output.flush()
                        # No protocol re-run: this gate uses TCP TLS management + MySQL only.
                        env = {k: v for k, v in os.environ.items() if k != "GH_TOKEN"}
                        env["CLEVER_HTTP3_ENABLED"] = "false"
                        env["CLEVER_HTTP3_PORT"] = "18443"
                        process = subprocess.Popen(command, cwd=cwd, env=env,
                                                   stdout=output, stderr=subprocess.STDOUT,
                                                   close_fds=True)
                        try:
                            wait_ready(process, client, base)
                            if phase == "previous-candidate":
                                post_json(client, base, "/tools", token, {
                                    "name": TOOL_NAME,
                                    "url": "http://127.0.0.1:18081/payload.json",
                                    "request_type": "GET", "visibility": "public",
                                    "input_schema": {"type": "object", "properties": {},
                                                     "additionalProperties": False},
                                }, 201)
                                post_json(client, base, "/gateways", token, {
                                    "name": GATEWAY_NAME,
                                    "url": "http://127.0.0.1:18081/mcp",
                                    "transport": "streamable-http", "auth_type": "open",
                                    "visibility": "public",
                                }, 200)
                                # Prove the fixture works on the old binary BEFORE upgrade.
                                verify_authorization_and_fixtures(client, base, token)
                                historical_session = seed_old_session(
                                    client, base,
                                    os.environ["CLEVER_BOOTSTRAP_ADMIN_USERNAME"],
                                    os.environ["CLEVER_BOOTSTRAP_ADMIN_PASSWORD"])
                                old_rows, old_history = snapshot(container, password)
                            else:
                                verify_authorization_and_fixtures(client, base, token)
                                if historical_session is None:
                                    raise UpgradeEvidenceError("No historical session was created")
                                check_session_active(
                                    client, base, historical_session[0], historical_session[1])
                                new_rows, new_history = snapshot(container, password)
                                if phase == "current-candidate":
                                    if new_rows != old_rows:
                                        raise UpgradeEvidenceError(
                                            "Gateway/Tool SQL identity changed across builds")
                                    require_migration_history_upgrade(old_history, new_history)
                                    require_v23_mrtr_upgrade(
                                        old_history, new_history, container, password)
                                    upgraded_rows, upgraded_history = new_rows, new_history
                                else:
                                    if new_rows != upgraded_rows or new_history != upgraded_history:
                                        raise UpgradeEvidenceError(
                                            "Restart changed persisted identities or migration history")
                                    revoke_upgraded_session(client, base, historical_session[0])
                            if process.poll() is not None:
                                raise UpgradeEvidenceError("Upgrade candidate exited before acceptance")
                        finally:
                            if process.poll() is None:
                                process.terminate()
                                try:
                                    process.wait(timeout=10)
                                except subprocess.TimeoutExpired:
                                    process.kill()
                                    process.wait(timeout=5)
            finally:
                upstream.shutdown()
                daemon.join(timeout=5)
    print(f"JVM cross-build MySQL upgrade PASS: previous={PREVIOUS_SHA}; "
          f"old_jar_sha256={PREVIOUS_JAR_SHA256}; new_jar_sha256={new_digest}; "
          "preserved Gateway/Tool identities, full module/legacy migration history, anonymous HTTP 401, "
          "authenticated Local/Federated MCP tool execution, historic JWT session "
          "continuity and revocation, and restart migration idempotence")
    return new_digest


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--launcher", type=Path)
    parser.add_argument("--mysql-container", required=True)
    parser.add_argument("--log", type=Path, required=True)
    args = parser.parse_args()
    try:
        upgrade(args.jar, args.log, args.mysql_container, args.launcher)
        return 0
    except (UpgradeEvidenceError, RestartEvidenceError, OSError, KeyError, ValueError,
            subprocess.SubprocessError, json.JSONDecodeError) as exc:
        print(f"JVM cross-build upgrade FAILED: {exc}", file=sys.stderr)
        # Never print prior-binary logs: release tokens could appear in traces.
        return 1


if __name__ == "__main__":
    sys.exit(main())

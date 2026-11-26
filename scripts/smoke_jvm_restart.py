#!/usr/bin/env python3
"""JVM RC-only restart acceptance against the previously exercised MySQL database.

The first strict smoke creates durable MCP Tools and a Gateway. Start the same
candidate without resetting MySQL, verify persisted management state and RBAC,
kill that verified JVM with SIGKILL, and restart the identical candidate to
prove recovery after abrupt process loss. This is release-only acceptance,
not a database rollback or a substitute for upgrade/downgrade validation.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import signal
from pathlib import Path
from jvm_driver_command import jvm_command
import socket
import ssl
import subprocess
import sys
import time
from urllib import error, parse, request

MAX_JSON_BYTES = 1024 * 1024
EXPECTED_PROTOCOL = "2026-07-28"
TOOL_NAMES = ("native_smoke_local", "openapi_smoke")
GATEWAY_NAME = "native_smoke_gateway"
EXPECTED_MYSQL_URL = (
    "jdbc:mysql://127.0.0.1:3306/clever_release_jvm"
    "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC"
)
EXPECTED_RESTORED_MYSQL_URL = (
    "jdbc:mysql://127.0.0.1:3306/clever_release_restore"
    "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC"
)


class RestartEvidenceError(ValueError):
    """Restart evidence was missing, ambiguous, or inconsistent."""


def unique_object(pairs: list[tuple[str, object]]) -> dict[str, object]:
    values: dict[str, object] = {}
    for key, value in pairs:
        if key in values:
            raise RestartEvidenceError(f"duplicate JSON field: {key}")
        values[key] = value
    return values


def reject_constant(value: str):
    raise RestartEvidenceError(f"non-JSON numeric constant: {value}")


def strict_json(raw: bytes):
    if not raw or len(raw) > MAX_JSON_BYTES:
        raise RestartEvidenceError("response body is empty or exceeds 1 MiB")
    try:
        return json.loads(raw.decode("utf-8"), object_pairs_hook=unique_object,
                          parse_constant=reject_constant)
    except (UnicodeError, json.JSONDecodeError) as exc:
        raise RestartEvidenceError("invalid JSON response") from exc


def require_names(raw: bytes, expected: tuple[str, ...], kind: str) -> None:
    items = strict_json(raw)
    if not isinstance(items, list):
        raise RestartEvidenceError(f"{kind}: expected a JSON array")
    names: set[str] = set()
    for item in items:
        if not isinstance(item, dict) or not isinstance(item.get("name"), str):
            raise RestartEvidenceError(f"{kind}: item without a string name")
        if item["name"] in names:
            raise RestartEvidenceError(f"{kind}: duplicated item name")
        names.add(item["name"])
    missing = set(expected) - names
    if missing:
        raise RestartEvidenceError(f"{kind}: persisted fixtures missing: {sorted(missing)}")


def http_response(opener, url: str, token: str | None = None) -> tuple[int, bytes]:
    headers = {"Accept": "application/json"}
    if token is not None:
        headers["Authorization"] = "Bearer " + token
    probe = request.Request(url, headers=headers)
    try:
        response = opener.open(probe, timeout=3)
    except error.HTTPError as exc:
        response = exc
    with response:
        status = response.status
        if response.geturl() != url:
            raise RestartEvidenceError("HTTP redirect changed the exact loopback destination")
        raw = response.read(MAX_JSON_BYTES + 1)
        if len(raw) > MAX_JSON_BYTES:
            raise RestartEvidenceError("HTTP response exceeded 1 MiB")
        if status == 200 and "application/json" not in response.headers.get("content-type", "").lower():
            raise RestartEvidenceError("expected application/json from management route")
    return status, raw


def validate_base_url(base_url: str, port: str) -> None:
    try:
        parsed = parse.urlsplit(base_url)
        parsed_port = parsed.port
    except ValueError as exc:
        raise RestartEvidenceError("invalid JVM restart base URL") from exc
    if (parsed.scheme != "https" or parsed.hostname != "127.0.0.1"
            or parsed_port != int(port) or parsed.username is not None
            or parsed.password is not None or parsed.path not in ("", "/")
            or parsed.query or parsed.fragment):
        raise RestartEvidenceError("JVM restart must verify exact HTTPS 127.0.0.1 listener")


def validate_release_mysql_url(db_url: str, *, restored: bool = False) -> None:
    expected = EXPECTED_RESTORED_MYSQL_URL if restored else EXPECTED_MYSQL_URL
    if db_url != expected:
        raise RestartEvidenceError("JVM restart must use the exact "
                                   + ("restored backup" if restored else "release smoke")
                                   + " MySQL URL")


def check_port_absent(port: int) -> None:
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=2):
            raise RestartEvidenceError("JVM restart TCP port is already occupied")
    except ConnectionRefusedError:
        pass


def wait_port_absent_after_crash(port: int, timeout: float = 5.0) -> None:
    """Wait only after confirmed SIGKILL; never accept a still-owned listener."""
    deadline = time.monotonic() + timeout
    while True:
        try:
            check_port_absent(port)
            return
        except RestartEvidenceError as exc:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise RestartEvidenceError(
                    "JVM restart TCP port remained occupied after SIGKILL") from exc
            time.sleep(min(0.05, remaining))


def validate_distribution_launcher(launcher: Path, jar: Path) -> tuple[Path, Path]:
    """Fail closed unless the unpacked JVM distribution carries the SAME JAR."""
    if (launcher.name != "clever" or launcher.parent.name != "bin"
            or launcher.is_symlink() or not launcher.is_file()
            or not (launcher.stat().st_mode & 0o111)):
        raise RestartEvidenceError("JVM restart requires a regular executable bin/clever")
    root = launcher.parent.parent
    metadata = root / "meta/runtime"
    packaged = root / "lib/clever-core.jar"
    if (metadata.is_symlink() or packaged.is_symlink()
            or not metadata.is_file() or metadata.read_text() != "jvm\n"
            or not packaged.is_file()):
        raise RestartEvidenceError("JVM restart distribution has invalid runtime metadata")
    if not jar.is_file() or jar.is_symlink():
        raise RestartEvidenceError("original JVM candidate JAR is unavailable")
    with packaged.open("rb") as source, jar.open("rb") as reference:
        if (hashlib.file_digest(source, "sha256").digest()
                != hashlib.file_digest(reference, "sha256").digest()):
            raise RestartEvidenceError("JVM distribution JAR differs from smoke-tested candidate")
    return launcher.resolve(), root.resolve()


def verify_persisted_state(process, client, base: str, token: str) -> None:
    deadline = time.monotonic() + 70
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RestartEvidenceError("JVM exited before recovery readiness")
        try:
            status, raw = http_response(client, base + "/health")
            data = strict_json(raw) if status == 200 else None
            if (status == 200 and isinstance(data, dict)
                    and data.get("status") == "UP"
                    and data.get("protocol") == EXPECTED_PROTOCOL):
                break
        except (error.URLError, TimeoutError, ConnectionError, OSError):
            pass
        time.sleep(0.5)
    else:
        raise RestartEvidenceError("restarted JVM never became healthy")

    status, _ = http_response(client, base + "/gateways")
    if status != 401:
        raise RestartEvidenceError("anonymous Gateway management access was not rejected")
    status, gateways = http_response(client, base + "/gateways?include_inactive=true", token)
    if status != 200:
        raise RestartEvidenceError(f"authenticated Gateway listing returned HTTP {status}")
    require_names(gateways, (GATEWAY_NAME,), "Gateway")
    status, tools = http_response(client, base + "/tools?include_inactive=true", token)
    if status != 200:
        raise RestartEvidenceError(f"authenticated Tool listing returned HTTP {status}")
    require_names(tools, TOOL_NAMES, "Tool")
    if process.poll() is not None:
        raise RestartEvidenceError("JVM exited after recovery probes")


def restart(jar: Path, log: Path, launcher: Path | None = None, *, restored: bool = False) -> None:
    if not jar.is_file() or jar.suffix != ".jar":
        raise RestartEvidenceError("JVM restart requires the previously tested packaged JAR")
    base = os.environ["CLEVER_SMOKE_BASE_URL"].rstrip("/")
    port = os.environ["CLEVER_PORT"]
    validate_base_url(base, port)
    if os.environ.get("CLEVER_DB_DIALECT") != "mysql":
        raise RestartEvidenceError("JVM restart must reuse the real MySQL database")
    validate_release_mysql_url(os.environ.get("CLEVER_DB_URL", ""), restored=restored)
    if os.environ.get("CLEVER_AUTH_REQUIRED") != "true":
        raise RestartEvidenceError("JVM restart must keep authorization enabled")
    token = os.environ.get("CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN", "")
    if not token:
        raise RestartEvidenceError("JVM restart requires the ephemeral management token")
    tls_cert = Path(os.environ["CLEVER_TLS_CERT"])
    tls_key = Path(os.environ["CLEVER_TLS_KEY"])
    if not tls_cert.is_file() or not tls_key.is_file():
        raise RestartEvidenceError("JVM restart requires the original TLS identity")
    client = request.build_opener(
        request.ProxyHandler({}),
        request.HTTPSHandler(context=ssl.create_default_context(cafile=str(tls_cert))),
    )
    if launcher is not None:
        command_launcher, run_cwd = validate_distribution_launcher(launcher, jar)
        command = [str(command_launcher), "run"]
    else:
        command = jvm_command(jar)
        run_cwd = Path(__file__).resolve().parents[1]
    log.parent.mkdir(parents=True, exist_ok=True)
    with log.open("wb") as output:
        phases = (("restored_backup_relaunch",) if restored
                  else ("restart_after_normal_shutdown", "restart_after_sigkill"))
        for phase in phases:
            # The forced crash must release the original listener; never accidentally
            # probe the old process, another deployment, or an unrelated local service.
            check_port_absent(int(port))
            output.write(f"\n=== {phase} ===\n".encode("ascii"))
            output.flush()
            process = subprocess.Popen(
                command, cwd=run_cwd, stdout=output, stderr=subprocess.STDOUT, close_fds=True,
            )
            try:
                verify_persisted_state(process, client, base, token)
                if phase == "restart_after_normal_shutdown":
                    # A clean first startup is not crash recovery evidence. Force the
                    # already-healthy process to exit abnormally, wait for SIGKILL,
                    # then launch the same package against the same persisted MySQL.
                    if process.poll() is not None:
                        raise RestartEvidenceError("JVM exited before forced-crash acceptance")
                    process.kill()
                    if process.wait(timeout=10) != -signal.SIGKILL:
                        raise RestartEvidenceError("JVM did not exit from expected SIGKILL")
                    wait_port_absent_after_crash(int(port))
                elif restored:
                    print("JVM restore accepted: identical candidate recovered from a "
                          "separate MySQL backup; persisted Gateway/Tools and anonymous 401 verified")
                else:
                    print("JVM RC accepted: identical candidate recovered after SIGKILL; "
                          "persisted MySQL Gateway/Tools and anonymous authorization fence intact")
            finally:
                if process.poll() is None:
                    process.terminate()
                    try:
                        process.wait(timeout=10)
                    except subprocess.TimeoutExpired:
                        process.kill()
                        process.wait(timeout=5)


def main() -> int:
    parser = argparse.ArgumentParser(description="JVM RC-only MySQL restart acceptance")
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--launcher", type=Path)
    parser.add_argument("--restored-database", action="store_true",
                        help="Only verify a separately restored disposable release DB")
    parser.add_argument("--log", type=Path, required=True)
    args = parser.parse_args()
    try:
        restart(args.jar, args.log, launcher=args.launcher, restored=args.restored_database)
    except (RestartEvidenceError, KeyError, OSError) as exc:
        print(f"JVM restart acceptance FAILED: {exc}", file=sys.stderr)
        if args.log.is_file():
            print(args.log.read_text(errors="replace")[-5000:], file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())

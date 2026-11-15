#!/usr/bin/env python3
"""Bounded, TLS-verified loopback MCP workload sample, NOT GA capacity proof.

Only use a synthetic Tool on an isolated JVM instance. The bearer token must
arrive in CLEVER_MCP_BENCH_TOKEN and is never included in JSON output.
"""
from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor, as_completed
import http.client
import json
import math
import os
import platform
import ssl
import sys
import time
from urllib.parse import urlsplit

from measure_jvm_health_load import percentile_ms

PROTOCOL = "2026-07-28"
MAX_RESPONSE = 1024 * 1024
MAX_REQUESTS = 1000
MAX_CONCURRENCY = 16


class McpLoadError(ValueError):
    pass


def validate_endpoint(raw: str, approved_host: str | None = None) -> tuple[str, int]:
    try:
        url = urlsplit(raw)
        port = url.port
    except ValueError as exc:
        raise McpLoadError("invalid endpoint URL") from exc
    loopback = ("localhost", "127.0.0.1", "::1")
    # Remote collection is *only* reachable through an explicitly approved
    # hostname supplied by the separate, bounded staging harness.
    host_allowed = url.hostname in loopback or (
        approved_host is not None and approved_host not in loopback
        and url.hostname == approved_host)
    if (url.scheme != "https" or not host_allowed
            or port is None or not 1 <= port <= 65535
            or url.username is not None or url.password is not None
            or url.path != "/mcp" or url.query or url.fragment):
        raise McpLoadError("only HTTPS MCP loopback or exactly approved staging host is allowed")
    return url.hostname, port


def request_payload(method: str, request_id: int, tool: str | None) -> bytes:
    if method not in ("tools/list", "tools/call"):
        raise McpLoadError("only tools/list or tools/call can be measured")
    if not isinstance(request_id, int) or request_id < 1:
        raise McpLoadError("request id must be positive")
    # Every request, including tools/list, must carry MCP 2026-07-28
    # protocol metadata. The server rejects an empty params object.
    params = {
        "_meta": {
            "io.modelcontextprotocol/protocolVersion": PROTOCOL,
            "io.modelcontextprotocol/clientCapabilities": {},
        },
    }
    if method == "tools/call":
        params.update({"name": tool, "arguments": {}})
    if method == "tools/call" and (not tool or len(tool) > 128
                                   or not all(c.isascii() and (c.isalnum() or c in "_-.")
                                               for c in tool)):
        raise McpLoadError("tool must be a safe synthetic Tool name (1..128 chars)")
    return json.dumps({"jsonrpc": "2.0", "id": request_id, "method": method,
                       "params": params}, separators=(",", ":")).encode("utf-8")


def validate_response(status: int, content_type: str, data: bytes,
                      request_id: int, method: str) -> bool:
    if status != 200 or len(data) > MAX_RESPONSE:
        return False
    if content_type.split(";", 1)[0].strip().lower() != "application/json":
        return False
    def unique_members(pairs):
        result = {}
        for key, value in pairs:
            if key in result:
                raise ValueError("duplicate JSON-RPC member")
            result[key] = value
        return result
    try:
        value = json.loads(data, object_pairs_hook=unique_members,
                           parse_constant=lambda _: (_ for _ in ()).throw(ValueError("non-JSON constant")))
    except (ValueError, UnicodeDecodeError):
        return False
    if (not isinstance(value, dict) or value.get("jsonrpc") != "2.0"
            or value.get("id") != request_id or "error" in value
            or not isinstance(value.get("result"), dict)):
        return False
    result = value["result"]
    if method == "tools/list":
        return isinstance(result.get("tools"), list)
    return result.get("isError") is not True and isinstance(result.get("content"), list)


def send_once(host: str, port: int, context: ssl.SSLContext, token: str,
              method: str, tool: str | None, request_id: int,
              timeout: float) -> tuple[int | None, float, str | None]:
    started = time.perf_counter()
    conn = None
    try:
        conn = http.client.HTTPSConnection(host, port, timeout=timeout, context=context)
        conn.request("POST", "/mcp", body=request_payload(method, request_id, tool),
                     headers={
                         "Authorization": "Bearer " + token,
                         "Content-Type": "application/json",
                         "Accept": "application/json, text/event-stream",
                         "MCP-Protocol-Version": PROTOCOL,
                         "MCP-Method": method,
                         **({"MCP-Name": tool} if method == "tools/call" else {}),
                         "Connection": "close",
                     })
        response = conn.getresponse()
        data = response.read(MAX_RESPONSE + 1)
        okay = validate_response(response.status, response.getheader("content-type", ""),
                                 data, request_id, method)
        return response.status, (time.perf_counter() - started) * 1000, (
            None if okay else "invalid_mcp_response")
    except (OSError, TimeoutError, ssl.SSLError, http.client.HTTPException):
        return None, (time.perf_counter() - started) * 1000, "transport_error"
    finally:
        if conn is not None:
            conn.close()


def measure(url: str, token: str, method: str, tool: str | None,
            requests: int, concurrency: int, timeout: float,
            ca_file: str | None, approved_host: str | None = None,
            include_samples: bool = False) -> dict:
    host, port = validate_endpoint(url, approved_host)
    request_payload(method, 1, tool)
    if (not isinstance(requests, int) or not 1 <= requests <= MAX_REQUESTS
            or not isinstance(concurrency, int)
            or not 1 <= concurrency <= min(MAX_CONCURRENCY, requests)
            or not math.isfinite(timeout) or not 0.2 <= timeout <= 10):
        raise McpLoadError("requests 1..1000, concurrency 1..16, timeout 0.2..10")
    if not token or any(c in token for c in "\r\n") or len(token) > 8192:
        raise McpLoadError("missing or invalid benchmark bearer token")
    context = ssl.create_default_context(cafile=ca_file)
    started = time.perf_counter()
    with ThreadPoolExecutor(max_workers=concurrency) as pool:
        tasks = {pool.submit(send_once, host, port, context, token, method, tool,
                             i + 1, timeout): i + 1 for i in range(requests)}
        completed = [(tasks[future], future.result()) for future in as_completed(tasks)]
    # Completion order is inherently nondeterministic. Retain request IDs so
    # auditors can reproduce statistics without leaking tokens or body data.
    results = [result for _, result in completed]
    elapsed = max(time.perf_counter() - started, 1e-9)
    latencies = [ms for _, ms, _ in results]
    statuses: dict[str, int] = {}
    errors = 0
    for status, _, reason in results:
        key = str(status) if status is not None else "transport"
        statuses[key] = statuses.get(key, 0) + 1
        if reason is not None:
            errors += 1
    report = {
        "kind": ("bounded_authenticated_staging_mcp_v1" if approved_host
                 else "bounded_authenticated_loopback_mcp_v1"),
        "endpoint": f"https://{host}:{port}/mcp",
        "method": method,
        "requests": requests,
        "concurrency": concurrency,
        "elapsed_seconds": round(elapsed, 3),
        "throughput_requests_per_second": round(requests / elapsed, 3),
        "latency_ms": {
            "p50": percentile_ms(latencies, 50),
            "p95": percentile_ms(latencies, 95),
            "p99": percentile_ms(latencies, 99),
            "max": round(max(latencies), 3),
        },
        "errors": errors,
        "error_rate": round(errors / requests, 6),
        "status_counts": dict(sorted(statuses.items())),
        "platform": platform.platform(),
        "python_version": platform.python_version(),
        "limitations": [
            "synthetic authenticated TLS MCP requests; not a multi-host stress/soak",
            "single client machine; no resource profile or certified GA SLA",
            "failure samples included in latency; check errors separately",
        ],
    }
    if include_samples:
        report["samples"] = [
            {"request_id": request_id,
             "status": status,
             "latency_ms": round(latency, 3),
             "error_kind": reason}
            for request_id, (status, latency, reason) in sorted(completed)
        ]
    return report


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--url", required=True)
    p.add_argument("--method", required=True, choices=("tools/list", "tools/call"))
    p.add_argument("--tool", help="existing harmless synthetic Tool name for tools/call")
    p.add_argument("--requests", type=int, default=100)
    p.add_argument("--concurrency", type=int, default=4)
    p.add_argument("--timeout", type=float, default=3.0)
    p.add_argument("--ca-file", help="CA cert for local HTTPS; verification never disabled")
    p.add_argument("--include-samples", action="store_true",
                   help="include bounded per-request latency/status samples without token or body")
    a = p.parse_args()
    try:
        token = os.environ.get("CLEVER_MCP_BENCH_TOKEN", "")
        result = measure(a.url, token, a.method, a.tool,
                         a.requests, a.concurrency, a.timeout, a.ca_file,
                         include_samples=a.include_samples)
        print(json.dumps(result, sort_keys=True, separators=(",", ":")))
        return 0 if result["errors"] == 0 else 2
    except (McpLoadError, ValueError, OSError) as exc:
        print("MCP load evidence rejected: " + type(exc).__name__, file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())

#!/usr/bin/env python3
"""Open-arrival-rate MCP soak for an isolated test gateway.

The bearer token is read only from CLEVER_MCP_BENCH_TOKEN. Output contains
request counts, status/error classes and latencies, never request bodies or
credentials. The endpoint must be loopback (for example an SSH tunnel to a
Kubernetes ClusterIP) or explicitly approved with --approved-host.
"""
from __future__ import annotations

import argparse
import asyncio
from collections import Counter
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
import json
import math
import os
from pathlib import Path
import sys
import time
from urllib.parse import urlsplit

import httpx

PROTOCOL = "2026-07-28"
MAX_RESPONSE_BYTES = 1024 * 1024
LOOPBACK = {"localhost", "127.0.0.1", "::1"}


class SoakError(ValueError):
    pass


@dataclass
class Window:
    scheduled: int = 0
    submitted: int = 0
    dropped_inflight_cap: int = 0
    scheduler_late: int = 0
    scheduler_lag_ms: list[float] = field(default_factory=list)
    completed: int = 0
    valid: int = 0
    errors: Counter[str] = field(default_factory=Counter)
    statuses: Counter[str] = field(default_factory=Counter)
    latencies_ms: list[float] = field(default_factory=list)


def validate_url(raw: str, approved_host: str | None) -> str:
    try:
        parsed = urlsplit(raw)
        port = parsed.port
    except ValueError as exc:
        raise SoakError("invalid endpoint URL") from exc
    host = parsed.hostname
    if (parsed.scheme != "http" or host is None or port is None or not 1 <= port <= 65535
            or parsed.username is not None or parsed.password is not None
            or parsed.path != "/mcp" or parsed.query or parsed.fragment
            or (host not in LOOPBACK and host != approved_host)):
        raise SoakError("endpoint must be MCP loopback or exactly the explicitly approved host")
    return raw


def payload(method: str, request_id: int, tool: str) -> dict:
    params = {
        "_meta": {
            "io.modelcontextprotocol/protocolVersion": PROTOCOL,
            "io.modelcontextprotocol/clientInfo": {"name": "clever-ha-soak", "version": "1"},
            "io.modelcontextprotocol/clientCapabilities": {},
        },
    }
    if method == "tools/call":
        params.update({"name": tool, "arguments": {}})
    return {"jsonrpc": "2.0", "id": request_id, "method": method, "params": params}


def response_is_valid(status: int, content_type: str, body: bytes, request_id: int, method: str, tool: str) -> bool:
    if status != 200 or len(body) > MAX_RESPONSE_BYTES:
        return False
    if content_type.split(";", 1)[0].strip().lower() != "application/json":
        return False
    try:
        value = json.loads(body.decode("utf-8", errors="strict"))
    except (ValueError, UnicodeDecodeError):
        return False
    if (not isinstance(value, dict) or value.get("jsonrpc") != "2.0" or value.get("id") != request_id
            or "error" in value or not isinstance(value.get("result"), dict)):
        return False
    result = value["result"]
    if result.get("resultType") != "complete":
        return False
    if method == "tools/list":
        tools = result.get("tools")
        return isinstance(tools, list) and any(isinstance(entry, dict) and entry.get("name") == tool for entry in tools)
    content = result.get("content")
    return (result.get("isError") is not True and isinstance(content, list)
            and any(isinstance(entry, dict) and entry.get("type") == "text" and entry.get("text") == "ok"
                    for entry in content))


def percentile(values: list[float], percentile_value: float) -> float | None:
    if not 0 < percentile_value <= 100:
        raise SoakError("nearest-rank percentile must be in (0, 100]")
    if not values:
        return None
    ordered = sorted(values)
    index = max(0, math.ceil(percentile_value * len(ordered) / 100) - 1)
    return round(ordered[index], 3)


async def request_once(
    client: httpx.AsyncClient,
    url: str,
    token: str,
    method: str,
    tool: str,
    request_id: int,
    window: Window,
    timeout_seconds: float,
) -> None:
    started = time.perf_counter()
    error_kind = None
    status = None

    async def receive(headers: dict) -> str | None:
        nonlocal status
        body = bytearray()
        async with client.stream(
            "POST", url, headers=headers, json=payload(method, request_id, tool), timeout=timeout_seconds
        ) as response:
            status = response.status_code
            async for chunk in response.aiter_bytes():
                if len(body) > MAX_RESPONSE_BYTES - len(chunk):
                    return "oversized_response"
                body.extend(chunk)
            if not response_is_valid(
                status, response.headers.get("content-type", ""), bytes(body), request_id, method, tool
            ):
                return "invalid_mcp_response" if status == 200 else "http_status"
        return None

    try:
        headers = {
            "Authorization": "Bearer " + token,
            "Content-Type": "application/json",
            "Accept": "application/json, text/event-stream",
            "MCP-Protocol-Version": PROTOCOL,
            "MCP-Method": method,
        }
        if method == "tools/call":
            headers["MCP-Name"] = tool
        error_kind = await asyncio.wait_for(receive(headers), timeout_seconds)
    except (asyncio.TimeoutError, httpx.TimeoutException):
        error_kind = "timeout"
    except httpx.HTTPError:
        error_kind = "transport_error"
    except Exception as exc:
        # Keep one malformed client/runtime event from becoming an unobserved task exception.
        # Record only its class; exception text may contain endpoint or request details.
        error_kind = "client_error_" + type(exc).__name__
    finished = time.perf_counter()
    window.completed += 1
    window.statuses[str(status) if status is not None else "transport"] += 1
    window.latencies_ms.append((finished - started) * 1000)
    if error_kind is None:
        window.valid += 1
    else:
        window.errors[error_kind] += 1


async def generate(
    client: httpx.AsyncClient,
    url: str,
    token: str,
    method: str,
    tool: str,
    qps: float,
    duration: float,
    start: float,
    windows: list[Window],
    max_inflight: int,
    timeout_seconds: float,
) -> None:
    active: set[asyncio.Task] = set()
    request_id = 0
    loop = asyncio.get_running_loop()
    total_requests = math.ceil(qps * duration)
    for request_id in range(1, total_requests + 1):
        offset = (request_id - 1) / qps
        due = start + offset
        delay = due - loop.time()
        if delay > 0:
            await asyncio.sleep(delay)
        window_index = min(int(offset // 60), len(windows) - 1)
        window = windows[window_index]
        window.scheduled += 1
        # Never discard a scheduled request. If the bounded in-flight set is
        # full, wait for a completion and submit this slot late; the resulting
        # scheduler lag makes an overloaded generator visible in the report.
        if len(active) >= max_inflight:
            await asyncio.wait(active, return_when=asyncio.FIRST_COMPLETED)
        active.difference_update({task for task in active if task.done()})
        lag_ms = max(0.0, (loop.time() - due) * 1000)
        window.scheduler_lag_ms.append(lag_ms)
        if lag_ms > 5:
            window.scheduler_late += 1
        window.submitted += 1
        task = asyncio.create_task(request_once(
            client, url, token, method, tool, request_id, window, timeout_seconds))
        active.add(task)
        task.add_done_callback(active.discard)
    if active:
        await asyncio.gather(*active, return_exceptions=True)


def window_record(method: str, index: int, window: Window, duration: float, start_utc: datetime) -> dict:
    seconds = max(0.001, min(60.0, duration - index * 60.0))
    return {
        "kind": "mcp_fixed_arrival_rate_window_v1",
        "method": method,
        "window": index,
        "window_start_utc": (start_utc + timedelta(seconds=index * 60)).isoformat(),
        "window_duration_seconds": round(seconds, 3),
        "target_qps": window.scheduled / seconds,
        "scheduled": window.scheduled,
        "submitted": window.submitted,
        "dropped_inflight_cap": window.dropped_inflight_cap,
        "scheduler_late_over_5ms": window.scheduler_late,
        "scheduler_lag_ms_p95": percentile(window.scheduler_lag_ms, 95),
        "completed": window.completed,
        "valid": window.valid,
        "errors": dict(sorted(window.errors.items())),
        "status_counts": dict(sorted(window.statuses.items())),
        "successful_qps": round(window.valid / seconds, 3),
        "latency_ms": {
            "average": round(math.fsum(window.latencies_ms) / len(window.latencies_ms), 3)
            if window.latencies_ms else None,
            "p50": percentile(window.latencies_ms, 50),
            "p95": percentile(window.latencies_ms, 95),
            "p99": percentile(window.latencies_ms, 99),
            "p999": percentile(window.latencies_ms, 99.9),
            "max": round(max(window.latencies_ms), 3) if window.latencies_ms else None,
        },
    }


async def run(args: argparse.Namespace, token: str) -> int:
    url = validate_url(args.url, args.approved_host)
    if not token or any(char in token for char in "\r\n") or len(token) > 8192:
        raise SoakError("missing or invalid benchmark bearer token")
    if (not math.isfinite(args.duration_seconds) or not 60 <= args.duration_seconds <= 86400
            or not math.isfinite(args.list_qps) or not math.isfinite(args.call_qps)
            or not 1 <= args.list_qps <= 10000 or not 1 <= args.call_qps <= 10000
            or not 100 <= args.max_inflight_per_method <= 50000
            or not 0.2 <= args.timeout_seconds <= 60):
        raise SoakError("duration 60..86400s, each QPS 1..10000, in-flight 100..50000, timeout 0.2..60s")

    total_windows = math.ceil(args.duration_seconds / 60)
    list_windows = [Window() for _ in range(total_windows)]
    call_windows = [Window() for _ in range(total_windows)]
    limits = httpx.Limits(max_connections=args.max_inflight_per_method * 2,
                          max_keepalive_connections=min(512, args.max_inflight_per_method * 2))
    timeout = httpx.Timeout(args.timeout_seconds, connect=min(5.0, args.timeout_seconds))
    output = Path(args.output) if args.output else None
    handle = output.open("w", encoding="utf-8") if output else None
    exit_code = 0

    def emit(line: str) -> None:
        print(line, flush=True)
        if handle:
            handle.write(line + "\n")
            handle.flush()

    async with httpx.AsyncClient(http1=True, http2=False, limits=limits, timeout=timeout, trust_env=False) as client:
        start_utc = datetime.now(timezone.utc) + timedelta(seconds=3)
        start = asyncio.get_running_loop().time() + 3.0
        emit(json.dumps({
            "kind": "mcp_fixed_arrival_rate_start_v1",
            "url": url,
            "target_qps": {"tools/list": args.list_qps, "tools/call": args.call_qps},
            "duration_seconds": args.duration_seconds,
            "tool": args.tool,
            "measurement_start_utc": start_utc.isoformat(),
        }, separators=(",", ":")))
        runs = [
            asyncio.create_task(generate(client, url, token, "tools/list", args.tool,
                                         args.list_qps, args.duration_seconds, start, list_windows,
                                         args.max_inflight_per_method, args.timeout_seconds)),
            asyncio.create_task(generate(client, url, token, "tools/call", args.tool,
                                         args.call_qps, args.duration_seconds, start, call_windows,
                                         args.max_inflight_per_method, args.timeout_seconds)),
        ]
        async def report_windows() -> None:
            nonlocal exit_code
            loop = asyncio.get_running_loop()
            for index in range(total_windows):
                # Let requests from this minute reach their bounded timeout before freezing the interval row.
                due = start + min(args.duration_seconds, (index + 1) * 60) + args.timeout_seconds
                await asyncio.sleep(max(0.0, due - loop.time()))
                for method, windows in (("tools/list", list_windows), ("tools/call", call_windows)):
                    record = window_record(method, index, windows[index], args.duration_seconds, start_utc)
                    qps = args.list_qps if method == "tools/list" else args.call_qps
                    record["target_qps"] = qps
                    expected = math.ceil(qps * min(args.duration_seconds, (index + 1) * 60)) - math.ceil(qps * index * 60)
                    record["expected"] = expected
                    if not (record["scheduled"] == record["submitted"] == record["completed"] == expected):
                        record["errors"]["incomplete_window"] = 1
                    line = json.dumps(record, sort_keys=True, separators=(",", ":"))
                    emit(line)
                    if (record["dropped_inflight_cap"] or record["scheduler_late_over_5ms"]
                            or record["submitted"] < record["scheduled"] or record["errors"]):
                        exit_code = 2

        await asyncio.gather(*runs, report_windows())
    if handle:
        handle.close()
    return exit_code


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", required=True, help="loopback MCP URL forwarded to an isolated test service")
    parser.add_argument("--approved-host", help="explicitly approve one non-loopback test host")
    parser.add_argument("--duration-seconds", type=float, default=3600)
    parser.add_argument("--list-qps", type=float, default=2000)
    parser.add_argument("--call-qps", type=float, default=2000)
    parser.add_argument("--tool", default="immediate")
    parser.add_argument("--max-inflight-per-method", type=int, default=25000)
    parser.add_argument("--timeout-seconds", type=float, default=10)
    parser.add_argument("--output", help="JSONL interval report path; contains no credentials or bodies")
    args = parser.parse_args()
    try:
        return asyncio.run(run(args, os.environ.get("CLEVER_MCP_BENCH_TOKEN", "")))
    except (SoakError, OSError) as exc:
        print("MCP soak rejected: " + type(exc).__name__, file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())

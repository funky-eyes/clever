#!/usr/bin/env python3
"""Bounded loopback-only JVM /health HTTP latency evidence (not GA certification).

This intentionally does NOT run in routine CI or exercise MCP/SQL/HA semantics.
Collect the candidate SHA, platform, runner capacity and external soak results
separately before using measurements for a release decision.
"""
from __future__ import annotations

import argparse
import concurrent.futures
import http.client
import json
import math
import platform
import ssl
import sys
import time
from urllib.parse import urlsplit


class LoadEvidenceError(ValueError):
    """Invalid measurement scope, transport or selected release threshold."""


def validate_target(raw: str) -> tuple[str, str, int]:
    try:
        url = urlsplit(raw)
        hostname = url.hostname
        port = url.port
    except ValueError as exc:
        raise LoadEvidenceError("invalid target URL") from exc
    if (url.scheme not in ("http", "https")
            or hostname not in ("127.0.0.1", "::1", "localhost")
            or not port or not 1 <= port <= 65535
            or url.username is not None or url.password is not None
            or url.path != "/health" or url.query or url.fragment):
        raise LoadEvidenceError(
            "target must be explicit http(s)://localhost:<port>/health "
            "(127.0.0.1 and [::1] allowed); no credentials, query, redirect or proxy")
    return url.scheme, hostname, port


def percentile_ms(values: list[float], percent: int) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    index = max(0, math.ceil(percent / 100 * len(ordered)) - 1)
    return round(ordered[index], 3)


def request_once(scheme: str, hostname: str, port: int, timeout: float,
                 tls_context: ssl.SSLContext | None) -> tuple[int | None, float, str | None]:
    start = time.perf_counter()
    conn: http.client.HTTPConnection | None = None
    try:
        if scheme == "https":
            conn = http.client.HTTPSConnection(
                hostname, port, timeout=timeout, context=tls_context)
        else:
            conn = http.client.HTTPConnection(hostname, port, timeout=timeout)
        conn.request("GET", "/health", headers={
            "Accept": "application/json", "Connection": "close"})
        resp = conn.getresponse()
        # Bound consumed response bytes; never print body or potentially sensitive logs.
        resp.read(16384)
        elapsed = (time.perf_counter() - start) * 1000
        return resp.status, elapsed, None
    except (OSError, TimeoutError, ssl.SSLError, http.client.HTTPException) as exc:
        elapsed = (time.perf_counter() - start) * 1000
        # Do not expose exception text: it may contain system/network details.
        return None, elapsed, type(exc).__name__
    finally:
        if conn is not None:
            conn.close()


def measure(raw: str, *, total: int, concurrency: int, timeout: float,
            ca_file: str | None = None) -> dict:
    scheme, hostname, port = validate_target(raw)
    if not isinstance(total, int) or not 1 <= total <= 2000:
        raise LoadEvidenceError("total requests must be between 1 and 2000")
    if not isinstance(concurrency, int) or not 1 <= concurrency <= min(32, total):
        raise LoadEvidenceError("concurrency must be 1..32 and not exceed request count")
    if not math.isfinite(timeout) or not 0.2 <= timeout <= 10.0:
        raise LoadEvidenceError("per-request timeout must be 0.2..10.0 seconds")
    if ca_file and scheme != "https":
        raise LoadEvidenceError("custom CA requires HTTPS")
    context = ssl.create_default_context(cafile=ca_file) if scheme == "https" else None
    samples: list[tuple[int | None, float, str | None]] = []
    started = time.perf_counter()
    with concurrent.futures.ThreadPoolExecutor(max_workers=concurrency) as pool:
        futures = [pool.submit(request_once, scheme, hostname, port, timeout, context)
                   for _ in range(total)]
        for future in concurrent.futures.as_completed(futures):
            samples.append(future.result())
    elapsed = max(time.perf_counter() - started, 1e-9)
    latencies = [value for _, value, _ in samples]
    counts: dict[str, int] = {}
    for status, _, err in samples:
        code = str(status) if status is not None else ("transport:" + (err or "unknown"))
        counts[code] = counts.get(code, 0) + 1
    errors = sum(1 for status, _, err in samples if err is not None or status != 200)
    return {
        "kind": "bounded_loopback_health_probe_v1",
        "endpoint": f"{scheme}://{hostname}:{port}/health",
        "requests": total,
        "concurrency": concurrency,
        "timeout_seconds": timeout,
        "elapsed_seconds": round(elapsed, 3),
        "throughput_requests_per_second": round(total / elapsed, 3),
        "latency_ms": {
            "p50": percentile_ms(latencies, 50),
            "p95": percentile_ms(latencies, 95),
            "p99": percentile_ms(latencies, 99),
            "max": round(max(latencies), 3),
        },
        "status_counts": dict(sorted(counts.items())),
        "errors": errors,
        "error_rate": round(errors / total, 6),
        "platform": platform.platform(),
        "python_version": platform.python_version(),
        "scope_limitations": [
            "loopback health path only; not MCP execution or database throughput",
            "single client machine; no multi-node HA, sustained soak or resource profile",
            "no GA pass/fail thresholds unless supplied by release owner",
        ],
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", required=True, help="http(s) loopback /health URL with port")
    parser.add_argument("--requests", type=int, default=100)
    parser.add_argument("--concurrency", type=int, default=4)
    parser.add_argument("--timeout", type=float, default=3.0)
    parser.add_argument("--ca-file", help="trusted HTTPS CA file; TLS verification remains enabled")
    parser.add_argument("--max-error-rate", type=float, default=None,
                        help="optional operator-selected maximum fraction of failures 0..1")
    parser.add_argument("--max-p99-ms", type=float, default=None,
                        help="optional operator-selected maximum p99 milliseconds")
    args = parser.parse_args(argv)
    try:
        if args.max_error_rate is not None and (
                not math.isfinite(args.max_error_rate)
                or not 0 <= args.max_error_rate <= 1):
            raise LoadEvidenceError("max-error-rate must be 0..1")
        if args.max_p99_ms is not None and (
                not math.isfinite(args.max_p99_ms) or args.max_p99_ms <= 0):
            raise LoadEvidenceError("max-p99-ms must be finite and positive")
        result = measure(args.url, total=args.requests,
                         concurrency=args.concurrency, timeout=args.timeout,
                         ca_file=args.ca_file)
        thresholds = {}
        if args.max_error_rate is not None:
            thresholds["max_error_rate"] = args.max_error_rate
        if args.max_p99_ms is not None:
            thresholds["max_p99_ms"] = args.max_p99_ms
        result["thresholds"] = thresholds
        result["thresholds_met"] = (
            (args.max_error_rate is None or result["error_rate"] <= args.max_error_rate)
            and (args.max_p99_ms is None
                 or result["latency_ms"]["p99"] <= args.max_p99_ms))
        print(json.dumps(result, sort_keys=True, separators=(",", ":")))
        return 0 if result["thresholds_met"] else 2
    except (LoadEvidenceError, OSError, ValueError) as exc:
        print(f"health load evidence rejected: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())

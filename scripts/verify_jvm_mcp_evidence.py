#!/usr/bin/env python3
"""Offline consistency audit of bounded two-host MCP samples (NOT GA sign-off).

Requires opt-in --include-samples output. Does not contact hosts, read secrets,
evaluate infrastructure topology, approve SLOs or claim HA/soak acceptance.
"""
from __future__ import annotations

import argparse
from collections import Counter
import json
import math
from pathlib import Path
import sys
from urllib.parse import urlsplit

MAX_FILE_BYTES = 2 * 1024 * 1024
MAX_SAMPLES = 1000


class EvidenceError(ValueError):
    pass


def require(condition: bool, message: str) -> None:
    if not condition:
        raise EvidenceError(message)


def strict_object(pairs: list[tuple[str, object]]) -> dict:
    result = {}
    for name, value in pairs:
        if name in result:
            raise EvidenceError("duplicate JSON member")
        result[name] = value
    return result


def reject_constant(_value: str):
    raise EvidenceError("non-finite JSON constant")


def finite_number(value: object, *, nonnegative: bool = False) -> float:
    require(type(value) in (int, float) and math.isfinite(value), "invalid numeric metric")
    number = float(value)
    if nonnegative:
        require(number >= 0, "negative numeric metric")
    return number


def nearest_rank(samples: list[float], percentile: int) -> float:
    ordered = sorted(samples)
    return round(ordered[max(0, math.ceil(percentile / 100 * len(ordered)) - 1)], 3)


def close(actual: object, expected: float, field: str, tolerance: float = 0.001) -> None:
    number = finite_number(actual, nonnegative=True)
    require(abs(number - expected) <= tolerance + 1e-9, "inconsistent " + field)


def audit_host(host: object, count: int, method: str) -> str:
    require(isinstance(host, dict), "host report must be an object")
    require(host.get("kind") == "bounded_authenticated_staging_mcp_v1",
            "unexpected host evidence kind")
    require(host.get("method") == method, "host method mismatch")
    require(type(host.get("requests")) is int and host["requests"] == count,
            "host request count mismatch")
    endpoint = host.get("endpoint")
    require(isinstance(endpoint, str) and len(endpoint) < 1024,
            "invalid endpoint label")
    try:
        parsed = urlsplit(endpoint)
        hostname = parsed.hostname
        port = parsed.port
    except ValueError as exc:
        raise EvidenceError("invalid endpoint label") from exc
    require(parsed.scheme == "https" and hostname is not None
            and hostname not in ("localhost", "127.0.0.1", "::1")
            and port is not None and parsed.path == "/mcp"
            and not parsed.username and not parsed.password
            and not parsed.query and not parsed.fragment,
            "invalid endpoint label")
    samples = host.get("samples")
    require(isinstance(samples, list) and len(samples) == count,
            "missing or incomplete per-request samples")
    ids = set()
    latencies: list[float] = []
    counts = Counter()
    errors = 0
    for sample in samples:
        require(isinstance(sample, dict) and set(sample) ==
                {"request_id", "status", "latency_ms", "error_kind"},
                "invalid or unexpected sample fields")
        request_id = sample["request_id"]
        require(type(request_id) is int and 1 <= request_id <= count and request_id not in ids,
                "duplicate or invalid request id")
        ids.add(request_id)
        latency = finite_number(sample["latency_ms"], nonnegative=True)
        latencies.append(latency)
        status = sample["status"]
        reason = sample["error_kind"]
        if status is None:
            require(reason == "transport_error", "transport sample has invalid error kind")
            counts["transport"] += 1
        else:
            require(type(status) is int and 100 <= status <= 599,
                    "invalid HTTP status")
            require(reason in (None, "invalid_mcp_response"), "invalid response error kind")
            # A 200 response may still have invalid MCP JSON/Content-Type.
            # A successful MCP result, however, must have HTTP 200.
            require(reason is not None or status == 200,
                    "non-200 HTTP response cannot be an MCP success")
            counts[str(status)] += 1
        if reason is not None:
            errors += 1
    require(ids == set(range(1, count + 1)), "missing request IDs")
    require(type(host.get("errors")) is int and host["errors"] == errors,
            "error count mismatch")
    close(host.get("error_rate"), round(errors / count, 6), "error_rate", 0.000001)
    require(host.get("status_counts") == dict(counts), "status counts mismatch")
    metrics = host.get("latency_ms")
    require(isinstance(metrics, dict), "missing latency summary")
    for p in (50, 95, 99):
        close(metrics.get("p" + str(p)), nearest_rank(latencies, p), "p" + str(p))
    close(metrics.get("max"), round(max(latencies), 3), "max")
    return endpoint


def audit_report(report: object) -> dict:
    require(isinstance(report, dict), "root must be a JSON object")
    require(report.get("kind") == "bounded_two_host_mcp_staging_evidence_v1",
            "unexpected report kind")
    require(report.get("approval") == "operator-explicit-isolated-staging",
            "missing operator approval marker")
    method = report.get("method")
    require(method in ("tools/list", "tools/call"), "invalid method")
    count = report.get("requests_per_host")
    require(type(count) is int and 1 <= count <= MAX_SAMPLES,
            "unbounded requests per host")
    concurrency = report.get("concurrency_per_host")
    require(type(concurrency) is int and 1 <= concurrency <= min(16, count),
            "invalid reported concurrency")
    hosts = report.get("hosts")
    require(isinstance(hosts, list) and len(hosts) == 2, "exactly two hosts required")
    endpoints = [audit_host(host, count, method) for host in hosts]
    require(urlsplit(endpoints[0]).hostname != urlsplit(endpoints[1]).hostname,
            "duplicate staging hostname")
    error_total = sum(host["errors"] for host in hosts)
    require(type(report.get("total_errors")) is int and report["total_errors"] == error_total,
            "two-host error total mismatch")
    return {"host_count": 2, "samples_checked": 2 * count, "errors": error_total,
            "consistent": True, "ga_approved": False}


def load_report(filename: str) -> dict:
    path = Path(filename)
    size = path.stat().st_size
    require(0 < size <= MAX_FILE_BYTES, "missing or oversized evidence file")
    with path.open("r", encoding="utf-8") as handle:
        data = json.load(handle, object_pairs_hook=strict_object,
                         parse_constant=reject_constant)
    return audit_report(data)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--report", required=True, help="private bounded two-host JSON evidence")
    args = parser.parse_args(argv)
    try:
        print(json.dumps(load_report(args.report), sort_keys=True))
        return 0
    except (EvidenceError, ValueError, OSError, UnicodeError, RecursionError) as exc:
        # Never print untrusted report fields, path, exception or credential values.
        print("MCP evidence rejected: " + type(exc).__name__, file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())

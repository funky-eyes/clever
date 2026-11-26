#!/usr/bin/env python3
"""Explicitly approved, bounded two-host MCP staging evidence. NOT GA acceptance.

This helper runs two independent authenticated synthetic MCP request cohorts in
parallel. It does NOT kill JVMs, change SQL connections, create credentials,
run a long soak or assert production capacity. No network call occurs unless
the operator confirms isolated staging and pins both hostnames exactly.
"""
from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor
import json
import os
import sys

from measure_jvm_mcp_load import McpLoadError, measure, validate_endpoint

MAX_REQUESTS_PER_HOST = 1000
MAX_CONCURRENCY_PER_HOST = 16


def validate_plan(url_a: str, url_b: str, host_a: str, host_b: str,
                  approved: bool, requests: int, concurrency: int) -> None:
    if not approved:
        raise McpLoadError("explicit isolated-staging approval is required")
    if not host_a or not host_b or host_a != host_a.strip() or host_b != host_b.strip():
        raise McpLoadError("both exact approved hostnames are required")
    if host_a.lower() in ("localhost", "127.0.0.1", "::1") or host_b.lower() in (
            "localhost", "127.0.0.1", "::1"):
        raise McpLoadError("two-host acceptance must use independent non-loopback hosts")
    actual_a, _ = validate_endpoint(url_a, approved_host=host_a)
    actual_b, _ = validate_endpoint(url_b, approved_host=host_b)
    # The single-host API still permits loopback for backwards compatibility.
    # The dual-host harness must require that the URL actually names each
    # non-loopback approved host, not a local alias accidentally accepted by it.
    if actual_a != host_a or actual_b != host_b:
        raise McpLoadError("each endpoint must exactly match its approved remote host")
    if actual_a == actual_b or url_a == url_b:
        raise McpLoadError("two distinct approved staging hosts are required")
    if (not 1 <= requests <= MAX_REQUESTS_PER_HOST or
            not 1 <= concurrency <= min(MAX_CONCURRENCY_PER_HOST, requests)):
        raise McpLoadError("requests 1..1000 and concurrency 1..16 per host")


def sample_pair(url_a: str, url_b: str, host_a: str, host_b: str, *,
                approved: bool, token: str, method: str, tool: str | None,
                requests: int, concurrency: int, timeout: float,
                ca_file: str | None, include_samples: bool = False) -> dict:
    validate_plan(url_a, url_b, host_a, host_b, approved, requests, concurrency)
    if not token or len(token) > 8192 or "\r" in token or "\n" in token:
        raise McpLoadError("invalid or missing synthetic credential")
    # Existing bounded probe validates the request method, tool and timeout;
    # use exactly the same TLS certificate verification for both processes.
    with ThreadPoolExecutor(max_workers=2) as executor:
        one = executor.submit(measure, url_a, token, method, tool,
                              requests, concurrency, timeout, ca_file,
                              approved_host=host_a, include_samples=include_samples)
        two = executor.submit(measure, url_b, token, method, tool,
                              requests, concurrency, timeout, ca_file,
                              approved_host=host_b, include_samples=include_samples)
        report_a = one.result()
        report_b = two.result()
    return {
        "kind": "bounded_two_host_mcp_staging_evidence_v1",
        "approval": "operator-explicit-isolated-staging",
        "method": method,
        "requests_per_host": requests,
        "concurrency_per_host": concurrency,
        "hosts": [report_a, report_b],
        "total_errors": report_a["errors"] + report_b["errors"],
        "limitations": [
            "two separately addressed staging JVMs, not proof of independent physical hosts",
            "one load generator; no connection reuse; HTTP/1.1 TLS client",
            "no SQL outage, replica SIGKILL, recovery measurement, resource samples or soak",
            "requires independent GA review with predetermined SLO and topology evidence",
        ],
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url-a", required=True)
    parser.add_argument("--url-b", required=True)
    parser.add_argument("--approved-host-a", required=True)
    parser.add_argument("--approved-host-b", required=True)
    parser.add_argument("--ack-isolated-staging", action="store_true")
    parser.add_argument("--method", required=True, choices=("tools/list", "tools/call"))
    parser.add_argument("--tool", help="existing, harmless, synthetic tool for tools/call")
    parser.add_argument("--requests", type=int, default=100)
    parser.add_argument("--concurrency", type=int, default=4)
    parser.add_argument("--timeout", type=float, default=3.0)
    parser.add_argument("--ca-file", help="CA certificate; TLS verification cannot be disabled")
    parser.add_argument("--include-samples", action="store_true",
                        help="include up to 1000 redacted latency/status records per host")
    args = parser.parse_args(argv)
    try:
        result = sample_pair(
            args.url_a, args.url_b, args.approved_host_a, args.approved_host_b,
            approved=args.ack_isolated_staging,
            token=os.environ.get("CLEVER_MCP_BENCH_TOKEN", ""),
            method=args.method, tool=args.tool, requests=args.requests,
            concurrency=args.concurrency, timeout=args.timeout, ca_file=args.ca_file,
            include_samples=args.include_samples)
        print(json.dumps(result, sort_keys=True, separators=(",", ":")))
        return 0 if result["total_errors"] == 0 else 2
    except (McpLoadError, ValueError, OSError) as exc:
        # Avoid echoing a target, token, network error or URL into logs.
        print("two-host staging evidence rejected: " + type(exc).__name__,
              file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())

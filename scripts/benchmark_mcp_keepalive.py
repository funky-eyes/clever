#!/usr/bin/env python3
"""Bounded authenticated loopback MCP diagnostic, not a capacity or GA benchmark.

Use only an isolated instance and a synthetic no-side-effect tool. The token is
read from CLEVER_MCP_BENCH_TOKEN and is never written to the result.
"""
from __future__ import annotations

import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
import http.client
import json
import math
import os
import platform
from pathlib import Path
import shutil
import ssl
import statistics
import subprocess
import threading
import time

from measure_jvm_mcp_load import MAX_RESPONSE, PROTOCOL, request_payload, validate_endpoint, validate_response


def percentile(values: list[float], fraction: float) -> float | None:
    if not values:
        return None
    return round(values[max(0, math.ceil(len(values) * fraction) - 1)], 3)


def failure_kind(status: int, body: bytes) -> str:
    if status != 200:
        return 'http_' + str(status)
    try:
        document = json.loads(body)
        if isinstance(document, dict):
            error = document.get('error')
            code = error.get('code') if isinstance(error, dict) else None
            if isinstance(code, int) and not isinstance(code, bool):
                return 'jsonrpc_' + str(code)
            result = document.get('result')
            if isinstance(result, dict) and result.get('isError') is True:
                return 'tool_error'
    except (ValueError, UnicodeDecodeError):
        pass
    return 'invalid_mcp_response'


def run(url: str, token: str, method: str, tool: str | None, count: int,
        warmup: int, concurrency: int, timeout: float, ca_file: str | None,
        close: bool, pid: int | None) -> dict:
    host, port = validate_endpoint(url)
    request_payload(method, 1, tool)
    if (not 1 <= count <= 100_000 or not 0 <= warmup <= 20_000
            or not 1 <= concurrency <= min(64, count) or not 0.2 <= timeout <= 30
            or not math.isfinite(timeout)):
        raise ValueError('invalid bounded workload parameters')
    if not token or len(token) > 8192 or any(c in token for c in '\r\n'):
        raise ValueError('missing or invalid benchmark token')
    context = ssl.create_default_context(cafile=ca_file)
    resources: list[tuple[float, int]] = []
    stop = threading.Event()
    sampler = 'ps' if shutil.which('ps') else ('proc' if sys_platform_linux() else 'unavailable')

    def sample() -> None:
        previous: tuple[float, int] | None = None
        while not stop.is_set():
            if sampler == 'ps':
                result = subprocess.run(['ps', '-p', str(pid), '-o', '%cpu=,rss='],
                                        capture_output=True, text=True, check=False)
                try:
                    cpu, rss = result.stdout.split()
                    resources.append((float(cpu), int(rss)))
                except ValueError:
                    pass
            elif sampler == 'proc':
                try:
                    now = time.monotonic()
                    stat = Path('/proc', str(pid), 'stat').read_text()
                    fields = stat[stat.rfind(')') + 2:].split()
                    ticks = int(fields[11]) + int(fields[12])
                    status = Path('/proc', str(pid), 'status').read_text().splitlines()
                    rss = int(next(line.split()[1] for line in status if line.startswith('VmRSS:')))
                    if previous is not None and now > previous[0]:
                        cpu = 100 * (ticks - previous[1]) / os.sysconf('SC_CLK_TCK') / (now - previous[0])
                        resources.append((cpu, rss))
                    previous = (now, ticks)
                except (OSError, ValueError, IndexError, StopIteration):
                    pass
            stop.wait(0.5)

    monitor = threading.Thread(target=sample, daemon=True) if pid is not None else None
    if monitor:
        monitor.start()

    def phase(total: int) -> tuple[list[float], Counter[str], float]:
        def worker(index: int) -> tuple[list[float], Counter[str]]:
            conn = None
            timings: list[float] = []
            errors: Counter[str] = Counter()
            for request_id in range(index + 1, total + 1, concurrency):
                start = time.perf_counter_ns()
                try:
                    if conn is None:
                        conn = http.client.HTTPSConnection(host, port, timeout=timeout, context=context)
                    headers = {'Authorization': 'Bearer ' + token, 'Content-Type': 'application/json',
                               'Accept': 'application/json, text/event-stream',
                               'MCP-Protocol-Version': PROTOCOL, 'MCP-Method': method}
                    if tool and method == 'tools/call':
                        headers['MCP-Name'] = tool
                    if close:
                        headers['Connection'] = 'close'
                    conn.request('POST', '/mcp', request_payload(method, request_id, tool), headers)
                    response = conn.getresponse()
                    body = response.read(MAX_RESPONSE + 1)
                    elapsed = (time.perf_counter_ns() - start) / 1_000_000
                    valid = validate_response(response.status, response.getheader('content-type', ''),
                                              body, request_id, method)
                    if valid:
                        timings.append(elapsed)
                    else:
                        errors[failure_kind(response.status, body)] += 1
                except (OSError, TimeoutError, ssl.SSLError, http.client.HTTPException) as exc:
                    errors['transport_' + type(exc).__name__] += 1
                    if conn:
                        conn.close()
                    conn = None
                finally:
                    if close and conn:
                        conn.close()
                        conn = None
            if conn:
                conn.close()
            return timings, errors

        started = time.perf_counter()
        with ThreadPoolExecutor(max_workers=concurrency) as pool:
            results = list(pool.map(worker, range(concurrency)))
        errors: Counter[str] = Counter()
        for _, counts in results:
            errors.update(counts)
        return [v for times, _ in results for v in times], errors, time.perf_counter() - started

    try:
        _, warmup_error_kinds, _ = phase(warmup)
        times, error_kinds, seconds = phase(count)
    finally:
        stop.set()
        if monitor:
            monitor.join(timeout=2)
    times.sort()
    return {'method': method, 'connection': 'new' if close else 'keepalive',
            'requests': count, 'warmup': warmup, 'warmup_errors': sum(warmup_error_kinds.values()),
            'warmup_error_kinds': dict(warmup_error_kinds),
            'concurrency': concurrency, 'elapsed_seconds': round(seconds, 3),
            'successes': len(times), 'errors': sum(error_kinds.values()),
            'error_kinds': dict(error_kinds), 'error_rate': sum(error_kinds.values()) / count,
            'successful_requests_per_second': round(len(times) / seconds, 3),
            'latency_ms': {'mean': round(statistics.fmean(times), 3) if times else None,
                           'p50': percentile(times, .5), 'p95': percentile(times, .95),
                           'p99': percentile(times, .99), 'p999': percentile(times, .999)},
            'jvm_resources': {'sampler': sampler if pid is not None else 'not_requested', 'samples': len(resources),
                              'cpu_percent_mean': round(statistics.fmean(v[0] for v in resources), 2) if resources else None,
                              'rss_kib_max': max((v[1] for v in resources), default=None)},
            'platform': platform.platform(),
            'limitations': ['closed-loop load may omit queueing latency',
                            'successful latencies only; errors reported separately',
                            'coarse process sampling, including warmup and inter-phase time',
                            'loopback TLS client and server may share resources']}


def sys_platform_linux() -> bool:
    return platform.system() == 'Linux'


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--url', required=True)
    parser.add_argument('--method', choices=('tools/list', 'tools/call'), required=True)
    parser.add_argument('--tool')
    parser.add_argument('--requests', type=int, default=10_000)
    parser.add_argument('--warmup', type=int, default=2_000)
    parser.add_argument('--concurrency', type=int, default=16)
    parser.add_argument('--timeout', type=float, default=10)
    parser.add_argument('--ca-file')
    parser.add_argument('--new-connection', action='store_true')
    parser.add_argument('--pid', type=int)
    args = parser.parse_args()
    result = run(args.url, os.environ.get('CLEVER_MCP_BENCH_TOKEN', ''), args.method,
                 args.tool, args.requests, args.warmup, args.concurrency, args.timeout,
                 args.ca_file, args.new_connection, args.pid)
    print(json.dumps(result, sort_keys=True))
    return 0 if result['errors'] == 0 and result['warmup_errors'] == 0 else 2


if __name__ == '__main__':
    raise SystemExit(main())

#!/usr/bin/env python3
"""Bounded MCP protocol diagnostic with per-replica measurement barriers.

This is a closed-loop per-method test, not the Context Forge mixed workload.
The explicitly approved test hosts and tokens are supplied by the operator.
"""
from __future__ import annotations

import argparse
import asyncio
from collections import Counter
import json
import math
import os
import ipaddress
import ssl
import statistics
import subprocess
import time
from urllib.parse import urlsplit

from measure_jvm_mcp_load import MAX_RESPONSE, PROTOCOL, request_payload, validate_endpoint, validate_response
from benchmark_mcp_keepalive import failure_kind
from verify_k3s_benchmark_evidence import mcp_counter


def percentile(values, fraction):
    values = sorted(values)
    return round(values[max(0, math.ceil(len(values) * fraction) - 1)], 3) if values else None


def safe_failure_kind(status, body):
    """Categorize only exact known messages; never return arbitrary upstream text."""
    kind = failure_kind(status, body)
    if kind != 'jsonrpc_-32603':
        return kind
    try:
        message = json.loads(body).get('error', {}).get('message')
    except (ValueError, UnicodeDecodeError, AttributeError):
        return kind
    allowed = {
        'Gateway execution failed': 'gateway_execution_failed',
        'Local Tool response filter failed': 'local_tool_filter_failed',
        'Plugin policy unavailable': 'plugin_policy_unavailable',
        'Local Tool runtime is unavailable': 'local_tool_runtime_unavailable',
    }
    return kind + ':' + allowed[message] if isinstance(message, str) and message in allowed else kind + ':other'


async def run(args):
    host, port = validate_endpoint(args.url, approved_host=args.approved_host)
    if host != args.approved_host:
        raise ValueError('MCP host differs from the explicit approval')
    if not (1 <= args.requests <= 100000 and args.concurrency <= args.warmup <= 20000
            and 1 <= args.concurrency <= min(512, args.requests) and .2 <= args.timeout <= 30
            and 30 <= args.run_timeout <= 3600):
        raise ValueError('benchmark limits exceeded')
    token = os.environ.get('CLEVER_MCP_BENCH_TOKEN', '')
    if not token or '\n' in token or '\r' in token:
        raise ValueError('benchmark token required')
    # The measured process is always this load generator, never a caller-supplied PID.
    args.pid = os.getpid()
    request_payload(args.method, 1, args.tool)
    if not args.tool or (args.method == 'tools/call' and args.expected_tool_text is None):
        raise ValueError('fixture tool name and expected tool result are required')
    if not os.path.isfile(args.ca_file):
        raise ValueError('explicit CA certificate required')
    if len(args.metrics_url) not in (1, 2) or len(set(args.metrics_url)) != len(args.metrics_url):
        raise ValueError('one or two distinct per-replica metrics URLs are required')
    admin_token = os.environ.get('CLEVER_MCP_BENCH_ADMIN_TOKEN', '')
    if not admin_token or '\n' in admin_token or '\r' in admin_token:
        raise ValueError('metrics admin token required')
    for url in args.metrics_url:
        validate_metrics_url(url, args.approved_metrics_host)
    import httpx
    from aioquic.asyncio.client import connect
    from aioquic.asyncio.protocol import QuicConnectionProtocol
    from aioquic.h3.connection import H3Connection
    from aioquic.h3.events import DataReceived, HeadersReceived
    from aioquic.quic.configuration import QuicConfiguration
    from aioquic.quic.events import ConnectionTerminated, ProtocolNegotiated

    class H3Client(QuicConnectionProtocol):
        def __init__(self, *a, **kw):
            super().__init__(*a, **kw)
            self.h3 = H3Connection(self._quic)
            self.pending = {}
            self.alpn = None

        def quic_event_received(self, event):
            if isinstance(event, ProtocolNegotiated):
                self.alpn = event.alpn_protocol
            if isinstance(event, ConnectionTerminated):
                for item in list(self.pending.values()):
                    if not item['future'].done():
                        item['future'].set_exception(RuntimeError('quic_terminated'))
                self.pending.clear()
                return
            for frame in self.h3.handle_event(event):
                item = self.pending.get(frame.stream_id)
                if item is None:
                    continue
                if isinstance(frame, HeadersReceived):
                    for k, v in frame.headers:
                        if k == b':status': item['status'] = int(v)
                        if k.lower() == b'content-type': item['type'] = v.decode('ascii', 'replace')
                elif isinstance(frame, DataReceived):
                    item['body'].extend(frame.data)
                    if len(item['body']) > MAX_RESPONSE and not item['future'].done():
                        item['future'].set_exception(ValueError('response_too_large'))
                if frame.stream_ended and not item['future'].done():
                    item['future'].set_result((item['status'], item['type'], bytes(item['body'])))
                if item['future'].done(): self.pending.pop(frame.stream_id, None)

        async def request(self, request_id):
            if self.alpn != 'h3': raise RuntimeError('http3_alpn_not_negotiated')
            stream = self._quic.get_next_available_stream_id()
            future = asyncio.get_running_loop().create_future()
            self.pending[stream] = {'future': future, 'status': None, 'type': '', 'body': bytearray()}
            headers = [(b':method', b'POST'), (b':scheme', b'https'),
                       (b':authority', ('%s:%d' % (host, port)).encode()), (b':path', b'/mcp')]
            headers.extend((k.encode(), v.encode()) for k, v in request_headers.items())
            self.h3.send_headers(stream, headers)
            self.h3.send_data(stream, request_payload(args.method, request_id, args.tool), end_stream=True)
            self.transmit()
            try:
                status, ctype, body = await asyncio.wait_for(future, timeout=args.timeout)
                return status, ctype, body, 'h3'
            finally:
                self.pending.pop(stream, None)

    request_headers = {'authorization': 'Bearer ' + token, 'content-type': 'application/json',
                       'accept': 'application/json, text/event-stream', 'mcp-protocol-version': PROTOCOL,
                       'mcp-method': args.method}
    if args.tool and args.method == 'tools/call': request_headers['mcp-name'] = args.tool
    timings = []
    errors, warmup_errors, resources = Counter(), Counter(), []
    negotiated, warmup_negotiated = Counter(), Counter()
    stop = asyncio.Event()

    async def replica_counters():
        values = []
        async with httpx.AsyncClient(verify=args.ca_file, trust_env=False, timeout=args.timeout,
                                     follow_redirects=False) as client:
            for url in args.metrics_url:
                async with client.stream('GET', url, headers={'Authorization': 'Bearer ' + admin_token}) as response:
                    if response.status_code != 200:
                        raise RuntimeError('replica_metrics_unavailable')
                    body = bytearray()
                    async for part in response.aiter_bytes():
                        body.extend(part)
                        if len(body) > 2_000_000:
                            raise ValueError('replica_metrics_too_large')
                exposition = body.decode('utf-8')
                count = mcp_counter(exposition, args.method)
                # Retain only the bounded MCP counter family, never the full
                # administrative metrics document or credential-bearing data.
                selected = [line for line in exposition.splitlines()
                            if line == '# TYPE clever_mcp_requests_total counter'
                            or line.startswith('clever_mcp_requests_total{')]
                values.append({'count': count, 'series': '\n'.join(selected) + '\n'})
        return values

    async def sample_resources():
        previous = None
        while not stop.is_set():
            if args.pid:
                try:
                    def read_proc():
                        with open('/proc/%d/stat' % args.pid) as stat_file:
                            fields = stat_file.read().rsplit(')', 1)[1].split()
                        with open('/proc/%d/status' % args.pid) as status_file:
                            rss = next(line.split()[1] for line in status_file if line.startswith('VmRSS:'))
                        return time.monotonic(), int(fields[11]) + int(fields[12]), int(rss)
                    current = await asyncio.to_thread(read_proc)
                    if previous and current[0] > previous[0]:
                        cpu = 100 * (current[1] - previous[1]) / os.sysconf('SC_CLK_TCK') / (current[0] - previous[0])
                        resources.append((cpu, current[2]))
                    previous = current
                except (OSError, ValueError, IndexError, StopIteration): pass
            await asyncio.sleep(.5)

    async def one(request_fn, request_id, warm):
        started = time.perf_counter()
        try:
            status, ctype, body, protocol = await request_fn(request_id)
            (warmup_negotiated if warm else negotiated)[protocol] += 1
            if protocol != args.protocol:
                (warmup_errors if warm else errors)['protocol_negotiation_mismatch'] += 1
                return
            if (not validate_response(status, ctype, body, request_id, args.method)
                    or not validate_fixture(body, args.method, args.tool, args.expected_tool_text)):
                (warmup_errors if warm else errors)[safe_failure_kind(status, body)] += 1
                return
            if not warm: timings.append((time.perf_counter() - started) * 1000)
        except Exception as exc:
            (warmup_errors if warm else errors)[type(exc).__name__] += 1

    async def worker(index):
        async def work(request_fn):
            for n in range(index, args.warmup, args.concurrency): await one(request_fn, n + 1, True)
            await barrier.wait()
            for n in range(index, args.requests, args.concurrency): await one(request_fn, n + 1, False)
            await barrier.finish()
        if args.protocol == 'h3':
            config = QuicConfiguration(alpn_protocols=['h3'], is_client=True, server_name=host)
            config.verify_mode = ssl.CERT_REQUIRED
            config.load_verify_locations(cafile=args.ca_file)
            async with connect(host, port, configuration=config, create_protocol=H3Client, wait_connected=True) as client:
                await work(client.request)
        else:
            async with httpx.AsyncClient(http1=args.protocol == 'h1', http2=args.protocol == 'h2',
                                         verify=args.ca_file, trust_env=False, timeout=args.timeout) as client:
                async def request(request_id):
                    async with client.stream('POST', args.url, headers=request_headers, content=request_payload(args.method, request_id, args.tool)) as response:
                        protocol = {'HTTP/1.1': 'h1', 'HTTP/2': 'h2'}.get(response.http_version, 'other')
                        parts, size = [], 0
                        async for part in response.aiter_bytes():
                            size += len(part)
                            if size > MAX_RESPONSE: raise ValueError('response_too_large')
                            parts.append(part)
                        return response.status_code, response.headers.get('content-type', ''), b''.join(parts), protocol
                await work(request)

    # Two-phase gate prevents warmup from contaminating the measured interval.
    class Barrier:
        def __init__(self):
            self.arrived = 0; self.ready = asyncio.Event(); self.release = asyncio.Event()
            self.finished = 0; self.all_finished = asyncio.Event(); self.close = asyncio.Event()
        async def wait(self):
            self.arrived += 1
            if self.arrived == args.concurrency: self.ready.set()
            await self.release.wait()
        async def finish(self):
            self.finished += 1
            if self.finished == args.concurrency: self.all_finished.set()
            await self.close.wait()
    barrier = Barrier()
    sampler = asyncio.create_task(sample_resources())
    workers = [asyncio.create_task(worker(i)) for i in range(args.concurrency)]
    ready_waiter = asyncio.create_task(barrier.ready.wait())
    try:
        # Fail rather than hang if a connection cannot be established during warmup.
        while not barrier.ready.is_set():
            done, _ = await asyncio.wait(workers + [ready_waiter], timeout=args.timeout, return_when=asyncio.FIRST_COMPLETED)
            if not done: raise TimeoutError('worker_setup_timeout')
            for task in workers:
                if task.done(): task.result(); raise RuntimeError('worker_exited_before_measurement')
        counters_before = await replica_counters()
        started = time.perf_counter()
        barrier.release.set()
        await asyncio.wait_for(barrier.all_finished.wait(), timeout=args.run_timeout)
        elapsed = time.perf_counter() - started
        counters_after = await replica_counters()
        barrier.close.set()
        await asyncio.gather(*workers)
    finally:
        stop.set()
        ready_waiter.cancel()
        for task in workers: task.cancel()
        await asyncio.gather(*workers, return_exceptions=True)
        await sampler
    counts = [end['count'] - start['count'] for start, end in zip(counters_before, counters_after)]
    replica_evidence_valid = (not errors and not warmup_errors and all(count > 0 for count in counts)
                              and len(timings) <= sum(counts) <= args.requests
                              and negotiated == {args.protocol: args.requests}
                              and warmup_negotiated == {args.protocol: args.warmup})
    return {'protocol': args.protocol, 'method': args.method, 'connection': 'worker_client_reuse',
            'requests': args.requests, 'warmup': args.warmup, 'concurrency': args.concurrency,
            'elapsed_seconds': round(elapsed, 3), 'successes': len(timings), 'errors': sum(errors.values()),
            'error_rate_percent': round(100 * sum(errors.values()) / args.requests, 4),
            'warmup_errors': sum(warmup_errors.values()), 'error_kinds': dict(errors),
            'warmup_error_kinds': dict(warmup_errors),
            'negotiated_protocol_counts': dict(negotiated), 'warmup_protocol_counts': dict(warmup_negotiated),
            'successful_requests_per_second': round(len(timings) / elapsed, 3),
            'latency_ms': {'mean': round(statistics.fmean(timings), 3) if timings else None, 'p50': percentile(timings, .5),
                           'p95': percentile(timings, .95), 'p99': percentile(timings, .99), 'p999': percentile(timings, .999)},
            'replica_metrics_urls': args.metrics_url, 'replica_mcp_request_counts': counts,
            'replica_metric_snapshots': [
                {'url': url, 'before': before['series'], 'after': after['series']}
                for url, before, after in zip(args.metrics_url, counters_before, counters_after)],
            'replica_evidence_valid': replica_evidence_valid,
            'resources': {'scope': 'load_generator_process',
                          'cpu_percent_mean': round(statistics.fmean(v[0] for v in resources), 2) if resources else None,
                          'rss_kib_max': max((v[1] for v in resources), default=None)},
            'limitations': ['closed-loop load', 'successful latency excludes errors',
                            'each worker reuses its client; underlying connection reuse and reconnects were not measured',
                            'per-replica counters exclude warmup; require no other MCP traffic',
                            'client process resource samples include warmup and scraping']}


def validate_metrics_url(raw, allowed_hosts):
    try:
        url = urlsplit(raw)
        port = url.port
    except ValueError as exc:
        raise ValueError('invalid per-replica metrics URL') from exc
    try:
        address = ipaddress.ip_address(url.hostname)
    except ValueError as exc:
        raise ValueError('metrics host must be a direct Pod IP') from exc
    if (url.scheme != 'https' or url.hostname not in allowed_hosts or port is None
            or not 1 <= port <= 65535 or url.path != '/metrics' or url.query or url.fragment
            or url.username is not None or url.password is not None or address.is_unspecified
            or address.is_loopback or address.is_multicast):
        raise ValueError('metrics URL must be HTTPS on an explicitly approved host')


def validate_fixture(body, method, tool, expected_tool_text):
    try:
        result = json.loads(body)['result']
        if method == 'tools/list':
            return any(isinstance(item, dict) and item.get('name') == tool for item in result['tools'])
        return any(isinstance(item, dict) and item.get('type') == 'text'
                   and item.get('text') == expected_tool_text for item in result['content'])
    except (ValueError, KeyError, TypeError):
        return False


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--url', required=True); p.add_argument('--protocol', required=True, choices=('h1', 'h2', 'h3'))
    p.add_argument('--method', required=True, choices=('tools/list', 'tools/call')); p.add_argument('--tool')
    p.add_argument('--expected-tool-text')
    p.add_argument('--ca-file', required=True)
    p.add_argument('--approved-host', required=True)
    p.add_argument('--metrics-url', action='append', default=[])
    p.add_argument('--approved-metrics-host', action='append', default=[])
    p.add_argument('--requests', type=int, default=10000); p.add_argument('--warmup', type=int, default=2000)
    p.add_argument('--concurrency', type=int, default=16); p.add_argument('--timeout', type=float, default=10)
    p.add_argument('--run-timeout', type=int, default=1800)
    args = p.parse_args()
    result = asyncio.run(run(args))
    print(json.dumps(result, sort_keys=True))
    return 0 if not result['errors'] and not result['warmup_errors'] and result['replica_evidence_valid'] else 2


if __name__ == '__main__': raise SystemExit(main())

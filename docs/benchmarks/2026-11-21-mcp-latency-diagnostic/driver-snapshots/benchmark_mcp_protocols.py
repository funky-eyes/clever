#!/usr/bin/env python3
"""Bounded, loopback-only MCP diagnostic. Requires httpx[http2] and aioquic.

This is a closed-loop, single-client-host benchmark, not a GA capacity test.
The token comes from CLEVER_MCP_BENCH_TOKEN and is never written to the result.
"""
from __future__ import annotations

import argparse
import asyncio
from collections import Counter
import json
import math
import os
import ssl
import statistics
import subprocess
import time

from measure_jvm_mcp_load import MAX_RESPONSE, PROTOCOL, request_payload, validate_endpoint, validate_response
from benchmark_mcp_keepalive import failure_kind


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
    host, port = validate_endpoint(args.url, approved_host="192.0.2.1")
    if not (1 <= args.requests <= 100000 and 0 <= args.warmup <= 20000
            and 1 <= args.concurrency <= min(64, args.requests) and .2 <= args.timeout <= 30):
        raise ValueError('benchmark limits exceeded')
    token = os.environ.get('CLEVER_MCP_BENCH_TOKEN', '')
    if not token or '\n' in token or '\r' in token:
        raise ValueError('benchmark token required')
    request_payload(args.method, 1, args.tool)
    if not os.path.isfile(args.ca_file):
        raise ValueError('explicit CA certificate required')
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
                return await asyncio.wait_for(future, timeout=args.timeout)
            finally:
                self.pending.pop(stream, None)

    request_headers = {'authorization': 'Bearer ' + token, 'content-type': 'application/json',
                       'accept': 'application/json, text/event-stream', 'mcp-protocol-version': PROTOCOL,
                       'mcp-method': args.method}
    if args.tool: request_headers['mcp-name'] = args.tool
    timings = []
    errors, warmup_errors, resources = Counter(), Counter(), []
    stop = asyncio.Event()

    async def sample_resources():
        previous = None
        while not stop.is_set():
            if args.pid:
                try:
                    def read_proc():
                        fields = open('/proc/%d/stat' % args.pid).read().rsplit(')', 1)[1].split()
                        rss = next(line.split()[1] for line in open('/proc/%d/status' % args.pid) if line.startswith('VmRSS:'))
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
            status, ctype, body = await request_fn(request_id)
            if not validate_response(status, ctype, body, request_id, args.method):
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
                        if response.http_version != ('HTTP/2' if args.protocol == 'h2' else 'HTTP/1.1'):
                            raise RuntimeError('protocol_negotiation_failed')
                        parts, size = [], 0
                        async for part in response.aiter_bytes():
                            size += len(part)
                            if size > MAX_RESPONSE: raise ValueError('response_too_large')
                            parts.append(part)
                        return response.status_code, response.headers.get('content-type', ''), b''.join(parts)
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
    try:
        # Fail rather than hang if a connection cannot be established during warmup.
        while not barrier.ready.is_set():
            done, _ = await asyncio.wait(workers + [asyncio.create_task(barrier.ready.wait())], timeout=args.timeout, return_when=asyncio.FIRST_COMPLETED)
            if not done: raise TimeoutError('worker_setup_timeout')
            for task in workers:
                if task.done(): task.result(); raise RuntimeError('worker_exited_before_measurement')
        started = time.perf_counter()
        barrier.release.set()
        await barrier.all_finished.wait()
        elapsed = time.perf_counter() - started
        barrier.close.set()
        await asyncio.gather(*workers)
    finally:
        stop.set()
        for task in workers: task.cancel()
        await asyncio.gather(*workers, return_exceptions=True)
        await sampler
    return {'protocol': args.protocol, 'method': args.method, 'connection': 'persistent_per_worker',
            'requests': args.requests, 'warmup': args.warmup, 'concurrency': args.concurrency,
            'elapsed_seconds': round(elapsed, 3), 'successes': len(timings), 'errors': sum(errors.values()),
            'error_rate_percent': round(100 * sum(errors.values()) / args.requests, 4),
            'warmup_errors': sum(warmup_errors.values()), 'error_kinds': dict(errors),
            'successful_requests_per_second': round(len(timings) / elapsed, 3),
            'latency_ms': {'mean': round(statistics.fmean(timings), 3) if timings else None, 'p50': percentile(timings, .5),
                           'p95': percentile(timings, .95), 'p99': percentile(timings, .99), 'p999': percentile(timings, .999)},
            'resources': {'cpu_percent_mean': round(statistics.fmean(v[0] for v in resources), 2) if resources else None,
                          'rss_kib_max': max((v[1] for v in resources), default=None)},
            'limitations': ['closed-loop load', 'client and gateway share a host', 'successful latency excludes errors']}


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--url', required=True); p.add_argument('--protocol', required=True, choices=('h1', 'h2', 'h3'))
    p.add_argument('--method', required=True, choices=('tools/list', 'tools/call')); p.add_argument('--tool')
    p.add_argument('--ca-file', required=True); p.add_argument('--pid', type=int)
    p.add_argument('--requests', type=int, default=10000); p.add_argument('--warmup', type=int, default=2000)
    p.add_argument('--concurrency', type=int, default=16); p.add_argument('--timeout', type=float, default=10)
    result = asyncio.run(run(p.parse_args()))
    print(json.dumps(result, sort_keys=True))
    return 0 if not result['errors'] and not result['warmup_errors'] else 2


if __name__ == '__main__': raise SystemExit(main())

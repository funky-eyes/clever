#!/usr/bin/env python3
"""Exercise a synthetic MCP tool on an isolated real JVM and loopback database.

This diagnostic is closed-loop; it is not a release or capacity benchmark.
The database must be a disposable PostgreSQL database reached over local port
forwarding. No user credentials or production endpoints are accepted.
"""
from __future__ import annotations

import argparse
import hashlib
import http.server
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import tempfile
import threading
import time

from benchmark_mcp_keepalive import run as measure
from jvm_driver_command import jvm_command
from smoke_jvm_multi_replica import Fixture, mcp_call
from smoke_session_auth import SessionHttpsClient
from verify_native_smoke_response import check_response


class BenchmarkHandler(Fixture):
    # Unlike BaseHTTPRequestHandler's HTTP/1.0 default, allow real reuse of
    # upstream connections in the normal benchmark scenario.
    protocol_version = 'HTTP/1.1'


class BenchmarkHttp10CloseHandler(Fixture):
    def end_headers(self):
        self.send_header('Connection', 'close')
        super().end_headers()


class BenchmarkUpstream(http.server.ThreadingHTTPServer):
    # The stdlib default backlog is only five, which itself times out when a
    # 16-worker gateway test opens several fresh upstream connections at once.
    request_queue_size = 128

    def __init__(self, address, handler, *, tcp_nodelay=False):
        self.tcp_nodelay = tcp_nodelay
        super().__init__(address, handler)

    def get_request(self):
        connection, address = super().get_request()
        if self.tcp_nodelay:
            connection.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        return connection, address


def free_port() -> int:
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', 0))
        return sock.getsockname()[1]


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--jar', type=Path, required=True)
    parser.add_argument('--db-password-file', type=Path, required=True)
    parser.add_argument('--database', choices=('clever_snapshot', 'clever_snapshot_2', 'clever_snapshot_3', 'clever_baseline', 'clever_baseline_2', 'clever_baseline_3', 'clever_baseline_4'), default='clever_snapshot')
    parser.add_argument('--label', choices=('baseline', 'candidate'), required=True)
    parser.add_argument('--requests', type=int, default=10_000)
    parser.add_argument('--warmup', type=int, default=2_000)
    parser.add_argument('--concurrency', type=int, default=16)
    parser.add_argument('--upstream-protocol', choices=('http10', 'http10-close', 'http11'), default='http11',
                        help='synthetic upstream protocol; http10 reproduces the previous implicit-close fixture')
    parser.add_argument('--upstream-tcp-nodelay', action='store_true',
                        help='disable Nagle on synthetic upstream sockets independently of HTTP protocol')
    args = parser.parse_args()
    if args.jar.is_symlink() or not args.jar.is_file() or args.jar.suffix != '.jar':
        raise ValueError('a real JVM jar is required')
    if args.db_password_file.is_symlink() or not args.db_password_file.is_file():
        raise ValueError('a disposable database password file is required')
    password = args.db_password_file.read_text().strip()
    if not password or '\n' in password or '\r' in password:
        raise ValueError('invalid disposable database password')

    app_port, upstream_port = free_port(), free_port()
    while app_port == upstream_port:
        upstream_port = free_port()
    handler = {'http10': Fixture, 'http10-close': BenchmarkHttp10CloseHandler, 'http11': BenchmarkHandler}[
        args.upstream_protocol]
    fixture = BenchmarkUpstream(('127.0.0.1', upstream_port), handler, tcp_nodelay=args.upstream_tcp_nodelay)
    upstream_thread = threading.Thread(target=fixture.serve_forever, daemon=True)
    upstream_thread.start()
    proc = None
    with tempfile.TemporaryDirectory(prefix='clever-snapshot-benchmark-') as tmp:
        folder = Path(tmp)
        config, cert, key = folder / 'clever.properties', folder / 'cert.pem', folder / 'key.pem'
        config.write_text('# isolated benchmark settings are supplied through the environment\n')
        subprocess.run(['openssl', 'req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '1',
                        '-keyout', str(key), '-out', str(cert), '-subj', '/CN=127.0.0.1',
                        '-addext', 'subjectAltName=IP:127.0.0.1'], check=True,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        username = 'snapshot-bench-admin'
        admin_password = secrets.token_urlsafe(32)
        # Never inherit operator credentials or configuration into the disposable process.
        env = {key: value for key, value in os.environ.items() if not key.startswith('CLEVER_')}
        env.update({'CLEVER_CONFIG_FILE': str(config), 'CLEVER_HOST': '127.0.0.1',
                    'CLEVER_PORT': str(app_port), 'CLEVER_DB_DIALECT': 'postgresql',
                    'CLEVER_DB_URL': 'jdbc:postgresql://127.0.0.1:25432/' + args.database,
                    'CLEVER_DB_USER': 'clever', 'CLEVER_DB_PASSWORD': password,
                    'CLEVER_JWT_SECRET': secrets.token_urlsafe(48),
                    'CLEVER_BOOTSTRAP_ADMIN_USERNAME': username,
                    'CLEVER_BOOTSTRAP_ADMIN_PASSWORD': admin_password,
                    'CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN': secrets.token_urlsafe(40),
                    'CLEVER_TLS_CERT': str(cert), 'CLEVER_TLS_KEY': str(key),
                    'CLEVER_AUTH_REQUIRED': 'true', 'CLEVER_HTTP3_ENABLED': 'false',
                    'CLEVER_UPSTREAM_ALLOWED_PRIVATE_HOSTS': '127.0.0.1',
                    'CLEVER_SNAPSHOT_ENABLED': 'true', 'CLEVER_SNAPSHOT_MAX_STALENESS_MS': '5000'})
        base = f'https://127.0.0.1:{app_port}'
        try:
            with (folder / 'jvm.log').open('wb') as log:
                proc = subprocess.Popen(jvm_command(args.jar), env=env, stdout=log, stderr=subprocess.STDOUT)
                client = SessionHttpsClient(base, str(cert))
                deadline = time.monotonic() + 90
                while True:
                    if proc.poll() is not None:
                        raise RuntimeError('JVM exited before readiness')
                    try:
                        status, body = client.request('GET', '/health')
                        if status == 200 and json.loads(body).get('status') == 'UP':
                            break
                    except (OSError, ValueError):
                        pass
                    if time.monotonic() >= deadline:
                        raise TimeoutError('JVM readiness timed out')
                    time.sleep(.5)
                status, body = client.request('POST', '/auth/login', payload={
                    'username': username, 'password': admin_password})
                if status != 200:
                    raise RuntimeError('benchmark login failed')
                token = json.loads(body).get('access_token')
                if not isinstance(token, str):
                    raise RuntimeError('benchmark login returned no token')
                name = 'snapshot_benchmark_local'
                status, body = client.request('POST', '/tools', token=token, payload={
                    'name': name, 'url': f'http://127.0.0.1:{upstream_port}/ha-payload.json',
                    'request_type': 'GET', 'visibility': 'public',
                    'input_schema': {'type': 'object', 'properties': {}, 'additionalProperties': False}})
                check_response(body, 'tool-create', status, expected_name=name)
                deadline = time.monotonic() + 15
                while True:
                    try:
                        mcp_call(base, token, str(cert), name)
                        break
                    except Exception:
                        if time.monotonic() >= deadline:
                            raise RuntimeError('snapshot did not expose the synthetic tool before deadline')
                        time.sleep(.25)
                results = []
                for method, tool in (('tools/list', None), ('tools/call', name)):
                    for close in (False, True):
                        results.append(measure(base + '/mcp', token, method, tool, args.requests,
                                               args.warmup, args.concurrency, 10, str(cert), close, proc.pid))
                print(json.dumps({'jar_sha256': hashlib.file_digest(args.jar.open('rb'), 'sha256').hexdigest(),
                                  'label': args.label, 'snapshot_enabled_requested': True,
                                  'snapshot_max_staleness_ms_requested': 5000,
                                  'synthetic_upstream_listen_backlog': 128,
                                  'synthetic_upstream_protocol': args.upstream_protocol,
                                  'synthetic_upstream_tcp_nodelay': args.upstream_tcp_nodelay, 'results': results,
                                  'limitations': ['local TLS client and JVM share one host',
                                      'synthetic loopback upstream', 'database accessed through k3s port forward',
                                      'no request-thread JDBC counter in this benchmark',
                                      'closed-loop diagnostic; not a GA or comparative result']}, sort_keys=True))
                return 0 if all(r['errors'] == 0 and r['warmup_errors'] == 0 for r in results) else 2
        finally:
            if proc is not None and proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait(timeout=5)
            fixture.shutdown()
            upstream_thread.join(timeout=5)
            fixture.server_close()


if __name__ == '__main__':
    sys.exit(main())

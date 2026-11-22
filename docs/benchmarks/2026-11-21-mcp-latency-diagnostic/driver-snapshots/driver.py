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


class BenchmarkUpstream(http.server.ThreadingHTTPServer):
    # The stdlib default backlog is only five, which itself times out when a
    # 16-worker gateway test opens several fresh upstream connections at once.
    request_queue_size = 128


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
    fixture = BenchmarkUpstream(('127.0.0.1', upstream_port), Fixture)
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
                    'CLEVER_PORT': str(app_port), 'CLEVER_DB_DIALECT': 'h2',
                    'CLEVER_DB_URL': 'jdbc:h2:mem:latencybench;DB_CLOSE_DELAY=-1',
                    'CLEVER_DB_USER': 'clever', 'CLEVER_DB_PASSWORD': password,
                    'CLEVER_JWT_SECRET': secrets.token_urlsafe(48),
                    'CLEVER_BOOTSTRAP_ADMIN_USERNAME': username,
                    'CLEVER_BOOTSTRAP_ADMIN_PASSWORD': admin_password,
                    'CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN': secrets.token_urlsafe(40),
                    'CLEVER_TLS_CERT': str(cert), 'CLEVER_TLS_KEY': str(key),
                    'CLEVER_AUTH_REQUIRED': 'true', 'CLEVER_HTTP3_ENABLED': 'true', 'CLEVER_HTTP3_PORT': str(app_port),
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
                for protocol in ("h1", "h2", "h3"):
                    for method, tool in (("tools/list", None), ("tools/call", name)):
                        command = [sys.executable, "/tmp/clever-protocol-benchmark-20261121/source/scripts/benchmark_mcp_protocols.py",
                                   "--url", base + "/mcp", "--protocol", protocol, "--method", method,
                                   "--ca-file", str(cert), "--pid", str(proc.pid), "--requests", str(args.requests),
                                   "--warmup", str(args.warmup), "--concurrency", str(args.concurrency)]
                        if tool: command.extend(["--tool", tool])
                        run_env = {**env, "CLEVER_MCP_BENCH_TOKEN": token}
                        result = subprocess.run(command, env=run_env, text=True, capture_output=True, timeout=1800)
                        if result.returncode not in (0, 2):
                            raise RuntimeError("protocol benchmark failed: " + protocol + " " + method + " " + result.stderr[-1000:])
                        results.append(json.loads(result.stdout))
                print(json.dumps({"jar_sha256": hashlib.sha256(args.jar.read_bytes()).hexdigest(),
                                  "label": args.label, "snapshot_enabled_requested": True,
                                  "snapshot_max_staleness_ms_requested": 5000,
                                  "results": results,
                                  "limitations": ["client and JVM on same host", "synthetic loopback tool", "no request-thread JDBC probe", "closed-loop diagnostic"]}, sort_keys=True))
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

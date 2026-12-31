#!/usr/bin/env python3
"""Disposable local-only Clever demonstration and MCP fixture."""
import base64
import http.server
import json
import os
from pathlib import Path
import secrets
import signal
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request

ROOT = Path('/tmp/clever-local-demo')
PASSWORD = ROOT / 'admin-password'
READY = ROOT / 'ready'
BASE = 'http://127.0.0.1:6011'
VERSION = '2026-07-28'
TOOL = 'hello_clever'
META = {'io.modelcontextprotocol/protocolVersion': VERSION,
        'io.modelcontextprotocol/clientCapabilities': {}}


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


CLIENT = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())


def post(path, payload, token=None, method=None):
    headers = {'Content-Type': 'application/json', 'Accept': 'application/json, text/event-stream'}
    if token:
        headers['Authorization'] = 'Bearer ' + token
    if method:
        headers.update({'Mcp-Protocol-Version': VERSION, 'Mcp-Method': method})
        if method == 'tools/call':
            headers['Mcp-Name'] = payload['params']['name']
    req = urllib.request.Request(BASE + path, data=json.dumps(payload).encode(), headers=headers)
    with CLIENT.open(req, timeout=4) as response:
        return json.load(response)


def health():
    try:
        if not READY.is_file():
            return False
        with CLIENT.open(BASE + '/health', timeout=2) as response:
            return response.status == 200 and json.load(response).get('status') == 'UP'
    except (OSError, ValueError, urllib.error.URLError):
        return False


def login(password):
    return post('/auth/login', {'username': 'admin', 'password': password})['access_token']


def invoke(token):
    reply = post('/mcp', {'jsonrpc': '2.0', 'id': 2, 'method': 'tools/call',
        'params': {'name': TOOL, 'arguments': {}, '_meta': META}}, token, 'tools/call')
    result = reply.get('result', {})
    if (reply.get('id') != 2 or result.get('isError') is not False
            or result.get('structuredContent') != {'message': 'Hello from Clever!'}):
        raise RuntimeError('MCP tool returned an unexpected result')
    return result['structuredContent']


def invoke_when_session_visible(token, stopping=None):
    # A fresh session or gateway can take a snapshot refresh to become visible.
    # Only repeat discovery. Even a 401 from tools/call is terminal.
    deadline = time.monotonic() + (20 if stopping is not None else 10)
    while stopping is None or not stopping.is_set():
        if time.monotonic() >= deadline:
            raise RuntimeError('Demo tool did not become available before the deadline')
        try:
            listing = post('/mcp', {'jsonrpc': '2.0', 'id': 1, 'method': 'tools/list',
                           'params': {'_meta': META}}, token, 'tools/list')
        except urllib.error.HTTPError as exc:
            with exc:
                try:
                    pending = exc.code == 401 and json.load(exc).get('detail') in ('Invalid session', 'Unauthorized')
                except (ValueError, AttributeError):
                    pending = False
            if not pending:
                raise
        else:
            result = listing.get('result')
            if (listing.get('jsonrpc') != '2.0' or listing.get('id') != 1 or 'error' in listing
                    or not isinstance(result, dict) or not isinstance(result.get('tools'), list)):
                raise RuntimeError('Unexpected demo tool listing')
            if any(isinstance(tool, dict) and tool.get('name') == TOOL for tool in result['tools']):
                return invoke(token)
        if stopping is None:
            time.sleep(.25)
        else:
            stopping.wait(.25)


class Fixture(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        if self.path != '/mcp':
            self.send_error(404)
            return
        try:
            length = int(self.headers.get('Content-Length', '0'))
            if length < 1 or length > 65536:
                raise ValueError('invalid body size')
            request = json.loads(self.rfile.read(length))
            method = request.get('method')
            if method == 'server/discover':
                result = {'resultType': 'complete', 'ttlMs': 0, 'cacheScope': 'private',
                          'supportedVersions': [VERSION], 'capabilities': {'tools': {}}}
            elif method == 'tools/list':
                result = {'resultType': 'complete', 'ttlMs': 0, 'cacheScope': 'private',
                          'tools': [{'name': TOOL, 'description': 'A local demo greeting',
                                     'inputSchema': {'type': 'object', 'properties': {},
                                                     'additionalProperties': False}}]}
            elif method == 'tools/call' and request.get('params', {}).get('name') == TOOL:
                result = {'resultType': 'complete', 'isError': False,
                          'content': [{'type': 'text', 'text': 'Hello from Clever!'}],
                          'structuredContent': {'message': 'Hello from Clever!'}}
            else:
                self.send_error(400)
                return
            raw = json.dumps({'jsonrpc': '2.0', 'id': request.get('id'), 'result': result}).encode()
        except (ValueError, TypeError, AttributeError):
            self.send_error(400)
            return
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)


def child_environment(password):
    # The demo cannot accidentally inherit production Clever settings, keys,
    # storage, or JVM agent arguments from docker -e / the image environment.
    excluded = {'JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS'}
    env = {k: v for k, v in os.environ.items() if not k.startswith('CLEVER_') and k not in excluded}
    env.update({
        'CLEVER_HOST': '0.0.0.0', 'CLEVER_PORT': '6011',
        'CLEVER_AUTH_REQUIRED': 'true', 'CLEVER_TCP_TLS_ENABLED': 'false',
        'CLEVER_HTTP3_ENABLED': 'false', 'CLEVER_MCP_WARMUP_REQUESTS': '0',
        'CLEVER_DB_DIALECT': 'h2',
        'CLEVER_DB_URL': 'jdbc:h2:mem:clever_demo;DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_LOWER=TRUE',
        'CLEVER_DB_USER': 'sa', 'CLEVER_DB_PASSWORD': '',
        'CLEVER_JWT_SECRET': secrets.token_hex(32),
        'CLEVER_ENCRYPTION_KEY': base64.b64encode(secrets.token_bytes(32)).decode(),
        'CLEVER_BOOTSTRAP_ADMIN_USERNAME': 'admin', 'CLEVER_BOOTSTRAP_ADMIN_PASSWORD': password,
        'CLEVER_UPSTREAM_ALLOWED_PRIVATE_HOSTS': '127.0.0.1',
        'CLEVER_LOG_HOME': str(ROOT / 'logs'), 'CLEVER_JVM_XMS': '128m', 'CLEVER_JVM_XMX': '768m',
    })
    return env


def run():
    import inventory

    stock = None
    ROOT.mkdir(mode=0o700, parents=True, exist_ok=True)
    os.chmod(ROOT, 0o700)
    READY.unlink(missing_ok=True)
    password = secrets.token_hex(16)
    fd = os.open(PASSWORD, os.O_WRONLY | os.O_CREAT | os.O_TRUNC | os.O_NOFOLLOW, 0o600)
    with os.fdopen(fd, 'w') as f:
        f.write(password + '\n')
    fixture = http.server.ThreadingHTTPServer(('127.0.0.1', 18081), Fixture)
    threading.Thread(target=fixture.serve_forever, daemon=True).start()
    child = subprocess.Popen(['/opt/clever/bin/clever', 'run'], cwd='/opt/clever',
                             env=child_environment(password))
    stopping = threading.Event()

    def stop(signum, frame):
        stopping.set()
        if child.poll() is None:
            child.terminate()

    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    try:
        deadline = time.monotonic() + 90
        while not stopping.is_set():
            if child.poll() is not None:
                raise RuntimeError('Clever exited before becoming ready')
            try:
                with CLIENT.open(BASE + '/health', timeout=2) as response:
                    if response.status == 200 and json.load(response).get('status') == 'UP':
                        break
            except (OSError, ValueError, urllib.error.URLError):
                pass
            if time.monotonic() >= deadline:
                raise RuntimeError('Clever did not become healthy within 90 seconds')
            stopping.wait(.25)
        if stopping.is_set():
            return
        token = login(password)
        post('/gateways', {'name': 'local-demo', 'url': 'http://127.0.0.1:18081/mcp',
                           'transport': 'streamable-http', 'auth_type': 'open',
                           'visibility': 'public'}, token)
        invoke_when_session_visible(token, stopping)
        if stopping.is_set():
            return
        stock = inventory.start()
        path, reader = inventory.provision(post, token, stock.server_port)
        inventory.verify(post, META, path, reader, wait=True)
        if stock.writes:
            raise RuntimeError('Unexpected inventory write')
        inventory.save_config(ROOT, BASE + path, reader)
        READY.write_text('ready\n')
        print('Clever local demo ready: http://127.0.0.1:6011/console/', flush=True)
        print('Try the read-only inventory agent:', flush=True)
        print('  docker exec clever-local-demo python3 /opt/clever-demo/inventory.py', flush=True)
        print('Login: admin; retrieve the password with:', flush=True)
        print('  docker exec clever-local-demo cat /tmp/clever-local-demo/admin-password', flush=True)
        print('Try an MCP call with:', flush=True)
        print('  docker exec clever-local-demo python3 /opt/clever-demo/demo.py --call', flush=True)
        while not stopping.wait(.5):
            if child.poll() is not None:
                raise RuntimeError('Clever exited unexpectedly')
    finally:
        READY.unlink(missing_ok=True)
        if child.poll() is None:
            child.terminate()
            try:
                child.wait(timeout=15)
            except subprocess.TimeoutExpired:
                child.kill()
                child.wait()
        if stock is not None:
            stock.shutdown()
            stock.server_close()
        fixture.shutdown()
        fixture.server_close()


def main():
    if sys.argv[1:] == ['--health']:
        return 0 if health() else 1
    if sys.argv[1:] == ['--call']:
        if not health():
            raise RuntimeError('Demo is not ready')
        result = invoke_when_session_visible(login(PASSWORD.read_text().strip()))
        print('MCP tools/call:', json.dumps(result, ensure_ascii=False))
        return 0
    if sys.argv[1:]:
        raise ValueError('Usage: demo.py [--health|--call]')
    run()
    return 0


if __name__ == '__main__':
    try:
        raise SystemExit(main())
    except (OSError, ValueError, RuntimeError, urllib.error.URLError) as exc:
        print('Local demo failed:', str(exc), file=sys.stderr, flush=True)
        raise SystemExit(1)

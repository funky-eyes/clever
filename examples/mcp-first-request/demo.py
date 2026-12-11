#!/usr/bin/env python3
"""Discover and call tools from two loopback MCP endpoints through Clever."""
import getpass
import http.server
import json
import threading
import time
import urllib.error
import urllib.request

VERSION = '2026-07-28'
TOOLS = {18081: 'demo_weather', 18084: 'demo_inventory_remote'}
META = {'io.modelcontextprotocol/protocolVersion': VERSION,
        'io.modelcontextprotocol/clientCapabilities': {}}


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class Fixture(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        tool = self.server.tool
        if self.path != '/mcp':
            self.send_error(404)
            return
        data = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        method = data.get('method')
        if method == 'server/discover':
            result = {'resultType': 'complete', 'ttlMs': 0, 'cacheScope': 'private',
                      'supportedVersions': [VERSION], 'capabilities': {'tools': {}}}
        elif method == 'tools/list':
            result = {'resultType': 'complete', 'ttlMs': 0, 'cacheScope': 'private',
                      'tools': [{'name': tool, 'description': 'A local demo tool',
                                 'inputSchema': {'type': 'object', 'properties': {},
                                                 'additionalProperties': False}}]}
        elif method == 'tools/call' and data.get('params', {}).get('name') == tool:
            result = {'resultType': 'complete', 'isError': False,
                      'content': [{'type': 'text', 'text': 'Hello from ' + tool}],
                      'structuredContent': {'source': tool}}
        else:
            self.send_error(400)
            return
        self.server.calls.append((self.path, method))
        raw = json.dumps({'jsonrpc': '2.0', 'id': data.get('id'), 'result': result}).encode()
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)


def main():
    fixtures = []
    try:
        for port, tool in TOOLS.items():
            fixture = http.server.ThreadingHTTPServer(('127.0.0.1', port), Fixture)
            fixture.tool, fixture.calls = tool, []
            fixtures.append(fixture)
        for fixture in fixtures:
            threading.Thread(target=fixture.serve_forever, daemon=True).start()
    except BaseException:
        for fixture in fixtures:
            fixture.server_close()
        raise
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())

    def post(path, payload, token=None, method=None, tool=None):
        headers = {'Content-Type': 'application/json', 'Accept': 'application/json, text/event-stream'}
        if token:
            headers['Authorization'] = 'Bearer ' + token
        if method:
            headers.update({'Mcp-Protocol-Version': VERSION, 'Mcp-Method': method})
        if tool:
            headers['Mcp-Name'] = tool
        req = urllib.request.Request('http://127.0.0.1:6011' + path,
            data=json.dumps(payload).encode(), headers=headers)
        with opener.open(req, timeout=15) as response:
            return json.load(response)

    try:
        password = getpass.getpass('Clever bootstrap admin password: ')
        token = post('/auth/login', {'username': 'admin', 'password': password})['access_token']
        for port, tool in TOOLS.items():
            post('/gateways', {'name': tool, 'url': f'http://127.0.0.1:{port}/mcp',
                'transport': 'streamable-http', 'auth_type': 'open', 'visibility': 'public'}, token)
        deadline = time.monotonic() + 15
        while True:
            try:
                reply = post('/mcp', {'jsonrpc': '2.0', 'id': 1, 'method': 'tools/list',
                    'params': {'_meta': META}}, token, 'tools/list')
                names = {item.get('name') for item in reply.get('result', {}).get('tools', [])}
                if set(TOOLS.values()).issubset(names):
                    break
            except urllib.error.HTTPError as exc:
                if exc.code != 401:
                    raise
            if time.monotonic() >= deadline:
                raise RuntimeError('Both tools did not become visible within 15 seconds')
            time.sleep(.25)
        print('tools/list found:', ', '.join(TOOLS.values()))
        for rpc_id, fixture in enumerate(fixtures, start=2):
            tool = fixture.tool
            reply = post('/mcp', {'jsonrpc': '2.0', 'id': rpc_id, 'method': 'tools/call',
                'params': {'name': tool, 'arguments': {}, '_meta': META}}, token, 'tools/call', tool)
            result = reply.get('result', {})
            assert reply.get('id') == rpc_id and result.get('isError') is False, reply
            assert result.get('structuredContent', {}).get('source') == tool, reply
            assert ('/mcp', 'tools/call') in fixture.calls, fixture.calls
            print('tools/call:', result['structuredContent']['source'])
    finally:
        for fixture in fixtures:
            fixture.shutdown()
            fixture.server_close()


if __name__ == '__main__':
    main()

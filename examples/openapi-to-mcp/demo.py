#!/usr/bin/env python3
"""Import a local REST operation and invoke it as an MCP tool through Clever."""
import getpass
import http.server
import json
import threading
import time
import urllib.error
import urllib.request

VERSION = '2026-07-28'
TOOL = 'demo_inventory'
META = {'io.modelcontextprotocol/protocolVersion': VERSION,
        'io.modelcontextprotocol/clientCapabilities': {}}


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class RestApi(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        if self.path != '/inventory':
            self.send_error(404)
            return
        self.server.calls += 1
        raw = json.dumps({'item': 'notebook', 'available': True}).encode()
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)


def main():
    fixture = http.server.ThreadingHTTPServer(('127.0.0.1', 18083), RestApi)
    fixture.calls = 0
    threading.Thread(target=fixture.serve_forever, daemon=True).start()
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())

    def post(path, payload, token=None, method=None):
        headers = {'Content-Type': 'application/json', 'Accept': 'application/json, text/event-stream'}
        if token:
            headers['Authorization'] = 'Bearer ' + token
        if method:
            headers.update({'Mcp-Protocol-Version': VERSION, 'Mcp-Method': method})
            if method == 'tools/call':
                headers['Mcp-Name'] = TOOL
        req = urllib.request.Request('http://127.0.0.1:6011' + path,
            data=json.dumps(payload).encode(), headers=headers)
        with opener.open(req, timeout=15) as response:
            return json.load(response)

    try:
        password = getpass.getpass('Clever bootstrap admin password: ')
        session = post('/auth/login', {'username': 'admin', 'password': password})['access_token']
        spec = {'openapi': '3.0.3', 'info': {'title': 'Inventory demo', 'version': '1'},
            'servers': [{'url': 'http://127.0.0.1:18083'}], 'paths': {'/inventory': {'get': {
                'operationId': TOOL, 'responses': {'200': {'description': 'Inventory item',
                    'content': {'application/json': {'schema': {'type': 'object',
                        'properties': {'item': {'type': 'string'}, 'available': {'type': 'boolean'}},
                        'required': ['item', 'available']}}}}}}}}}
        post('/tools/import-openapi', spec, session)
        deadline = time.monotonic() + 15
        while True:
            try:
                reply = post('/mcp', {'jsonrpc': '2.0', 'id': 1, 'method': 'tools/list',
                    'params': {'_meta': META}}, session, 'tools/list')
                if any(t.get('name') == TOOL for t in reply.get('result', {}).get('tools', [])):
                    break
            except urllib.error.HTTPError as exc:
                if exc.code != 401:
                    raise
            if time.monotonic() >= deadline:
                raise RuntimeError('Imported tool did not become visible')
            time.sleep(.25)
        reply = post('/mcp', {'jsonrpc': '2.0', 'id': 2, 'method': 'tools/call',
            'params': {'name': TOOL, 'arguments': {}, '_meta': META}}, session, 'tools/call')
        result = reply.get('result', {})
        assert reply.get('id') == 2 and result.get('isError') is False, reply
        assert result.get('structuredContent') == {'item': 'notebook', 'available': True}, reply
        assert fixture.calls == 1, fixture.calls
        print('OpenAPI imported; MCP tool discovered:', TOOL)
        print('tools/call:', json.dumps(result['structuredContent']))
    finally:
        fixture.shutdown()
        fixture.server_close()


if __name__ == '__main__':
    main()

"""An OpenAPI inventory fixture and a read-only MCP client for the disposable demo."""
import http.server
import json
import os
import sys
import threading
import time
import urllib.error
import uuid

READ = 'check_inventory'
WRITE = 'reserve_item'
STOCK = {'item': 'notebook', 'available': 12, 'writes': 0}


class Inventory(http.server.BaseHTTPRequestHandler):
    """Only the fake inventory service can change the counters."""

    def log_message(self, *args):
        pass

    def do_GET(self):
        self.respond(False)

    def do_POST(self):
        self.respond(True)

    def respond(self, reserve):
        if self.path != '/inventory':
            self.send_error(404)
            return
        if reserve:
            self.server.writes += 1
        raw = json.dumps({**STOCK, 'available': max(0, STOCK['available'] - self.server.writes),
                          'writes': self.server.writes}).encode()
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)


def start():
    service = http.server.HTTPServer(('127.0.0.1', 0), Inventory)
    service.writes = 0
    threading.Thread(target=service.serve_forever, daemon=True).start()
    return service


def document(port):
    schema = {'type': 'object', 'properties': {
        'item': {'type': 'string'}, 'available': {'type': 'integer'}, 'writes': {'type': 'integer'}}}

    def operation(name):
        return {'operationId': name, 'responses': {'200': {
            'description': 'Notebook inventory', 'content': {'application/json': {'schema': schema}}}}}

    return {'openapi': '3.0.3', 'info': {'title': 'Notebook inventory', 'version': '1'},
            'servers': [{'url': f'http://127.0.0.1:{port}'}],
            'paths': {'/inventory': {'get': operation(READ), 'post': operation(WRITE)}}}


def provision(post, admin, port):
    # Both operations are real, enabled tools. Only the GET is associated with the reader.
    imported = post('/tools/import-openapi', {'spec': document(port), 'visibility': 'public'}, admin)
    tools = {t['name']: t['id'] for t in imported['tools'] if t['enabled']}
    if set(tools) != {READ, WRITE} or imported['created'] != 2:
        raise RuntimeError('Expected two enabled inventory tools')
    server = post('/servers', {
        'name': 'inventory-reader', 'visibility': 'public', 'associated_tools': [tools[READ]],
    }, admin)
    server_id = str(uuid.UUID(server['id']))
    workload = post('/workloads', {
        'name': 'inventory-agent', 'kind': 'agent', 'servers': [server_id],
        'permissions': ['servers.use', 'tools.read', 'tools.execute'],
    }, admin)
    if workload['all_servers'] is not False or workload['servers'] != [server_id]:
        raise RuntimeError('Unexpected workload scope')
    credential = post('/workloads/' + workload['id'] + '/credentials/issue-versioned',
                      {'name': 'reader', 'ttl_seconds': 3600, 'expected_version': workload['version']}, admin)
    return '/servers/' + server_id + '/mcp', credential['token']


def save_config(root, url, token):
    # The Inspector reads the short-lived workload token from a private file.
    # Never pass credentials in command-line arguments or container logs.
    server = {'url': url, 'type': 'http', 'headers': {'Authorization': 'Bearer ' + token}}
    config = {'mcpServers': {'inventory': server}}
    fd = os.open(root / 'inventory.json', os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, 'w') as stream:
        json.dump(config, stream)


def verify(post, meta, path, token, wait=False):
    def rpc(endpoint, name=None):
        method = 'tools/call' if name else 'tools/list'
        params = {'_meta': meta}
        if name:
            params.update(name=name, arguments={})
        payload = {'jsonrpc': '2.0', 'method': method, 'id': 3, 'params': params}
        reply = post(endpoint, payload, token, method)
        if (reply.get('jsonrpc') != '2.0' or reply.get('id') != 3
                or ('result' in reply) == ('error' in reply)):
            raise RuntimeError('Unexpected inventory response')
        return reply

    # Only retry discovery while the in-memory snapshot catches up. Never replay a call.
    deadline = time.monotonic() + 15
    while True:
        try:
            listing = rpc(path)
            result = listing.get('result', {})
            if not result.get('nextCursor') and [t['name'] for t in result.get('tools', [])] == [READ]:
                break
            raise RuntimeError('Reader must see exactly one inventory tool')
        except urllib.error.HTTPError as exc:
            if not wait or exc.code not in (401, 404) or time.monotonic() >= deadline:
                raise
            time.sleep(.25)

    def check_stock():
        result = rpc(path, READ).get('result', {})
        if result.get('isError') is not False or result.get('structuredContent') != STOCK:
            raise RuntimeError('Inventory check failed')
        return result['structuredContent']

    check_stock()
    denial = rpc(path, WRITE).get('error', {})
    if denial.get('code') != -32602 or denial.get('message') != 'Unknown tool: ' + WRITE:
        raise RuntimeError('Expected reserve_item to be excluded from the reader')
    try:
        rpc('/mcp', WRITE)
    except urllib.error.HTTPError as exc:
        if exc.code != 403:
            raise
    else:
        raise RuntimeError('Expected root MCP access to be forbidden')
    stock = check_stock()
    print('Reader tools/list: check_inventory')
    print('check_inventory:', json.dumps(stock))
    print('reserve_item: excluded (-32602) | root /mcp: HTTP 403 | inventory writes:', stock['writes'])


if __name__ == '__main__':
    import demo

    try:
        config = json.loads((demo.ROOT / 'inventory.json').read_text())['mcpServers']['inventory']
        server_id = str(uuid.UUID(config['url'].split('/')[-2]))
        token = config['headers']['Authorization'].removeprefix('Bearer ')
        verify(demo.post, demo.META, '/servers/' + server_id + '/mcp', token)
    except (KeyError, OSError, RuntimeError, ValueError):
        sys.exit('Inventory verification failed. Restart the disposable demo to renew its one-hour credential.')

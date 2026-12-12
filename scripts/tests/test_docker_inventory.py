"""Contracts for the read-only OpenAPI example in the Docker quickstart."""
import contextlib
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch
from urllib.error import HTTPError
from urllib.request import ProxyHandler, build_opener

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / 'examples/docker-quickstart/inventory.py'
SPEC = importlib.util.spec_from_file_location('docker_inventory', SCRIPT)
demo = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(demo)
SERVER = '8cc3a5fc-a809-4228-aed6-866af5efb702'
PATH = f'/servers/{SERVER}/mcp'


def reply(result):
    return {'jsonrpc': '2.0', 'id': 3, 'result': result}


LIST = reply({'tools': [{'name': 'check_inventory'}]})
READ = reply({'isError': False, 'structuredContent': {'item': 'notebook', 'available': 12, 'writes': 0}})
DENIED = {'jsonrpc': '2.0', 'id': 3, 'error': {'code': -32602, 'message': 'Unknown tool: reserve_item'}}


def forbidden(code=403):
    return HTTPError('http://127.0.0.1/mcp', code, 'error', {}, None)


class DockerInventoryTest(unittest.TestCase):
    def test_fixture_actually_changes_stock_on_post(self):
        service = demo.start()
        self.addCleanup(service.server_close)
        self.addCleanup(service.shutdown)
        client = build_opener(ProxyHandler({}))
        url = f'http://127.0.0.1:{service.server_port}/inventory'
        for body, available, writes in [(None, 12, 0), (b'{}', 11, 1), (None, 11, 1)]:
            with client.open(url, data=body, timeout=3) as response:
                self.assertEqual(json.load(response), {'item': 'notebook', 'available': available, 'writes': writes})

    def test_association_and_credential_scope(self):
        imported = {'created': 2, 'tools': [
            {'name': 'reserve_item', 'id': 'w', 'enabled': True},
            {'name': 'check_inventory', 'id': 'r', 'enabled': True}]}
        workload = {'id': 'worker', 'servers': [SERVER], 'all_servers': False, 'version': 7}
        post = Mock(side_effect=[imported, {'id': SERVER}, workload, {'token': 'reader'}])
        self.assertEqual(demo.provision(post, 'admin', 1234), (PATH, 'reader'))
        spec, server, agent, issue = [item.args[1] for item in post.call_args_list]
        self.assertEqual(spec['spec']['servers'], [{'url': 'http://127.0.0.1:1234'}])
        operations = spec['spec']['paths']['/inventory']
        self.assertEqual(operations['get']['operationId'], 'check_inventory')
        self.assertEqual(operations['post']['operationId'], 'reserve_item')
        self.assertEqual(server['associated_tools'], ['r'])
        self.assertEqual(agent['servers'], [SERVER])
        self.assertEqual(set(agent['permissions']), {'servers.use', 'tools.read', 'tools.execute'})
        self.assertEqual(issue, {'name': 'reader', 'ttl_seconds': 3600, 'expected_version': 7})
        for incorrect in (dict(workload, all_servers=True), dict(workload, servers=[])):
            post = Mock(side_effect=[imported, {'id': SERVER}, incorrect])
            with self.assertRaises(RuntimeError):
                demo.provision(post, 'admin', 1234)
            self.assertEqual(post.call_count, 3)

    def test_reader_uses_one_token_and_checks_both_denials_then_reads_again(self):
        post = Mock(side_effect=[forbidden(404), LIST, READ, DENIED, forbidden(), READ])
        with patch.object(demo.time, 'sleep'), contextlib.redirect_stdout(io.StringIO()) as output:
            demo.verify(post, {}, PATH, 'reader-secret', wait=True)
        self.assertNotIn('reader-secret', output.getvalue())
        self.assertIn('inventory writes: 0', output.getvalue())
        requests = [item.args for item in post.call_args_list]
        self.assertEqual([args[0] for args in requests], [PATH] * 4 + ['/mcp', PATH])
        self.assertEqual([args[1]['params'].get('name') for args in requests],
                         [None, None, 'check_inventory', 'reserve_item', 'reserve_item', 'check_inventory'])
        self.assertTrue(all(args[2] == 'reader-secret' for args in requests))

    def test_misleading_success_and_ambiguous_failures_are_rejected_without_replay(self):
        cases = [
            [reply({'tools': [{'name': 'check_inventory'}, {'name': 'reserve_item'}]})],
            [dict(LIST, id=42)], [dict(LIST, error=DENIED['error'])],
            [LIST, READ, forbidden(401)], [LIST, READ, READ], [LIST, READ, DENIED, READ],
            [LIST, READ, DENIED, forbidden(401)], [LIST, READ, DENIED, forbidden(), reply({
                'isError': False, 'structuredContent': dict(demo.STOCK, writes=1)})],
        ]
        for responses in cases:
            with self.subTest(requests=len(responses)):
                post = Mock(side_effect=responses)
                with self.assertRaises((RuntimeError, HTTPError)):
                    demo.verify(post, {}, PATH, 'reader', wait=True)
                self.assertEqual(post.call_count, len(responses))

    def test_private_inspector_config_cannot_overwrite_existing_file(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            demo.save_config(root, 'http://127.0.0.1:6011' + PATH, 'reader')
            path = root / 'inventory.json'
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            with self.assertRaises(FileExistsError):
                demo.save_config(root, 'unused', 'other')
            server = json.loads(path.read_text())['mcpServers']['inventory']
            self.assertEqual(server['headers'], {'Authorization': 'Bearer reader'})
            self.assertEqual(server['url'], 'http://127.0.0.1:6011' + PATH)

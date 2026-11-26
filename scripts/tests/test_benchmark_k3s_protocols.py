import argparse
import asyncio
import http.server
import importlib.util
import json
import os
import shutil
import ssl
import subprocess
import sys
import tempfile
import threading
import types
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from benchmark_k3s_protocols import run, validate_fixture, validate_metrics_url


class K3sProtocolBenchmarkTest(unittest.TestCase):
    def test_metrics_must_use_an_approved_direct_pod_ip(self):
        validate_metrics_url('https://10.42.1.2:8080/metrics', ['10.42.1.2'])
        for raw, approved in [
            ('https://10.42.1.2:8080/metrics', ['10.42.1.3']),
            ('http://10.42.1.2:8080/metrics', ['10.42.1.2']),
            ('https://pod.example:8080/metrics', ['pod.example']),
            ('https://127.0.0.1:8080/metrics', ['127.0.0.1']),
            ('https://10.42.1.2:8080/metrics?other=1', ['10.42.1.2']),
        ]:
            with self.subTest(raw=raw), self.assertRaises(ValueError):
                validate_metrics_url(raw, approved)

    def test_fixture_result_is_semantically_verified(self):
        data = json.dumps({'result': {'tools': [{'name': 'expected'}]}}).encode()
        self.assertTrue(validate_fixture(data, 'tools/list', 'expected', None))
        self.assertFalse(validate_fixture(data, 'tools/list', 'different', None))
        data = json.dumps({'result': {'content': [{'type': 'text', 'text': 'expected payload'}]}}).encode()
        self.assertTrue(validate_fixture(data, 'tools/call', 'expected', 'expected payload'))
        self.assertFalse(validate_fixture(data, 'tools/call', 'expected', 'wrong'))

    def test_rejects_unapproved_host_and_inadequate_warmup_before_network(self):
        args = argparse.Namespace(url='https://10.42.1.2:8080/mcp', approved_host='10.42.1.3',
                                  requests=10, warmup=2, concurrency=2, timeout=1,
                                  run_timeout=30, method='tools/list', tool='fixture',
                                  expected_tool_text=None, protocol='h1', ca_file='/missing',
                                  metrics_url=[], approved_metrics_host=[], pid=None)
        with patch.dict(os.environ, {'CLEVER_MCP_BENCH_TOKEN': 'test'}):
            with self.assertRaises(ValueError):
                asyncio.run(run(args))
            args.approved_host = '10.42.1.2'
            args.warmup = 1
            with self.assertRaises(ValueError):
                asyncio.run(run(args))

    def test_warmup_is_excluded_from_replica_counter_barriers(self):
        counters = [0, 0]
        snapshots = []

        class Response:
            def __init__(self, status, payload):
                self.status_code = status
                self.http_version = 'HTTP/1.1'
                self.headers = {'content-type': 'application/json'}
                self.payload = payload

            async def __aenter__(self): return self
            async def __aexit__(self, *args): return False
            async def aiter_bytes(self): yield self.payload

        class Client:
            def __init__(self, **kwargs): pass
            async def __aenter__(self): return self
            async def __aexit__(self, *args): return False

            def stream(self, method, url, **kwargs):
                if method == 'GET':
                    index = 0 if '10.42.0.1' in url else 1
                    snapshots.append(counters[index])
                    raw = ('# TYPE clever_mcp_requests_total counter\n'
                           'clever_mcp_requests_total{method="tools/list",outcome="success"} '
                           + str(counters[index]) + '\n').encode()
                    return Response(200, raw)
                request = json.loads(kwargs['content'])
                index = (sum(counters)) % 2
                counters[index] += 1
                raw = json.dumps({'jsonrpc': '2.0', 'id': request['id'],
                                  'result': {'tools': [{'name': 'fixture'}]}}).encode()
                return Response(200, raw)

        modules = {'httpx': types.SimpleNamespace(AsyncClient=Client)}
        for name in ('aioquic', 'aioquic.asyncio', 'aioquic.asyncio.client',
                     'aioquic.asyncio.protocol', 'aioquic.h3', 'aioquic.h3.connection',
                     'aioquic.h3.events', 'aioquic.quic', 'aioquic.quic.configuration',
                     'aioquic.quic.events'):
            modules[name] = types.ModuleType(name)
        modules['aioquic.asyncio.client'].connect = object
        modules['aioquic.asyncio.protocol'].QuicConnectionProtocol = object
        modules['aioquic.h3.connection'].H3Connection = object
        modules['aioquic.h3.events'].DataReceived = object
        modules['aioquic.h3.events'].HeadersReceived = object
        modules['aioquic.quic.configuration'].QuicConfiguration = object
        modules['aioquic.quic.events'].ConnectionTerminated = object
        modules['aioquic.quic.events'].ProtocolNegotiated = object
        args = argparse.Namespace(url='https://10.42.2.1:8080/mcp', approved_host='10.42.2.1',
                                  requests=6, warmup=2, concurrency=2, timeout=1,
                                  run_timeout=30, method='tools/list', tool='fixture',
                                  expected_tool_text=None, protocol='h1', ca_file=__file__,
                                  metrics_url=['https://10.42.0.1:8080/metrics',
                                               'https://10.42.0.2:8080/metrics'],
                                  approved_metrics_host=['10.42.0.1', '10.42.0.2'], pid=None)
        with patch.dict(sys.modules, modules), patch.dict(os.environ, {
                'CLEVER_MCP_BENCH_TOKEN': 'test', 'CLEVER_MCP_BENCH_ADMIN_TOKEN': 'test-admin'}):
            result = asyncio.run(run(args))
        self.assertEqual(snapshots, [1, 1, 4, 4])
        self.assertEqual(result['replica_mcp_request_counts'], [3, 3])
        self.assertIn('outcome="success"} 1', result['replica_metric_snapshots'][0]['before'])
        self.assertIn('outcome="success"} 4', result['replica_metric_snapshots'][0]['after'])
        self.assertEqual(result['negotiated_protocol_counts'], {'h1': 6})
        self.assertEqual(result['warmup_protocol_counts'], {'h1': 2})
        self.assertTrue(result['replica_evidence_valid'])
        self.assertEqual(result['errors'], 0)
        counters[:] = [0, 0]
        args.protocol = 'h2'
        with patch.dict(sys.modules, modules), patch.dict(os.environ, {
                'CLEVER_MCP_BENCH_TOKEN': 'test', 'CLEVER_MCP_BENCH_ADMIN_TOKEN': 'test-admin'}):
            mismatch = asyncio.run(run(args))
        self.assertEqual(mismatch['negotiated_protocol_counts'], {'h1': 6})
        self.assertEqual(mismatch['warmup_protocol_counts'], {'h1': 2})
        self.assertEqual(mismatch['error_kinds'], {'protocol_negotiation_mismatch': 6})
        self.assertEqual(mismatch['warmup_error_kinds'], {'protocol_negotiation_mismatch': 2})
        self.assertFalse(mismatch['replica_evidence_valid'])

    @unittest.skipUnless(importlib.util.find_spec('httpx') and shutil.which('openssl'),
                         'httpx and openssl are required for loopback TLS regression')
    def test_server_connection_close_does_not_claim_persistent_connections(self):
        class Server(http.server.ThreadingHTTPServer):
            def __init__(self, *args):
                self.connections = 0
                self.requests_seen = 0
                self.guard = threading.Lock()
                super().__init__(*args)

            def get_request(self):
                request = super().get_request()
                with self.guard: self.connections += 1
                return request

        class Handler(http.server.BaseHTTPRequestHandler):
            protocol_version = 'HTTP/1.1'
            def answer(self, body, ctype):
                self.send_response(200)
                self.send_header('Content-Type', ctype)
                self.send_header('Content-Length', str(len(body)))
                self.send_header('Connection', 'close')
                self.end_headers()
                self.wfile.write(body)
                self.close_connection = True

            def do_POST(self):
                request = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
                with self.server.guard: self.server.requests_seen += 1
                body = json.dumps({'jsonrpc': '2.0', 'id': request['id'],
                                   'result': {'tools': [{'name': 'fixture'}]}}).encode()
                self.answer(body, 'application/json')

            def do_GET(self):
                with self.server.guard: count = self.server.requests_seen
                body = ('# TYPE clever_mcp_requests_total counter\n'
                        'clever_mcp_requests_total{method="tools/list",outcome="success"} '
                        + str(count) + '\n').encode()
                self.answer(body, 'text/plain')

            def log_message(self, *args): pass

        modules = {}
        for name in ('aioquic', 'aioquic.asyncio', 'aioquic.asyncio.client',
                     'aioquic.asyncio.protocol', 'aioquic.h3', 'aioquic.h3.connection',
                     'aioquic.h3.events', 'aioquic.quic', 'aioquic.quic.configuration',
                     'aioquic.quic.events'):
            modules[name] = types.ModuleType(name)
        modules['aioquic.asyncio.client'].connect = object
        modules['aioquic.asyncio.protocol'].QuicConnectionProtocol = object
        modules['aioquic.h3.connection'].H3Connection = object
        modules['aioquic.h3.events'].DataReceived = object
        modules['aioquic.h3.events'].HeadersReceived = object
        modules['aioquic.quic.configuration'].QuicConfiguration = object
        modules['aioquic.quic.events'].ConnectionTerminated = object
        modules['aioquic.quic.events'].ProtocolNegotiated = object
        with tempfile.TemporaryDirectory() as tmp:
            cert, key = str(Path(tmp) / 'cert.pem'), str(Path(tmp) / 'key.pem')
            subprocess.run(['openssl', 'req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '1',
                            '-keyout', key, '-out', cert, '-subj', '/CN=127.0.0.1',
                            '-addext', 'subjectAltName=IP:127.0.0.1'],
                           check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            server = Server(('127.0.0.1', 0), Handler)
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            context.load_cert_chain(cert, key)
            server.socket = context.wrap_socket(server.socket, server_side=True)
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            port = server.server_address[1]
            args = argparse.Namespace(url=f'https://127.0.0.1:{port}/mcp', approved_host='127.0.0.1',
                                      requests=6, warmup=2, concurrency=2, timeout=2,
                                      run_timeout=30, method='tools/list', tool='fixture',
                                      expected_tool_text=None, protocol='h1', ca_file=cert,
                                      metrics_url=[f'https://127.0.0.1:{port}/metrics'],
                                      approved_metrics_host=['127.0.0.1'])
            try:
                with patch.dict(sys.modules, modules), patch.dict(os.environ, {
                        'CLEVER_MCP_BENCH_TOKEN': 'test', 'CLEVER_MCP_BENCH_ADMIN_TOKEN': 'test-admin'}), \
                        patch('benchmark_k3s_protocols.validate_metrics_url'):
                    result = asyncio.run(run(args))
                self.assertEqual(result['connection'], 'worker_client_reuse')
                self.assertEqual(result['negotiated_protocol_counts'], {'h1': 6})
                self.assertEqual(result['errors'], 0)
                self.assertGreaterEqual(server.connections, 8)
                self.assertTrue(any('reconnects were not measured' in text for text in result['limitations']))
            finally:
                server.shutdown()
                server.server_close()
                thread.join(timeout=5)


if __name__ == '__main__':
    unittest.main()

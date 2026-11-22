import argparse
import gzip
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
import json
import multiprocessing
import os
from pathlib import Path
import shutil
import socketserver
import ssl
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from benchmark_mcp_protocols import benchmark_endpoint, run, run_parallel, safe_failure_kind


class BenchmarkEndpointTest(unittest.TestCase):
    def test_unknown_error_codes_use_a_bounded_category(self):
        kinds = {safe_failure_kind(200, json.dumps({'error': {'code': code}}).encode())
                 for code in range(1000)}
        self.assertEqual(kinds, {'jsonrpc_other'})

    def test_cleartext_is_limited_to_the_approved_endpoint_and_not_http3(self):
        self.assertEqual(benchmark_endpoint('http://127.0.0.1:8080/mcp', None, 'h1'), ('127.0.0.1', 8080))
        self.assertEqual(benchmark_endpoint('http://gateway.test:8080/mcp', 'gateway.test', 'h2'),
                         ('gateway.test', 8080))
        for url, approved, protocol in [
            ('http://127.0.0.1:8080/mcp', None, 'h3'),
            ('http://gateway.test:8080/mcp', None, 'h2'),
            ('http://user@gateway.test:8080/mcp', 'gateway.test', 'h1'),
            ('http://gateway.test:8080/other', 'gateway.test', 'h1'),
            ('http://gateway.test:8080/mcp?secret=x', 'gateway.test', 'h1'),
        ]:
            with self.assertRaises(ValueError):
                benchmark_endpoint(url, approved, protocol)

    def test_failed_worker_aborts_without_stranding_processes(self):
        before = {child.pid for child in multiprocessing.active_children()}
        args = argparse.Namespace(url='http://127.0.0.1:1/mcp', approved_host=None,
                                  requests=4, warmup=2, concurrency=2, processes=2,
                                  timeout=1, method='tools/list', tool=None, protocol='h1',
                                  ca_file=None, pid=None, raw_out=None, progress_every=0)
        with patch.dict(os.environ, {'CLEVER_MCP_BENCH_TOKEN': ''}):
            with self.assertRaisesRegex(RuntimeError, 'benchmark worker failed: ValueError'):
                run_parallel(args)
        self.assertEqual({child.pid for child in multiprocessing.active_children()} - before, set())


@unittest.skipUnless(importlib.util.find_spec('httpx') and importlib.util.find_spec('aioquic')
                     and importlib.util.find_spec('h2'), 'benchmark dependencies unavailable')
class CleartextHttp2BenchmarkTest(unittest.TestCase):
    def test_h2c_timeout_resets_stream_without_resending(self):
        import asyncio
        import h2.config
        import h2.connection
        import h2.events

        class Handler(socketserver.BaseRequestHandler):
            observed, resets = [], []

            def handle(self):
                conn = h2.connection.H2Connection(config=h2.config.H2Configuration(
                    client_side=False, header_encoding='utf-8'))
                conn.initiate_connection()
                self.request.sendall(conn.data_to_send())
                bodies = {}
                while data := self.request.recv(65536):
                    for event in conn.receive_data(data):
                        if isinstance(event, h2.events.RequestReceived): bodies[event.stream_id] = bytearray()
                        if isinstance(event, h2.events.DataReceived):
                            bodies[event.stream_id].extend(event.data)
                            conn.acknowledge_received_data(event.flow_controlled_length, event.stream_id)
                        if isinstance(event, h2.events.StreamReset): Handler.resets.append(event.stream_id)
                        if isinstance(event, h2.events.StreamEnded):
                            request = json.loads(bodies.pop(event.stream_id))
                            Handler.observed.append(request['id'])
                            if request['id'] == 1: continue
                            body = json.dumps({'jsonrpc': '2.0', 'id': request['id'],
                                               'result': {'tools': []}}).encode()
                            conn.send_headers(event.stream_id, [(':status', '200'),
                                                               ('content-type', 'application/json')])
                            conn.send_data(event.stream_id, body, end_stream=True)
                    self.request.sendall(conn.data_to_send())

        class Server(socketserver.ThreadingTCPServer):
            daemon_threads = True

        with Server(('127.0.0.1', 0), Handler) as server:
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                args = argparse.Namespace(url=f'http://127.0.0.1:{server.server_address[1]}/mcp',
                                          approved_host=None, requests=2, warmup=0, concurrency=1,
                                          timeout=.3, method='tools/list', tool=None, protocol='h2',
                                          ca_file=None, pid=None, raw_out=None, progress_every=0)
                with patch.dict(os.environ, {'CLEVER_MCP_BENCH_TOKEN': 'synthetic-test-token'}):
                    result = asyncio.run(run(args))
                self.assertEqual((result['successes'], result['errors']), (1, 1))
                self.assertEqual(Handler.observed, [1, 2])
                self.assertEqual(len(Handler.resets), 1)
            finally:
                server.shutdown()
                thread.join(timeout=5)

    def test_h2c_prior_knowledge_with_parallel_clients(self):
        import h2.config
        import h2.connection
        import h2.events

        class Handler(socketserver.BaseRequestHandler):
            def handle(self):
                conn = h2.connection.H2Connection(config=h2.config.H2Configuration(
                    client_side=False, header_encoding='utf-8'))
                conn.initiate_connection()
                self.request.sendall(conn.data_to_send())
                bodies = {}
                pending = {}
                while data := self.request.recv(65536):
                    for event in conn.receive_data(data):
                        if isinstance(event, h2.events.RequestReceived):
                            bodies[event.stream_id] = bytearray()
                        if isinstance(event, h2.events.DataReceived):
                            bodies[event.stream_id].extend(event.data)
                            conn.acknowledge_received_data(event.flow_controlled_length, event.stream_id)
                        if isinstance(event, h2.events.StreamEnded):
                            request = json.loads(bodies.pop(event.stream_id))
                            response = json.dumps({'jsonrpc': '2.0', 'id': request['id'],
                                                   'result': {'tools': [], 'padding': 'x' * 80000}}).encode()
                            conn.send_headers(event.stream_id, [(':status', '200'),
                                                               ('content-type', 'application/json')])
                            pending[event.stream_id] = (response, 0)
                    for stream in list(pending):
                        response, offset = pending[stream]
                        while offset < len(response):
                            size = min(len(response) - offset, conn.max_outbound_frame_size,
                                       conn.local_flow_control_window(stream))
                            if size <= 0: break
                            end = offset + size
                            conn.send_data(stream, response[offset:end], end_stream=end == len(response))
                            offset = end
                        if offset == len(response): del pending[stream]
                        else: pending[stream] = (response, offset)
                    self.request.sendall(conn.data_to_send())

        class Server(socketserver.ThreadingTCPServer):
            allow_reuse_address = True
            daemon_threads = True

        with Server(('127.0.0.1', 0), Handler) as server:
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                args = argparse.Namespace(url=f'http://127.0.0.1:{server.server_address[1]}/mcp',
                                          approved_host=None, requests=21, warmup=3, concurrency=3,
                                          processes=2, timeout=5, method='tools/list', tool=None,
                                          protocol='h2', ca_file=None, pid=None, raw_out=None, progress_every=0)
                with patch.dict(os.environ, {'CLEVER_MCP_BENCH_TOKEN': 'synthetic-test-token'}):
                    result = run_parallel(args)
                self.assertEqual((result['requests'], result['successes'], result['errors']), (21, 21, 0))
                self.assertEqual((result['warmup'], result['warmup_errors']), (3, 0))
                self.assertEqual((result['transport_security'], result['http2_mode']), ('cleartext', 'prior_knowledge'))
            finally:
                server.shutdown()
                thread.join(timeout=5)


@unittest.skipUnless(shutil.which('openssl') and importlib.util.find_spec('httpx')
                     and importlib.util.find_spec('aioquic'), 'TLS benchmark dependencies unavailable')
class ParallelProtocolBenchmarkTest(unittest.TestCase):
    def test_parallel_clients_validate_responses_and_combine_signed_samples(self):
        class Handler(BaseHTTPRequestHandler):
            protocol_version = 'HTTP/1.1'
            warmups_completed = 0
            premature_measurement = False
            lock = threading.Lock()

            def do_POST(self):
                request = json.loads(self.rfile.read(int(self.headers['content-length'])))
                request_id = request['id']
                first = not hasattr(self, '_warmed')
                if first:
                    self._warmed = True
                    # Stagger startup so that starting measurement before all clients
                    # finish warmup is observable at the real HTTP boundary.
                    with Handler.lock:
                        delay = Handler.warmups_completed == 0
                    if delay: time.sleep(.2)
                    with Handler.lock: Handler.warmups_completed += 1
                else:
                    with Handler.lock:
                        if Handler.warmups_completed != 2: Handler.premature_measurement = True
                result = {'jsonrpc': '2.0', 'id': request_id, 'result': {'tools': []}}
                if not first and request_id % 2 == 0:
                    result = {'jsonrpc': '2.0', 'id': request_id, 'error': {'code': -32603, 'message': 'private'}}
                body = json.dumps(result).encode()
                self.send_response(200)
                self.send_header('Content-Type', 'application/json')
                self.send_header('Content-Length', str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        with tempfile.TemporaryDirectory() as directory:
            key, cert = Path(directory) / 'key.pem', Path(directory) / 'cert.pem'
            subprocess.run(['openssl', 'req', '-x509', '-newkey', 'rsa:2048', '-nodes',
                            '-keyout', str(key), '-out', str(cert), '-days', '1',
                            '-subj', '/CN=localhost', '-addext', 'subjectAltName=IP:127.0.0.1'],
                           check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            context.load_cert_chain(cert, key)
            server.socket = context.wrap_socket(server.socket, server_side=True)
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                output = Path(directory) / 'samples.gz'
                args = argparse.Namespace(url=f'https://127.0.0.1:{server.server_port}/mcp',
                                          approved_host=None, requests=40, warmup=2, concurrency=2,
                                          processes=2, timeout=5, method='tools/list', tool=None,
                                          protocol='h1', ca_file=str(cert), pid=None,
                                          raw_out=str(output), progress_every=0)
                with patch.dict(os.environ, {'CLEVER_MCP_BENCH_TOKEN': 'synthetic-test-token'}):
                    result = run_parallel(args)
                samples = struct.unpack('<40q', gzip.decompress(output.read_bytes()))
                self.assertEqual((result['requests'], result['successes'], result['errors']), (40, 20, 20))
                self.assertEqual((result['warmup'], result['warmup_errors']), (2, 0))
                self.assertEqual(result['transport_security'], 'tls')
                self.assertEqual(result['error_kinds'], {'jsonrpc_-32603:other': 20})
                self.assertEqual(sum(value > 0 for value in samples), 20)
                self.assertEqual(sum(value < 0 for value in samples), 20)
                self.assertGreater(result['elapsed_seconds'], 0)
                self.assertEqual(len(result['client']['process_cpu_percent_mean']), 2)
                self.assertEqual(len(result['client']['process_peak_rss_kib']), 2)
                self.assertNotIn('private', json.dumps(result))
                self.assertFalse(Handler.premature_measurement)
            finally:
                server.shutdown()
                server.server_close()
                thread.join(timeout=5)


if __name__ == '__main__':
    unittest.main()

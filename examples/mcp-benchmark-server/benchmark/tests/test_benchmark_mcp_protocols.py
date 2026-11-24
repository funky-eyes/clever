import argparse
import asyncio
from array import array
from collections import Counter
from contextlib import redirect_stderr
import gzip
import hashlib
import io
import json
import os
from pathlib import Path
import struct
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from benchmark_mcp_protocols import percentile, record_failure, run, safe_failure_kind, save_samples, valid_result


class ProtocolBenchmarkTest(unittest.TestCase):
    def test_correct_tool_result_and_correlated_id_are_required(self):
        value = {"jsonrpc": "2.0", "id": 7, "result": {"resultType": "complete", "isError": False,
                 "content": [{"type": "text", "text": "ok"}]}}
        payload = json.dumps(value).encode()
        self.assertTrue(valid_result(200, "application/json; charset=utf-8", payload, 7, "tools/call"))
        self.assertFalse(valid_result(200, "application/json", payload, 8, "tools/call"))
        self.assertFalse(valid_result(200, "text/html", payload, 7, "tools/call"))
        self.assertFalse(valid_result(200, "application/json", payload[:-1], 7, "tools/call"))
        self.assertFalse(valid_result(200, "application/json", payload.replace(b'"id": 7', b'"id": 7, "id": 7'), 7, "tools/call"))
        value['result']['content'][0]['text'] = 'unexpected'
        self.assertFalse(valid_result(200, "application/json", json.dumps(value).encode(), 7, "tools/call"))
        value['result']['isError'] = True
        self.assertFalse(valid_result(200, "application/json", json.dumps(value).encode(), 7, "tools/call"))

    def test_percentiles_and_raw_samples_are_reproducible(self):
        self.assertIsNone(percentile([], .99))
        self.assertEqual(percentile([4, 1, 3, 2], .95), 4)
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / 'samples.gz'
            digest = save_samples(path, array('q', [10, -20, 30]))
            self.assertEqual(digest, hashlib.sha256(path.read_bytes()).hexdigest())
            self.assertEqual(struct.unpack('<qqq', gzip.decompress(path.read_bytes())), (10, -20, 30))

    def test_failure_categories_do_not_echo_upstream_messages(self):
        self.assertEqual(safe_failure_kind(200, b'{"error":{"code":-32603,"message":"secret"}}'),
                         'jsonrpc_-32603:other')
        self.assertEqual(safe_failure_kind(200, b'{"result":{"isError":true}}'), 'tool_error')

    def test_failure_diagnostics_are_bounded_and_do_not_echo_response_data(self):
        errors = Counter()
        output = io.StringIO()
        category = safe_failure_kind(200, b'{"error":{"code":-32603,"message":"sensitive-token"}}')
        with redirect_stderr(output):
            for _ in range(5):
                record_failure(errors, category, False)
        self.assertEqual(errors[category], 5)
        self.assertEqual(len(output.getvalue().splitlines()), 3)
        self.assertIn('phase=measurement kind=jsonrpc_-32603:other', output.getvalue())
        self.assertNotIn('sensitive-token', output.getvalue())

    def test_unapproved_target_and_overlarge_run_are_rejected(self):
        base = dict(url='https://127.0.0.1:1234/mcp', approved_host=None, requests=10, warmup=1,
                    concurrency=2, timeout=1, method='tools/list', tool=None,
                    protocol='h1', ca_file='/nonexistent', pid=None, raw_out=None)
        with self.assertRaises(Exception):
            asyncio.run(run(argparse.Namespace(**{**base, 'url': 'https://example.com:443/mcp'})))
        with self.assertRaises(ValueError):
            asyncio.run(run(argparse.Namespace(**{**base, 'requests': 1000001})))

    def test_warmup_can_exceed_one_request_timeout_but_stalled_request_fails(self):
        async def exercise(delay, warmup):
            async def serve(reader, writer):
                try:
                    while True:
                        head = await reader.readuntil(b'\r\n\r\n')
                        fields = head.decode('ascii').split('\r\n')
                        length = next(int(line.split(':', 1)[1]) for line in fields
                                      if line.lower().startswith('content-length:'))
                        request = json.loads(await reader.readexactly(length))
                        await asyncio.sleep(delay)
                        payload = json.dumps({'jsonrpc': '2.0', 'id': request['id'],
                                              'result': {'tools': []}}).encode()
                        writer.write(b'HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n'
                                     + b'Content-Length: ' + str(len(payload)).encode()
                                     + b'\r\n\r\n' + payload)
                        await writer.drain()
                except (asyncio.IncompleteReadError, ConnectionError):
                    pass
                finally:
                    writer.close()

            server = await asyncio.start_server(serve, '127.0.0.1', 0)
            port = server.sockets[0].getsockname()[1]
            args = argparse.Namespace(url='http://127.0.0.1:%d/mcp' % port, approved_host=None,
                                      requests=1, warmup=warmup, concurrency=1, timeout=.2,
                                      method='tools/list', tool=None, protocol='h1', ca_file=None,
                                      pid=None, raw_out=None, progress_every=0)
            try:
                with patch.dict(os.environ, {'CLEVER_MCP_BENCH_TOKEN': 'test-token'}):
                    return await run(args)
            finally:
                server.close()
                await server.wait_closed()

        self.assertEqual(asyncio.run(exercise(.08, 4))['successes'], 1)
        with self.assertRaisesRegex(RuntimeError, 'warmup failed'):
            asyncio.run(exercise(1, 1))


if __name__ == '__main__':
    unittest.main()

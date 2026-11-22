import argparse
import asyncio
from array import array
import gzip
import hashlib
import json
from pathlib import Path
import struct
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from benchmark_mcp_protocols import percentile, run, safe_failure_kind, save_samples, valid_result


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

    def test_unapproved_target_and_overlarge_run_are_rejected(self):
        base = dict(url='https://127.0.0.1:1234/mcp', approved_host=None, requests=10, warmup=1,
                    concurrency=2, timeout=1, method='tools/list', tool=None,
                    protocol='h1', ca_file='/nonexistent', pid=None, raw_out=None)
        with self.assertRaises(Exception):
            asyncio.run(run(argparse.Namespace(**{**base, 'url': 'https://example.com:443/mcp'})))
        with self.assertRaises(ValueError):
            asyncio.run(run(argparse.Namespace(**{**base, 'requests': 1000001})))


if __name__ == '__main__':
    unittest.main()

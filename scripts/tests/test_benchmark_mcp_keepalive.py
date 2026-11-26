import json
import pathlib
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1]))
import benchmark_mcp_keepalive as bench


class Response:
    status = 200

    def __init__(self, request_id):
        self.request_id = request_id

    def getheader(self, name, default=''):
        return 'application/json'

    def read(self, limit):
        return json.dumps({'jsonrpc': '2.0', 'id': self.request_id,
                           'result': {'tools': []}}).encode()


class Connection:
    created = 0

    def __init__(self, *args, **kwargs):
        type(self).created += 1
        self.request_id = None

    def request(self, method, path, body, headers):
        self.request_id = json.loads(body)['id']

    def getresponse(self):
        return Response(self.request_id)

    def close(self):
        pass


class FailedResponse(Response):
    status = 503


class FailedConnection(Connection):
    def getresponse(self):
        return FailedResponse(self.request_id)


class BenchmarkMcpKeepaliveTest(unittest.TestCase):
    def test_tail_percentile_uses_nearest_rank(self):
        self.assertEqual(9990, bench.percentile(list(range(1, 10_001)), .999))
        self.assertIsNone(bench.percentile([], .999))

    def test_error_classification_excludes_messages_and_secrets(self):
        self.assertEqual('jsonrpc_-32003', bench.failure_kind(200, b'{"error":{"code":-32003,"message":"secret"}}'))
        self.assertEqual('tool_error', bench.failure_kind(200, b'{"result":{"isError":true}}'))
        self.assertEqual('invalid_mcp_response', bench.failure_kind(200, b'not json'))

    @patch.object(bench.http.client, 'HTTPSConnection', Connection)
    def test_connection_modes_and_redacted_results(self):
        Connection.created = 0
        result = bench.run('https://127.0.0.1:8888/mcp', 'test-secret', 'tools/list', None,
                           40, 4, 4, 1, None, False, None)
        self.assertEqual((40, 0, 0), (result['successes'], result['errors'], result['warmup_errors']))
        self.assertEqual(8, Connection.created)
        self.assertNotIn('test-secret', json.dumps(result))
        Connection.created = 0
        result = bench.run('https://127.0.0.1:8888/mcp', 'test-secret', 'tools/list', None,
                           40, 4, 4, 1, None, True, None)
        self.assertEqual(44, Connection.created)
        self.assertEqual(0, result['errors'])

    @patch.object(bench.http.client, 'HTTPSConnection', FailedConnection)
    def test_failure_status_is_counted_without_response_contents(self):
        result = bench.run('https://127.0.0.1:8888/mcp', 'test-secret', 'tools/list', None,
                           8, 2, 2, 1, None, False, None)
        self.assertEqual(8, result['errors'])
        self.assertEqual({'http_503': 8}, result['error_kinds'])
        self.assertEqual({'http_503': 2}, result['warmup_error_kinds'])
        self.assertIsNone(result['latency_ms']['p999'])
        self.assertNotIn('test-secret', json.dumps(result))

    def test_rejects_non_loopback_endpoint(self):
        with self.assertRaises(ValueError):
            bench.run('https://example.com:443/mcp', 'x', 'tools/list', None,
                      1, 0, 1, 1, None, False, None)


if __name__ == '__main__':
    unittest.main()

import http.client
import sys
import threading
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from benchmark_jvm_snapshot import BenchmarkHandler, BenchmarkHttp10CloseHandler, BenchmarkUpstream


class BenchmarkFixtureTest(unittest.TestCase):
    def exercise(self, handler, tcp_nodelay=False):
        server = BenchmarkUpstream(('127.0.0.1', 0), handler, tcp_nodelay=tcp_nodelay)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        client = http.client.HTTPConnection('127.0.0.1', server.server_port, timeout=3)
        try:
            client.request('GET', '/ha-payload.json')
            first = client.getresponse()
            first.read()
            self.assertEqual(first.status, 200)
            first_socket = client.sock
            client.request('GET', '/ha-payload.json')
            second = client.getresponse()
            second.read()
            self.assertEqual(second.status, 200)
            return first.version, first.getheader('connection'), first_socket, client.sock
        finally:
            client.close()
            server.shutdown()
            thread.join(timeout=3)
            server.server_close()

    def test_http11_reuses_connection(self):
        version, connection, first_socket, second_socket = self.exercise(BenchmarkHandler, True)
        self.assertEqual(version, 11)
        self.assertIsNone(connection)
        self.assertIs(first_socket, second_socket)

    def test_http10_close_header_explicit(self):
        version, connection, first_socket, second_socket = self.exercise(BenchmarkHttp10CloseHandler)
        self.assertEqual(version, 10)
        self.assertEqual(connection, 'close')
        self.assertIsNone(first_socket)
        self.assertIsNone(second_socket)


if __name__ == '__main__':
    unittest.main()

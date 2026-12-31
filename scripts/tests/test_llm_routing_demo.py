"""The routing demo must wait for a fresh caller without replaying inference."""
import importlib.util
import io
import json
from pathlib import Path
from unittest import TestCase, mock
from urllib.error import HTTPError
from urllib.parse import urlsplit

SCRIPT = Path(__file__).resolve().parents[2] / "examples/llm-routing/demo.py"
spec = importlib.util.spec_from_file_location("routing_demo", SCRIPT)
demo = importlib.util.module_from_spec(spec)
spec.loader.exec_module(demo)


class RoutingDemoTest(TestCase):
    def run_demo(self, replies, chat_status=200, clock=None):
        self.calls = []
        server = mock.Mock()
        statuses = iter(replies)

        def respond(req, timeout):
            method, path = req.get_method(), urlsplit(req.full_url).path
            self.calls.append((method, path))
            if path in ("/auth/login", "/tokens"):
                body = {"access_token": "caller" if path == "/tokens" else "admin"}
            elif path == "/v1/models":
                self.assertEqual("GET", method)
                self.assertIsNone(req.data)
                self.assertEqual("Bearer caller", req.get_header("Authorization"))
                self.assertTrue(0 < timeout <= 5)
                body = next(statuses)
                if isinstance(body, int):
                    raise HTTPError(req.full_url, body, "discovery", {}, io.BytesIO())
            elif path == "/v1/chat/completions":
                if chat_status != 200:
                    raise HTTPError(req.full_url, chat_status, "chat", {}, io.BytesIO())
                server.calls.extend([("/primary/v1/chat/completions", "primary-model"),
                                     ("/backup/v1/chat/completions", "backup-model")])
                body = {"choices": [{"message": {"content": "Hello from the backup provider!"}}]}
            else:
                body = {"id": "fixture"}
            return io.BytesIO(json.dumps(body).encode())

        with (mock.patch.object(demo.getpass, "getpass", return_value="demo"),
              mock.patch.object(demo.http.server, "ThreadingHTTPServer", return_value=server),
              mock.patch.object(demo.urllib.request, "build_opener") as opener,
              mock.patch.object(demo, "time", create=True) as timer,
              mock.patch.object(demo.sys, "argv", ["demo.py"])):
            timer.monotonic.return_value = 0
            timer.monotonic.side_effect = clock
            opener.return_value.open.side_effect = respond
            demo.main()

    def test_only_read_only_discovery_repeats_until_alias_appears(self):
        self.run_demo([401, 503, {"data": [{"id": "another"}]}, {"data": [{"id": "demo-chat"}]}])
        self.assertEqual(1, self.calls.count(("POST", "/tokens")))
        self.assertEqual(self.calls[self.calls.index(("POST", "/tokens")) + 1:],
                         [("GET", "/v1/models")] * 4 + [("POST", "/v1/chat/completions")])

    def test_denial_or_malformed_discovery_stops_before_chat(self):
        for response in [403, 404, 500, {"data": "demo-chat"}, {"data": [{}]}]:
            with self.subTest(response=response), self.assertRaises((HTTPError, ValueError)):
                self.run_demo([response])
            self.assertEqual(("GET", "/v1/models"), self.calls[-1])

    def test_caller_visibility_deadline(self):
        with self.assertRaises(TimeoutError):
            self.run_demo([401], clock=iter([0, 0, 16, 16]))
        self.assertEqual(("GET", "/v1/models"), self.calls[-1])

    def test_failed_chat_is_never_replayed(self):
        with self.assertRaises(HTTPError):
            self.run_demo([{"data": [{"id": "demo-chat"}]}], chat_status=401)
        self.assertEqual([("GET", "/v1/models"), ("POST", "/v1/chat/completions")], self.calls[-2:])

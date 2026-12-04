"""Exercise no-dispatch handling for malformed function-tool smoke requests."""

import importlib.util
import json
import sys
import threading
import types
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import Mock, patch
from urllib.error import HTTPError
from urllib.request import Request, urlopen

sdk = types.ModuleType("openai")
sdk.APIError = type("APIError", (Exception,), {})
sdk.APIStatusError = type("APIStatusError", (sdk.APIError,), {})
sdk.OpenAI = object
scripts = Path(__file__).resolve().parents[1]
missing = object()
prior_sdk = sys.modules.get("openai", missing)
prior_helper = sys.modules.get("smoke_llm_openai_sdk", missing)
sys.modules["openai"] = sdk
try:
    spec = importlib.util.spec_from_file_location("smoke_llm_openai_sdk", scripts / "smoke_llm_openai_sdk.py")
    common = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = common
    spec.loader.exec_module(common)
    spec = importlib.util.spec_from_file_location("smoke_llm_tools_under_test", scripts / "smoke_llm_tools.py")
    smoke = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(smoke)
finally:
    for name, previous in (("openai", prior_sdk), ("smoke_llm_openai_sdk", prior_helper)):
        if previous is missing:
            sys.modules.pop(name, None)
        else:
            sys.modules[name] = previous


POLICY = {"error": {"code": "policy_changed", "outcome": "unknown", "retryable": False}}
INVALID = {"error": {"type": "invalid_request_error", "code": "invalid_request", "param": "tools", "message": "invalid"}}


def failure(status, body, headers=None):
    error = sdk.APIStatusError()
    error.status_code = status
    error.response = types.SimpleNamespace(json=lambda: body, text=json.dumps(body), headers=headers or {})
    return error


class InvalidToolsTest(unittest.TestCase):
    def setUp(self):
        self.providers = [types.SimpleNamespace(hits=[], accepted=[]), types.SimpleNamespace(hits=[], accepted=[])]
        self.waiter = Mock()

    def run_case(self, action):
        with patch.object(smoke.time, "sleep"):
            smoke.expect_invalid_without_dispatch(action, self.providers, self.waiter)

    def test_exact_conflict_then_independent_invalid_validation(self):
        action = Mock(side_effect=[failure(409, POLICY, {"x-should-retry": "false"}), failure(400, INVALID)])
        self.run_case(action)
        self.assertEqual(action.call_count, 2)
        self.assertEqual(self.waiter.call_count, 2)

    def test_nonexact_conflicts_fail_without_second_request(self):
        for status, body, headers in ((409, POLICY, {}), (409, POLICY, {"x-should-retry": "true"}),
                                      (409, {"error": {"code": "policy_changed"}}, {"x-should-retry": "false"}),
                                      (409, {**POLICY, "extra": True}, {"x-should-retry": "false"}),
                                      (500, POLICY, {"x-should-retry": "false"})):
            with self.subTest(status=status, body=body, headers=headers):
                action = Mock(side_effect=failure(status, body, headers))
                with self.assertRaises(AssertionError):
                    self.run_case(action)
                action.assert_called_once()
        self.waiter.assert_not_called()

    def test_provider_dispatch_prevents_another_validation(self):
        def action():
            self.providers[1].accepted.append(True)
            raise failure(409, POLICY, {"x-should-retry": "false"})
        with self.assertRaisesRegex(AssertionError, "reached a provider"):
            self.run_case(action)
        self.waiter.assert_not_called()

    def test_dispatch_during_wait_prevents_another_validation(self):
        action = Mock(side_effect=failure(409, POLICY, {"x-should-retry": "false"}))
        self.waiter.side_effect = lambda: self.providers[0].hits.append("late dispatch")
        with self.assertRaisesRegex(AssertionError, "reached a provider"):
            self.run_case(action)
        action.assert_called_once()

    def test_success_or_wrong_400_does_not_satisfy_validation(self):
        for action in (Mock(return_value=None), Mock(side_effect=failure(400, {"error": {"code": "other"}}))):
            with self.subTest(action=action), self.assertRaises(AssertionError):
                self.run_case(action)
            action.assert_called_once()
        self.waiter.assert_not_called()

    def test_exhaustion_never_accepts_conflicts_as_validation(self):
        action = Mock(side_effect=lambda: (_ for _ in ()).throw(failure(409, POLICY, {"x-should-retry": "false"})))
        with self.assertRaisesRegex(AssertionError, "did not settle"):
            self.run_case(action)
        self.assertEqual(action.call_count, 3)
        self.assertEqual(self.waiter.call_count, 4)

    def test_tracking_provider_records_a_connection_before_body_processing(self):
        accepted = threading.Event()
        release = threading.Event()

        class PausedProvider(BaseHTTPRequestHandler):
            def do_POST(self):
                accepted.set()
                release.wait(2)
                self.rfile.read(int(self.headers["Content-Length"]))
                self.send_response(204)
                self.end_headers()

            def log_message(self, *args):
                pass

        server = smoke.TrackingProviderServer(("127.0.0.1", 0), PausedProvider)
        server.accepted = []
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        def client():
            request = Request(f"http://127.0.0.1:{server.server_port}/", data=b'{}', method="POST")
            with urlopen(request, timeout=2):
                pass
        client_thread = threading.Thread(target=client)
        client_thread.start()
        try:
            self.assertTrue(accepted.wait(2))
            self.assertEqual(server.accepted, [True])
        finally:
            release.set()
            client_thread.join()
            server.shutdown()
            server.server_close()
            thread.join()

    def test_real_http_checks_status_body_headers_and_read_only_wait(self):
        calls = []

        class Gateway(BaseHTTPRequestHandler):
            def reply(self, status, body, headers=()):
                encoded = json.dumps(body).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(encoded)))
                for name, value in headers:
                    self.send_header(name, value)
                self.end_headers()
                self.wfile.write(encoded)

            def do_GET(self):
                calls.append((self.command, self.path))
                self.reply(200, {"data": [{"id": "chat"}]})

            def do_POST(self):
                calls.append((self.command, self.path))
                self.rfile.read(int(self.headers["Content-Length"]))
                if sum(method == "POST" for method, _ in calls) == 1:
                    self.reply(409, POLICY, (("X-Should-Retry", "false"),))
                else:
                    self.reply(400, INVALID)

            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Gateway)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        base = f"http://127.0.0.1:{server.server_port}"
        def action():
            request = Request(base + "/v1/chat/completions", data=b'{}', method="POST")
            try:
                urlopen(request, timeout=2)
            except HTTPError as response:
                raise failure(response.code, json.load(response), dict(response.headers.items())) from None
        def wait():
            with urlopen(base + "/v1/models", timeout=2) as response:
                self.assertEqual(json.load(response)["data"][0]["id"], "chat")
        # HTTP header mappings used by SDK are case-insensitive.
        original_failure = failure
        def normalized_failure(status, body, headers=None):
            return original_failure(status, body, {k.lower(): v for k, v in (headers or {}).items()})
        try:
            with patch.object(smoke.time, "sleep"), patch(__name__ + ".failure", side_effect=normalized_failure):
                smoke.expect_invalid_without_dispatch(action, self.providers, wait)
            self.assertEqual(calls, [("POST", "/v1/chat/completions"), ("GET", "/v1/models"),
                                     ("GET", "/v1/models"), ("POST", "/v1/chat/completions")])
        finally:
            server.shutdown()
            server.server_close()
            thread.join()


if __name__ == "__main__":
    unittest.main()

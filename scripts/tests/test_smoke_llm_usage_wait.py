"""Exercise the read-only settlement barrier used by SDK smoke tests."""

import importlib.util
import json
import sys
import threading
import types
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import Mock, patch

# Only the SDK imports are stubbed; the actual smoke module and waiter run unchanged.
sdk = types.ModuleType("openai")
sdk.APIError = type("APIError", (Exception,), {})
sdk.APIStatusError = type("APIStatusError", (sdk.APIError,), {})
sdk.OpenAI = object
spec = importlib.util.spec_from_file_location(
    "smoke_llm_openai_sdk_under_test", Path(__file__).resolve().parents[1] / "smoke_llm_openai_sdk.py"
)
smoke = importlib.util.module_from_spec(spec)
missing_sdk = object()
previous_sdk = sys.modules.get("openai", missing_sdk)
sys.modules["openai"] = sdk
try:
    spec.loader.exec_module(smoke)
finally:
    if previous_sdk is missing_sdk:
        del sys.modules["openai"]
    else:
        sys.modules["openai"] = previous_sdk


REQUEST_ID = "12345678-1234-1234-1234-123456789abc"
ROOT = "/teams/team/llm/"


def response(attempts, request_id=REQUEST_ID):
    return 200, {"request_id": request_id, "attempts": attempts}


class Clock:
    def __init__(self):
        self.now = 0

    def monotonic(self):
        return self.now

    def sleep(self, seconds):
        self.now += seconds


class AttemptSettlementWaitTest(unittest.TestCase):
    def test_empty_partial_and_pending_then_settled(self):
        first = {"attempt": 1, "outcome": "upstream_error"}
        pending = {"attempt": 2, "outcome": "pending"}
        second = {"attempt": 2, "outcome": "success"}
        reader = Mock(side_effect=[response([]), response([first]), response([first, pending]), response([first, second])])
        with patch.object(smoke, "api", reader), patch.object(smoke, "time", Clock()):
            result = smoke.wait_attempt_diagnostics("peer", "session", ROOT, REQUEST_ID, 2)
        self.assertEqual(result, [first, second])
        self.assertEqual(reader.call_count, 4)
        self.assertTrue(all(call.args == ("peer", "GET", ROOT + "usage/attempts?request_id=" + REQUEST_ID)
                            and call.kwargs == {"bearer": "session"} for call in reader.call_args_list))

    def test_wrong_receipt_http_status_or_excess_attempts_fail(self):
        for result in (response([], "another"), (503, {}), response([{}, {}, {}])):
            with self.subTest(result=result), patch.object(smoke, "api", return_value=result), patch.object(smoke, "time", Clock()):
                with self.assertRaises(AssertionError):
                    smoke.wait_attempt_diagnostics("peer", "session", ROOT, REQUEST_ID, 2)

    def test_pending_attempt_times_out(self):
        with patch.object(smoke, "api", return_value=response([{"outcome": "pending"}])), patch.object(smoke, "time", Clock()):
            with self.assertRaises(TimeoutError):
                smoke.wait_attempt_diagnostics("peer", "session", ROOT, REQUEST_ID, 1)

    def test_failed_terminal_attempt_is_not_accepted_as_success(self):
        with patch.object(smoke, "wait_attempt_diagnostics", return_value=[{"outcome": "upstream_error"}]):
            with self.assertRaises(AssertionError):
                smoke.attempt_diagnostics("peer", "session", "team", REQUEST_ID)

    def test_invalid_request_id_does_not_query(self):
        with patch.object(smoke, "api") as reader:
            with self.assertRaises(ValueError):
                smoke.wait_attempt_diagnostics("peer", "session", ROOT, "invalid", 1)
        reader.assert_not_called()


class SetupOrderingTest(unittest.TestCase):
    def test_fallback_is_committed_before_the_caller_token_is_published(self):
        events = []
        def api(base, method, path, payload, bearer):
            events.append(path)
            if path == "/teams":
                return 201, {"id": "team"}
            if path.endswith("/providers"):
                return 201, {"id": "provider"}
            if path.endswith("/models"):
                return 201, {"id": "model-" + payload["name"]}
            if path == "/tokens":
                return 201, {"access_token": "token"}
            self.fail(path)

        def configure(team, model):
            self.assertEqual((team, model), ("team", "model-chat"))
            self.assertNotIn("/tokens", events)
            events.append("fallback-committed")

        with patch.object(smoke, "api", side_effect=api):
            token = smoke.setup("base", "session", "provider-url", "key", before_token=configure)
        self.assertEqual(token["access_token"], "token")
        self.assertEqual(events[-2:], ["fallback-committed", "/tokens"])

    def test_fallback_failure_never_creates_the_token(self):
        def api(base, method, path, payload, bearer):
            if path == "/teams":
                return 201, {"id": "team"}
            if path.endswith("/providers"):
                return 201, {"id": "provider"}
            if path.endswith("/models"):
                return 201, {"id": "model"}
            self.fail("token was issued before fallback succeeded")

        with patch.object(smoke, "api", side_effect=api), self.assertRaisesRegex(ValueError, "failed"):
            smoke.setup("base", "session", "provider-url", "key",
                        before_token=Mock(side_effect=ValueError("failed")))


class CallerSnapshotWaitTest(unittest.TestCase):
    policy_change = (409, {"error": {"code": "policy_changed", "outcome": "unknown", "retryable": False}},
                     {"x-should-retry": "false"})

    def test_only_read_only_discovery_is_repeated_after_exact_policy_change(self):
        reader = Mock(side_effect=[self.policy_change, (200, {"data": [{"id": "chat"}]}, {})])
        with patch.object(smoke, "api", reader), patch.object(smoke, "time", Clock()):
            smoke.wait_caller_snapshots(("peer",), "credential", ("chat",))
        self.assertEqual(reader.call_count, 2)
        self.assertTrue(all(call.args == ("peer", "GET", "/v1/models")
                            and call.kwargs == {"bearer": "credential", "include_headers": True, "timeout_seconds": 5}
                            for call in reader.call_args_list))

    def test_revocation_wait_repeats_only_the_same_read_only_discovery(self):
        denied = 401, {"detail": "unauthorized"}, {}
        clock = Clock()
        reader = Mock(side_effect=[(200, {}, {}), denied, self.policy_change, denied, (503, {}, {}), denied, denied])
        with patch.object(smoke, "api", reader), patch.object(smoke, "time", clock):
            smoke.wait_caller_revoked("peer", "credential")
        self.assertEqual(reader.call_count, 7)
        self.assertGreaterEqual(clock.now, 3 * 0.25)
        self.assertTrue(all(call.args == ("peer", "GET", "/v1/models")
                            and call.kwargs["bearer"] == "credential" and call.kwargs["include_headers"]
                            for call in reader.call_args_list))

    def test_revocation_never_hides_a_return_to_success_or_a_malformed_conflict(self):
        for unexpected in ((200, {}, {}), (409, self.policy_change[1], {}),
                           (409, {**self.policy_change[1], "extra": True}, self.policy_change[2])):
            reader = Mock(side_effect=[(401, {}, {}), self.policy_change, unexpected])
            with self.subTest(unexpected=unexpected), patch.object(smoke, "api", reader), \
                    patch.object(smoke, "time", Clock()), self.assertRaises(AssertionError):
                smoke.wait_caller_revoked("peer", "credential")
            self.assertEqual(reader.call_count, 3)

    def test_one_denial_cannot_complete_at_the_deadline(self):
        clock = Clock()

        def late_denial(*args, **kwargs):
            clock.now = 14.9
            return 401, {}, {}

        with patch.object(smoke, "api", side_effect=late_denial) as reader, patch.object(smoke, "time", clock):
            with self.assertRaises(AssertionError):
                smoke.wait_caller_revoked("peer", "credential")
            reader.assert_called_once()
            self.assertLessEqual(clock.now, 15)

    def test_other_conflicts_and_missing_retry_header_fail(self):
        for response in ((409, self.policy_change[1], {}),
                         (409, self.policy_change[1], {"x-should-retry": "true"}),
                         (400, self.policy_change[1], {"x-should-retry": "false"}),
                         (409, {"error": {"code": "other"}}, {"x-should-retry": "false"}),
                         (409, {"error": {"code": "policy_changed", "outcome": "unknown", "retryable": True}},
                          {"x-should-retry": "false"})):
            with self.subTest(response=response), patch.object(smoke, "api", return_value=response) as reader, \
                    patch.object(smoke, "time", Clock()):
                with self.assertRaises(AssertionError):
                    smoke.wait_caller_snapshots(("peer",), "credential")
                reader.assert_called_once()

    def test_repeated_policy_changes_remain_bounded(self):
        with patch.object(smoke, "api", return_value=self.policy_change), patch.object(smoke, "time", Clock()):
            with self.assertRaises(AssertionError):
                smoke.wait_caller_snapshots(("peer",), "credential")

    def test_sleep_crossing_deadline_never_starts_another_probe(self):
        for waiter in (lambda: smoke.wait_caller_snapshots(("peer",), "credential"),
                       lambda: smoke.wait_caller_revoked("peer", "credential")):
            clock = Clock()
            def near_deadline(*args, **kwargs):
                clock.now = 14.95
                return self.policy_change
            with self.subTest(waiter=waiter), patch.object(smoke, "api", side_effect=near_deadline) as reader, \
                    patch.object(smoke, "time", clock):
                with self.assertRaises(AssertionError):
                    waiter()
                reader.assert_called_once()

    def test_probe_timeout_never_exceeds_remaining_budget(self):
        clock = Clock()
        def advance(*args, **kwargs):
            clock.now = 14.7
            return self.policy_change
        reader = Mock(side_effect=[advance, (200, {"data": [{"id": "chat"}]}, {})])
        def response(*args, **kwargs):
            next_value = reader(*args, **kwargs)
            return next_value(*args, **kwargs) if callable(next_value) else next_value
        with patch.object(smoke, "api", side_effect=response), patch.object(smoke, "time", clock):
            smoke.wait_caller_snapshots(("peer",), "credential", ("chat",))
        self.assertAlmostEqual(reader.call_args_list[1].kwargs["timeout_seconds"], 0.2)

    def test_real_http_models_probe_handles_header_and_never_writes(self):
        calls = []

        class Probe(BaseHTTPRequestHandler):
            def do_GET(self):
                calls.append((self.command, self.path))
                status, result = next(responses)
                payload = json.dumps(result).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(payload)))
                if status == 409:
                    self.send_header("X-Should-Retry", "false")
                self.end_headers()
                self.wfile.write(payload)

            def log_message(self, *args):
                pass

        denied = 401, {"error": {"code": "invalid_api_key"}}
        conflict = self.policy_change[:2]
        responses = iter([conflict, (200, {"data": [{"id": "chat"}]}), denied, conflict, denied, denied])
        server = ThreadingHTTPServer(("127.0.0.1", 0), Probe)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            smoke.wait_caller_snapshots((f"http://127.0.0.1:{server.server_port}",), "credential", ("chat",))
            self.assertEqual(calls, [("GET", "/v1/models"), ("GET", "/v1/models")])
            smoke.wait_caller_revoked(f"http://127.0.0.1:{server.server_port}", "credential")
            self.assertEqual(calls, [("GET", "/v1/models")] * 6)
        finally:
            server.shutdown()
            server.server_close()
            thread.join()


if __name__ == "__main__":
    unittest.main()

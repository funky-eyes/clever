"""Exercise the read-only settlement barrier used by SDK smoke tests."""

import importlib.util
import sys
import types
import unittest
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


if __name__ == "__main__":
    unittest.main()

"""Terminal video restart reads wait only for expected snapshot transitions."""

import importlib.util
import sys
import types
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

scripts = Path(__file__).resolve().parents[1]
sdk = types.ModuleType("openai")
sdk.APIError = type("APIError", (Exception,), {})
sdk.APIStatusError = type("APIStatusError", (sdk.APIError,), {})
sdk.APIConnectionError = type("APIConnectionError", (sdk.APIError,), {})
sdk.OpenAI = object
httpx = types.ModuleType("httpx")
missing = object()
names = ("openai", "httpx", "smoke_llm_openai_sdk", "smoke_llm_files", "smoke_llm_batch_jobs")
previous = {name: sys.modules.get(name, missing) for name in names}
sys.modules.update(openai=sdk, httpx=httpx)
try:
    for name in (*names[2:], "smoke_llm_video_jobs"):
        spec = importlib.util.spec_from_file_location(name, scripts / (name + ".py"))
        module = importlib.util.module_from_spec(spec)
        if name != "smoke_llm_video_jobs":
            sys.modules[name] = module
        spec.loader.exec_module(module)
    smoke = module
finally:
    for name, value in previous.items():
        if value is missing:
            sys.modules.pop(name, None)
        else:
            sys.modules[name] = value


class Clock:
    now = 0

    def monotonic(self):
        return self.now

    def sleep(self, seconds):
        self.now += seconds


def failure(status=503, body=None, headers=None):
    error = sdk.APIStatusError()
    error.status_code = status
    error.response = types.SimpleNamespace(
        json=lambda: {"detail": "Data-plane snapshot unavailable"} if body is None else body,
        headers={} if headers is None else headers,
    )
    return error


def conflict():
    return failure(409, {"error": {"code": "policy_changed", "outcome": "unknown", "retryable": False}},
                   {"x-should-retry": "false"})


class VideoTerminalWaitTest(unittest.TestCase):
    def setUp(self):
        self.upstream = types.SimpleNamespace(calls=[])

    def wait(self, read):
        client = types.SimpleNamespace(videos=types.SimpleNamespace(retrieve=read))
        with patch.object(smoke, "time", Clock()):
            return smoke.await_terminal_video(client, "terminal-id", self.upstream)

    def test_snapshot_unavailable_and_policy_fence_repeat_only_terminal_get(self):
        completed = types.SimpleNamespace(status="completed")
        read = Mock(side_effect=[failure(), conflict(), completed])
        self.assertIs(self.wait(read), completed)
        self.assertEqual(read.call_count, 3)
        self.assertLess(read.call_args_list[-1].kwargs["timeout"], read.call_args_list[0].kwargs["timeout"])
        self.assertTrue(all(call.args == ("terminal-id",) and 0 < call.kwargs["timeout"] <= 15
                            for call in read.call_args_list))

    def test_unrecognized_errors_are_rejected_without_retry(self):
        for error in (failure(401), failure(404), failure(500), failure(503, {"detail": "database broken"}),
                      failure(503, {"error": {"code": "service_unavailable"}}),
                      failure(409, {"error": {"code": "video_provider_changed"}}),
                      failure(409, {"error": {"code": "policy_changed", "retryable": True}})):
            with self.subTest(error=error):
                read = Mock(side_effect=error)
                with self.assertRaises(AssertionError):
                    self.wait(read)
                read.assert_called_once()

    def test_snapshot_wait_has_a_bounded_deadline(self):
        read = Mock(side_effect=lambda _, **options: (_ for _ in ()).throw(failure()))
        with self.assertRaises(AssertionError):
            self.wait(read)
        self.assertGreater(read.call_count, 1)
        self.assertLessEqual(read.call_count, 152)

    def test_completed_response_after_deadline_is_rejected(self):
        clock = Clock()
        def delayed(_, **options):
            clock.now = 16
            return types.SimpleNamespace(status="completed")
        client = types.SimpleNamespace(videos=types.SimpleNamespace(retrieve=Mock(side_effect=delayed)))
        with patch.object(smoke, "time", clock), self.assertRaises(AssertionError):
            smoke.await_terminal_video(client, "terminal-id", self.upstream)

    def test_dispatch_during_transient_error_stops_immediately(self):
        def dispatched(_, **options):
            self.upstream.calls.append("unexpected")
            raise failure()
        read = Mock(side_effect=dispatched)
        with self.assertRaises(AssertionError):
            self.wait(read)
        read.assert_called_once()

    def test_success_requires_completed_and_zero_upstream_calls(self):
        with self.assertRaises(AssertionError):
            self.wait(Mock(return_value=types.SimpleNamespace(status="in_progress")))
        def dispatched(_, **options):
            self.upstream.calls.append("unexpected")
            return types.SimpleNamespace(status="completed")
        with self.assertRaises(AssertionError):
            self.wait(Mock(side_effect=dispatched))


if __name__ == "__main__":
    unittest.main()

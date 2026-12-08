"""Batch snapshot polling never repeats a read after upstream dispatch."""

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
sdk.OpenAI = object
httpx = types.ModuleType("httpx")
missing = object()
names = ("openai", "httpx", "smoke_llm_openai_sdk", "smoke_llm_files")
previous = {name: sys.modules.get(name, missing) for name in names}
sys.modules.update(openai=sdk, httpx=httpx)
try:
    for name in ("smoke_llm_openai_sdk", "smoke_llm_files", "smoke_llm_batch_jobs"):
        spec = importlib.util.spec_from_file_location(name, scripts / (name + ".py"))
        module = importlib.util.module_from_spec(spec)
        if name != "smoke_llm_batch_jobs":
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


def conflict(headers=None):
    error = sdk.APIStatusError()
    error.status_code = 409
    error.response = types.SimpleNamespace(
        json=lambda: {"error": {"code": "policy_changed", "outcome": "unknown", "retryable": False}},
        headers={"x-should-retry": "false"} if headers is None else headers,
    )
    return error


class BatchListWaitTest(unittest.TestCase):
    def setUp(self):
        self.upstream = types.SimpleNamespace(calls=[])
        self.secondary = types.SimpleNamespace(calls=[])

    def test_exact_conflict_repeats_only_list_until_status_matches(self):
        read = Mock(side_effect=[conflict(), [types.SimpleNamespace(id="job", status="running")],
                                 [types.SimpleNamespace(id="job", status="completed")]])
        client = types.SimpleNamespace(batches=types.SimpleNamespace(list=read))
        with patch.object(smoke, "time", Clock()):
            smoke.await_jobs(client, self.upstream, self.secondary, statuses={"job": "completed"})
        self.assertEqual(read.call_count, 3)
        self.assertTrue(all(call.kwargs == {"limit": 100} for call in read.call_args_list))

    def test_dispatch_or_unrecognized_error_stops_polling(self):
        def dispatched(**kwargs):
            self.upstream.calls.append("unexpected")
            raise conflict()
        def secondary_dispatched(**kwargs):
            self.secondary.calls.append("unexpected")
            raise conflict()
        for action, expected in ((dispatched, AssertionError), (secondary_dispatched, AssertionError),
                                 (lambda **kw: (_ for _ in ()).throw(conflict({})), sdk.APIStatusError)):
            self.upstream.calls.clear()
            self.secondary.calls.clear()
            read = Mock(side_effect=action)
            client = types.SimpleNamespace(batches=types.SimpleNamespace(list=read))
            with self.subTest(expected=expected), patch.object(smoke, "time", Clock()), self.assertRaises(expected):
                smoke.await_jobs(client, self.upstream, self.secondary)
            read.assert_called_once()

    def test_conflicts_remain_bounded(self):
        read = Mock(side_effect=lambda **kw: (_ for _ in ()).throw(conflict()))
        client = types.SimpleNamespace(batches=types.SimpleNamespace(list=read))
        with patch.object(smoke, "time", Clock()), self.assertRaises(TimeoutError):
            smoke.await_jobs(client, self.upstream, self.secondary)
        self.assertLessEqual(read.call_count, 151)


if __name__ == "__main__":
    unittest.main()

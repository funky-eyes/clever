"""Read-only file-list polling may tolerate a precise snapshot transition."""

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
previous = {name: sys.modules.get(name, missing) for name in ("openai", "httpx", "smoke_llm_openai_sdk")}
sys.modules.update(openai=sdk, httpx=httpx)
try:
    spec = importlib.util.spec_from_file_location("smoke_llm_openai_sdk", scripts / "smoke_llm_openai_sdk.py")
    common = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = common
    spec.loader.exec_module(common)
    spec = importlib.util.spec_from_file_location("smoke_llm_files_under_test", scripts / "smoke_llm_files.py")
    smoke = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(smoke)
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


def conflict(headers=None, *, retryable=False):
    error = sdk.APIStatusError()
    error.status_code = 409
    error.response = types.SimpleNamespace(
        json=lambda: {"error": {"code": "policy_changed", "outcome": "unknown", "retryable": retryable}},
        headers={"x-should-retry": "false"} if headers is None else headers,
    )
    return error


class FilesListWaitTest(unittest.TestCase):
    def test_exact_policy_change_repeats_only_read_and_checks_required_state(self):
        resource = types.SimpleNamespace(list=Mock(side_effect=[
            conflict(), [types.SimpleNamespace(id="old")], [types.SimpleNamespace(id="new")]
        ]))
        with patch.object(smoke, "time", Clock()):
            smoke.await_list(resource, present=("new",), absent=("old",))
        self.assertEqual(resource.list.call_count, 3)
        self.assertTrue(all(call.kwargs == {"limit": 100} for call in resource.list.call_args_list))

    def test_other_errors_fail_without_retry(self):
        for error in (conflict({}), conflict(retryable=True)):
            with self.subTest(error=error):
                resource = types.SimpleNamespace(list=Mock(side_effect=error))
                with patch.object(smoke, "time", Clock()), self.assertRaises(sdk.APIStatusError):
                    smoke.await_list(resource)
                resource.list.assert_called_once()

    def test_repeated_conflicts_time_out(self):
        resource = types.SimpleNamespace(list=Mock(side_effect=lambda **kwargs: (_ for _ in ()).throw(conflict())))
        with patch.object(smoke, "time", Clock()), self.assertRaises(TimeoutError):
            smoke.await_list(resource)
        self.assertLessEqual(resource.list.call_count, 151)


if __name__ == "__main__":
    unittest.main()

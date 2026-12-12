"""Exercise the console's read-only model visibility check without the OpenAI SDK."""

import importlib.util
import sys
import types
import unittest
from pathlib import Path
from unittest.mock import Mock, patch


def load_script(name):
    spec = importlib.util.spec_from_file_location(name, Path(__file__).resolve().parents[1] / f"{name}.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


sdk = types.ModuleType("openai")
sdk.APIError = type("APIError", (Exception,), {})
sdk.APIStatusError = type("APIStatusError", (sdk.APIError,), {})
sdk.OpenAI = object
with patch.dict(sys.modules, openai=sdk):
    sys.modules["smoke_llm_openai_sdk"] = load_script("smoke_llm_openai_sdk")
    console = load_script("smoke_llm_console")


def conflict(*, header="false", extra=False, **fields):
    detail = {"code": "policy_changed", "outcome": "unknown", "retryable": False}
    detail.update(fields)
    body = {"error": detail}
    if extra:
        body["data"] = []
    error = sdk.APIStatusError()
    error.status_code = 409
    error.response = types.SimpleNamespace(
        json=lambda: body, headers={} if header is None else {"x-should-retry": header}
    )
    return error


class ConsoleModelsWaitTest(unittest.TestCase):
    def test_only_model_discovery_repeats_until_the_exact_grant_is_visible(self):
        def page(*ids):
            return types.SimpleNamespace(data=[types.SimpleNamespace(id=name) for name in ids])

        client = Mock()
        client.models.list.side_effect = [conflict(), page("chat", "foreign"), page("chat")]
        with patch.object(console.time, "sleep"):
            console.await_models(client, ["chat"])
        self.assertEqual(client.models.list.call_count, 3)
        client.chat.completions.create.assert_not_called()

    def test_other_conflicts_fail_on_the_first_read(self):
        for error in (conflict(header=None), conflict(header="true"), conflict(extra=True),
                      conflict(code="other"), conflict(outcome="committed"), conflict(retryable=True)):
            client = Mock()
            client.models.list.side_effect = error
            with self.subTest(error=error.response.json()), self.assertRaises(sdk.APIStatusError):
                console.await_models(client, ["chat"])
            client.models.list.assert_called_once()

    def test_persistent_policy_change_expires_without_inference(self):
        client = Mock()
        client.models.list.side_effect = conflict()
        with patch.object(console, "time") as clock:
            clock.monotonic.side_effect = [0, 0, 1]
            with self.assertRaisesRegex(AssertionError, "Caller grant"):
                console.await_models(client, ["chat"], timeout=1)
        client.models.list.assert_called_once_with(timeout=1)
        client.chat.completions.create.assert_not_called()


if __name__ == "__main__":
    unittest.main()

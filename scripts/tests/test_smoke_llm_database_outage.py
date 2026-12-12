"""Only model discovery may be repeated before the database outage experiment."""

from contextlib import nullcontext
import importlib.util
import os
from pathlib import Path
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

scripts = Path(__file__).resolve().parents[1]
sdk = SimpleNamespace(APIError=Exception, APIStatusError=type("APIStatusError", (Exception,), {}), OpenAI=object)
with patch.dict(sys.modules, {"openai": sdk}), patch.object(sys, "path", [str(scripts), *sys.path]):
    sys.modules.pop("smoke_llm_openai_sdk", None)
    spec = importlib.util.spec_from_file_location("outage_under_test", scripts / "smoke_llm_database_outage.py")
    smoke = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(smoke)


class Clock:
    now = 0

    def monotonic(self):
        return self.now

    def sleep(self, seconds):
        self.now += seconds


def failure(status, body, headers=None):
    error = sdk.APIStatusError(status, body)
    error.status_code = status
    error.code = body.get("error", {}).get("code")
    error.response = SimpleNamespace(json=lambda: body, headers=headers or {})
    return error


def conflict():
    return failure(409, {"error": {"code": "policy_changed", "outcome": "unknown", "retryable": False}},
                   {"x-should-retry": "false", "content-type": "application/json; charset=utf-8",
                    "cache-control": "no-store"})


def unauthorized():
    return failure(401, {"error": {"code": "invalid_api_key", "type": "authentication_error", "param": None,
                                   "message": "A valid Clever API token is required."}})


def listing(*names):
    return SimpleNamespace(data=[SimpleNamespace(id=name) for name in names])


class Warmed(Exception):
    """Stop the test at the first Docker operation, before any database is touched."""


class OutageWarmupTest(unittest.TestCase):
    def setUp(self):
        self.clock = Clock()
        self.upstream = Mock(server_port=1234)
        self.client = Mock()
        self.read = self.client.models.list
        self.read.return_value = listing("chat")
        self.chat = self.client.chat.completions.create
        self.chat.side_effect = self.infer
        self.docker = Mock(side_effect=[Warmed(), None])

    def infer(self, **kwargs):
        if not self.read.called:
            raise conflict()
        self.upstream.calls.append("chat")
        return SimpleNamespace(usage=SimpleNamespace(total_tokens=5))

    def verify(self):
        settings = dict(CLEVER_TEST_POSTGRES_URL="url", CLEVER_TEST_POSTGRES_USER="user",
                        CLEVER_TEST_POSTGRES_PASSWORD="secret")
        human = {"token": {"teams": ["team"], "allowed_model_ids": ["model"]}, "access_token": "human"}
        token = {"token": {"subject": "bootstrap"}, "access_token": "bootstrap"}
        with (patch.dict(os.environ, settings),
              patch.object(smoke, "ThreadingHTTPServer", return_value=nullcontext(self.upstream)),
              patch.object(smoke, "gateway", return_value=nullcontext(("base", "session", Mock()))),
              patch.object(smoke, "setup", return_value=human),
              patch.object(smoke, "api", return_value=(201, token)),
              patch.object(smoke, "OpenAI", side_effect=[nullcontext(self.client), nullcontext(Mock())]) as sdk_client,
              patch.object(smoke, "subprocess", SimpleNamespace(run=self.docker)),
              patch.object(smoke, "time", self.clock)):
            try:
                smoke.verify("jar", "postgresql", "container")
            finally:
                self.assertEqual(sdk_client.call_args_list[0].kwargs["max_retries"], 0)

    def test_publication_race_is_absorbed_by_discovery_before_one_chat(self):
        self.read.side_effect = [unauthorized(), conflict(), failure(503, {"detail": "Data-plane snapshot unavailable"}),
                                 listing("chat")]
        with self.assertRaises(Warmed):
            self.verify()
        self.assertEqual(self.read.call_count, 4)
        self.chat.assert_called_once_with(model="chat", messages=[{"role": "user", "content": "outage"}])
        self.assertEqual(self.upstream.calls, ["chat"])

    def test_inference_errors_are_never_replayed(self):
        for error in (unauthorized(), conflict(), failure(503, {"detail": "Data-plane snapshot unavailable"})):
            with self.subTest(status=error.status_code):
                self.chat.reset_mock()
                self.chat.side_effect = [error, AssertionError("chat was replayed")]
                with self.assertRaises(sdk.APIStatusError) as raised:
                    self.verify()
                self.assertIs(raised.exception, error)
                self.chat.assert_called_once()
                self.docker.assert_not_called()

    def test_warm_success_requires_one_dispatch_and_exact_usage(self):
        for count, total in ((0, 5), (2, 5), (1, 4)):
            def infer(**kwargs):
                self.upstream.calls.extend(["chat"] * count)
                return SimpleNamespace(usage=SimpleNamespace(total_tokens=total))
            with self.subTest(count=count, total=total):
                self.chat.reset_mock()
                self.chat.side_effect = infer
                with self.assertRaises(AssertionError):
                    self.verify()
                self.chat.assert_called_once()
                self.docker.assert_not_called()

    def test_malformed_policy_or_unrelated_errors_cannot_hide_behind_a_later_success(self):
        missing_header = conflict()
        del missing_header.response.headers["x-should-retry"]
        for result in (missing_header, failure(409, {"error": {"code": "policy_changed", "retryable": True}}),
                       failure(401, {"error": {"code": "unexpected"}}),
                       failure(401, {"error": {"code": "invalid_api_key"}}),
                       failure(503, {"error": {"code": "service_unavailable"}}), failure(429, {}),
                       listing(), listing("chat", "hidden"), listing("chat", "chat")):
            with self.subTest(result=result):
                self.read.reset_mock()
                self.read.side_effect = [result, listing("chat")]
                with self.assertRaises((AssertionError, sdk.APIStatusError)):
                    self.verify()
                self.read.assert_called_once()
                self.chat.assert_not_called()
                self.docker.assert_not_called()

    def test_discovery_cannot_dispatch_on_success_or_conflict(self):
        for result in (conflict(), listing("chat")):
            def dispatched(**kwargs):
                self.upstream.calls.append("unexpected")
                if isinstance(result, Exception):
                    raise result
                return result
            with self.subTest(result=result):
                self.read.reset_mock()
                self.read.side_effect = dispatched
                with self.assertRaises(AssertionError):
                    self.verify()
                self.read.assert_called_once()
                self.chat.assert_not_called()

    def test_discovery_deadline_bounds_each_read(self):
        self.read.side_effect = conflict()
        with self.assertRaises(TimeoutError):
            self.verify()
        self.assertLessEqual(self.read.call_count, 151)
        timeouts = [call.kwargs["timeout"] for call in self.read.call_args_list]
        self.assertTrue(all(0 < timeout <= 5 for timeout in timeouts))
        self.assertLess(timeouts[-1], timeouts[0])
        self.chat.assert_not_called()
        self.docker.assert_not_called()

"""Smoke cases must wait for read-only model discovery before issuing a one-shot inference."""

import importlib.util
import sys
import unittest
from contextlib import nullcontext
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch


CASES = {
    "reasoning": ("plain", "routed", "native-only", "reason-only"),
    "completions": ("text", "routed", "stream-routed", "chat"),
    "structured_output": ("plain", "routed", "native-first", "limited-only", "native-only"),
    "stream_transports": ("chat",),
}


def script(kind):
    name = "smoke_llm_" + kind
    spec = importlib.util.spec_from_file_location(name, Path(__file__).resolve().parents[1] / (name + ".py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def fixtures(kind):
    # Only the optional third-party packages are substituted. Exercise the real setup and waiter.
    stubs = {
        "openai": SimpleNamespace(APIError=Exception, APIStatusError=Exception, OpenAI=object),
        "pydantic": SimpleNamespace(BaseModel=object),
        "aioquic.asyncio.client": SimpleNamespace(connect=object),
        "aioquic.asyncio.protocol": SimpleNamespace(QuicConnectionProtocol=object),
        "aioquic.h3.connection": SimpleNamespace(H3Connection=object),
        "aioquic.h3.events": SimpleNamespace(DataReceived=object, HeadersReceived=object),
        "aioquic.quic.configuration": SimpleNamespace(QuicConfiguration=object),
        "h2.connection": SimpleNamespace(H2Connection=object),
        "h2.events": SimpleNamespace(DataReceived=object, ResponseReceived=object, StreamEnded=object),
        "h2.settings": SimpleNamespace(SettingCodes=object),
    }
    with patch.dict(sys.modules, stubs):
        shared = script("openai_sdk")
        sys.modules["smoke_llm_openai_sdk"] = shared
        return shared, script(kind)


class FirstRequest(Exception):
    pass


class SmokeCallerReadinessTest(unittest.TestCase):
    def check_order(self, kind, denied):
        expected = CASES[kind]
        base = "http://127.0.0.1:8000"
        shared, module = fixtures(kind)
        calls = []
        partial = [(200, expected[:i] + expected[i + 1:]) for i in range(len(expected))]
        replies = [(403, ())] if denied else [(401, ()), (503, ()), *partial, (200, expected)]
        discovery = iter(replies)

        def api(origin, method, path, body=None, bearer=None, **kwargs):
            self.assertEqual(base, origin)
            calls.append((method, path))
            if path == "/v1/models":
                self.assertEqual(("GET", "issued"), (method, bearer))
                self.assertTrue(kwargs["include_headers"])
                status, names = next(discovery)
                return status, {"data": [{"id": name} for name in names]}, {}
            self.assertEqual("admin", bearer)
            if path == "/tokens":
                return 201, {"access_token": "issued"}
            if method == "PUT":
                if path.endswith("/teams/team"):
                    return 204, {}
                if body["targets"][0]["provider_id"] == "anthropic":
                    return 400, {}
                return 200, {}
            if method == "GET" and path.endswith("/models"):
                return 200, {"items": [{"id": name} for name in expected]}
            self.assertEqual("POST", method)
            if body["name"] == "incompatible":
                return 400, {}
            return 201, {"id": "team" if path == "/teams" else body["name"]}

        shared.api = module.api = api
        request = Mock(side_effect=FirstRequest)
        if kind == "stream_transports":
            module.subprocess = SimpleNamespace(run=Mock(), DEVNULL=-3)
            module.gateway = Mock(return_value=nullcontext((base, "admin", None)))
            module.h2_chat = request
            # No actual network is required to observe the call order.
            module.ThreadingHTTPServer = Mock(return_value=nullcontext(Mock(server_port=8080)))
            verify = lambda: module.exercise(Path("fixture.jar"))
        else:
            module.OpenAI = request
            verify = lambda: module.verify(SimpleNamespace(server_port=8080), base, "admin")

        with patch.object(shared.time, "sleep"), self.assertRaises((FirstRequest, AssertionError)) as seen:
            verify()
        self.assertIsInstance(seen.exception, AssertionError if denied else FirstRequest)
        self.assertEqual(1, calls.count(("POST", "/tokens")))
        probes = calls[calls.index(("POST", "/tokens")) + 1:]
        self.assertEqual([("GET", "/v1/models")] * len(replies), probes)
        self.assertEqual(0 if denied else 1, request.call_count)

    def test_only_discovery_repeats_until_all_grants_are_observed(self):
        for kind in CASES:
            with self.subTest(kind=kind):
                self.check_order(kind, denied=False)

    def test_denied_discovery_stops_before_inference(self):
        for kind in CASES:
            with self.subTest(kind=kind):
                self.check_order(kind, denied=True)

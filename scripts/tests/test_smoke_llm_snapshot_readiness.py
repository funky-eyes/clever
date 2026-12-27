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


class InstalledCallerReadinessTest(unittest.TestCase):
    """A stale peer must not turn a one-shot permission check into an authentication failure."""

    def check_replicas(self, kind, denied):
        shared, module = fixtures(kind)
        bases = ("http://127.0.0.1:8001", "http://127.0.0.1:8002")
        models = {"embeddings": ("embed-public", "chat-public"), "responses": ("public", "chat"),
                  "anthropic": ("public",)}[kind]
        probes, credentials = [], []
        clients = []
        second_grant = [(200, models), (200, models)] if kind == "anthropic" else []
        replies = iter([(401, ()), (200, models), (503, ()), (200, models[:-1]),
                        (403, ()) if denied else (200, models), *second_grant])

        def api(origin, method, path, body=None, bearer=None, **kwargs):
            if path == "/v1/models":
                self.assertTrue(kwargs["include_headers"])
                self.assertEqual("GET", method)
                probes.append((origin, bearer))
                status, names = next(replies)
                return status, {"data": [{"id": name} for name in names]}, {}
            self.assertEqual("admin", bearer)
            if method == "PUT":
                return 400, {}
            self.assertEqual("POST", method)
            if path == "/tokens":
                credentials.append(f"caller-{len(credentials)}")
                return 201, {"access_token": credentials[-1]}
            name = body["name"]
            if name.startswith("invalid-"):
                return (404 if name == "invalid-team" else 400), {}
            return 201, {"id": name, "adapter": body.get("adapter"), "has_secret": True}

        def client(base_url, api_key, max_retries):
            self.assertEqual(0, max_retries)
            clients.append((base_url, api_key))
            if len(clients) == 2:
                raise FirstRequest
            return nullcontext(Mock())

        shared.api = module.api = api
        module.OpenAI = client
        module.ThreadingHTTPServer = Mock(return_value=nullcontext(Mock(server_port=8080)))
        module.gateway = Mock(side_effect=[nullcontext((base, "admin", None)) for base in bases])
        env = {f"CLEVER_TEST_POSTGRES_{key}": "stub" for key in ("URL", "USER", "PASSWORD")}
        with patch.dict(module.os.environ, env), patch.object(shared.time, "sleep"), \
                self.assertRaises((FirstRequest, AssertionError)) as seen:
            module.exercise([Path("a"), Path("b")])
        for invocation in module.gateway.call_args_list:
            self.assertEqual("database", invocation.args[2].get("CLEVER_LLM_ACCOUNTING_MODE"))
        expected = [(bases[0], "caller-0")] * 2 + [(bases[1], "caller-0")] * 3
        if not denied and kind == "anthropic":
            expected.extend((base, "caller-1") for base in bases)
        self.assertEqual(expected, probes)
        self.assertEqual(2 if not denied and kind == "anthropic" else 1, len(credentials))
        self.assertIsInstance(seen.exception, AssertionError if denied else FirstRequest)
        self.assertEqual(0 if denied else 2, len(clients))

    def test_discovery_waits_for_each_replica_and_all_grants(self):
        for kind in ("embeddings", "responses", "anthropic"):
            with self.subTest(kind=kind):
                self.check_replicas(kind, denied=False)

    def test_terminal_peer_denial_stops_before_dispatch(self):
        for kind in ("embeddings", "responses", "anthropic"):
            with self.subTest(kind=kind):
                self.check_replicas(kind, denied=True)

    def test_policy_probe_issues_one_scoped_grant_then_only_reads_both_replicas(self):
        shared, _ = fixtures("embeddings")
        issue = Mock(return_value={"access_token": "probe"})
        replica = "http://127.0.0.1:8002"
        replies = [(401, {}, {}), (200, {"data": [{"id": "public"}]}, {}),
                   (200, {"data": []}, {}), (200, {"data": [{"id": "public"}]}, {})]
        shared.api = Mock(side_effect=replies)
        with patch.object(shared.time, "sleep"):
            shared.wait_model_update(issue, ("first", replica), "team", "model", "public")
        issue.assert_called_once()
        method, path, body, status = issue.call_args.args
        self.assertEqual(("POST", "/tokens", 201), (method, path, status))
        self.assertEqual(("team", ["llm.invoke"], ["model"]),
                         (body["team_id"], body["permissions"], body["allowed_model_ids"]))
        calls = shared.api.call_args_list
        self.assertEqual(["first", "first", replica, replica], [call.args[0] for call in calls])
        for call in calls:
            self.assertEqual(("GET", "/v1/models"), call.args[1:])
            self.assertEqual("probe", call.kwargs["bearer"])

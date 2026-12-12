"""Two-replica outage orchestration without invoking Docker, JVMs or live databases."""

from contextlib import contextmanager, nullcontext
import importlib.util
import os
from pathlib import Path
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, call, patch
from uuid import UUID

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


class BudgetPeerTest(unittest.TestCase):
    def setUp(self):
        self.clock = Clock()
        self.upstream = SimpleNamespace(calls=[], server_port=1234)
        self.replicas = [("a", "session-a", None), ("b", "session-b", None)]
        self.posts = []
        self.denial = {"error": {"code": "budget_exceeded", "type": "rate_limit_error",
                                 "message": "The team LLM spend budget is exhausted.", "param": None}}
        self.budget = {"version": 1, "period": "day", "estimated": "2", "remaining": "0",
                       "held": "0", "uncertain": "0", "resets_at_ms": 86400000}

    def configure(self, base, session, endpoint, key, *, team_name, before_token, token_name="sdk"):
        self.assertTrue(team_name.startswith("budget-"))
        self.assertEqual(token_name, team_name, "The outage fixture already owns the default token name")
        before_token("billing", "model")
        return {"token": {"teams": ["billing"]}, "access_token": "billing-token"}

    def post(self, base, method, path, data=None, bearer=None, **options):
        self.assertEqual((method, path, bearer), ("POST", "/v1/chat/completions", "billing-token"))
        self.posts.append(base)
        if len(self.posts) == 3:
            self.assertGreaterEqual(self.clock.now, 1)
            return 429, self.denial, {"x-clever-budget-period": "day", "x-clever-budget-resets-at-ms": "86400000",
                                      "retry-after": "300"}
        self.upstream.calls.append(base)
        return 200, {"usage": {"total_tokens": 5}}, {"x-clever-request-id": str(UUID(int=len(self.posts)))}

    def verify(self):
        root = "/teams/billing/llm/"

        def manage(base, method, path, data=None, bearer=None, **options):
            if method == "POST":
                return self.post(base, method, path, data, bearer, **options)
            self.assertEqual(bearer, "session-" + base)
            if method == "PUT":
                self.assertFalse(self.posts, "No configuration changes after warming the budget")
                self.assertEqual(base, "a")
                if path == root + "budget":
                    self.assertEqual(data["limit"], "2")
                    return 200, {"version": 1, "remaining": "2"}
                self.assertEqual(path, root + "pricing/provider?model=vendor-native")
                self.assertEqual(data["price"]["input_per_million"], "200000")
                self.assertEqual(data["price"]["output_per_million"], "200000")
                self.assertEqual(data["price"]["hold"], "1")
                return 200, {"version": 1}
            if path == root + "models/model":
                return 200, {"provider_id": "provider", "provider_model": "vendor-native"}
            self.assertEqual((base, method, path), ("b", "GET", root + "budget"))
            return 200, self.budget

        with (patch.object(smoke, "api", side_effect=manage),
              patch.object(smoke, "setup", side_effect=self.configure),
              patch.object(smoke, "wait_caller_snapshots") as ready,
              patch.object(smoke, "wait_for_settlements") as settled,
              patch.object(smoke, "time", self.clock)):
            smoke.verify_peer_budget(self.replicas, {"model": "chat"}, self.upstream)
        ready.assert_called_once()
        self.assertEqual(self.posts, ["b", "a", "b"])
        self.assertEqual(self.upstream.calls, ["b", "a"])
        self.assertEqual(settled.call_args_list, [
            call("billing", {str(UUID(int=1)): self.replicas[0]}),
            call("billing", {str(UUID(int=2)): self.replicas[1]}),
        ])

    def test_peer_denies_after_settled_spend_without_reconfiguring(self):
        self.verify()

    def test_stale_peer_must_not_retry_into_a_successful_denial(self):
        post = self.post

        def stale(*args, **kwargs):
            result = post(*args, **kwargs)
            if len(self.posts) == 3:
                self.upstream.calls.append("unexpected")
                return 200, {"usage": {"total_tokens": 5}}, {}
            return result

        self.post = stale
        with self.assertRaises(AssertionError):
            self.verify()
        self.assertEqual(self.posts, ["b", "a", "b"])

    def test_rejects_a_quota_error_and_an_unsettled_hold(self):
        self.denial["error"]["code"] = "quota_exceeded"
        with self.assertRaises(AssertionError):
            self.verify()
        self.assertEqual(len(self.posts), 3)
        self.setUp()
        self.budget.update(held="1", estimated="1")
        with self.assertRaises(AssertionError):
            self.verify()
        self.assertEqual(len(self.posts), 2)


class OutageWarmupTest(unittest.TestCase):
    def setUp(self):
        self.clock = Clock()
        self.upstream = Mock(server_port=1234)
        self.client = Mock()
        self.read = self.client.models.list
        self.read.return_value = listing("chat")
        self.chat = self.client.chat.completions.create
        self.chat.side_effect = self.infer
        self.peer = Mock()
        self.peer.models.list.return_value = listing("chat")
        self.peer.chat.completions.create.side_effect = self.infer
        self.humans = [Mock(), Mock()]
        self.gateways = []
        self.closed = []
        self.docker = Mock(side_effect=[Warmed(), None])
        self.api = Mock(side_effect=self.manage)
        self.budget_probe = Mock()
        self.reads = []
        self.quota_calls = []
        self.probe_results = [200, 200, 429, 429]
        self.clock.time = Mock(return_value=100)
        for human in self.humans:
            human.chat.completions.create.side_effect = failure(503, {})
        self.attempt = {"attempt": 1, "operation": "chat", "outcome": "success",
                        "usage_state": "provider_reported", "tokens": {"total": 5}}
        self.denial = {"error": {"message": "LLM quota exceeded.", "type": "rate_limit_error",
                                 "code": "quota_exceeded", "param": None}}

    @contextmanager
    def gateway(self, jar, root, settings):
        base = ("a", "b")[len(self.gateways)]
        self.gateways.append((root, settings))
        try:
            yield base, "session-" + base, Mock(**{"poll.return_value": None})
        finally:
            self.closed.append(base)

    def openai(self, *, base_url, api_key, max_retries, timeout):
        self.assertEqual(max_retries, 0)
        index = ("a/v1", "b/v1").index(base_url)
        if api_key == "bootstrap":
            return nullcontext((self.client, self.peer)[index])
        self.assertEqual(api_key, "human")
        return nullcontext(self.humans[index])

    def infer(self, **kwargs):
        if self.upstream.release.is_set():
            raise unauthorized()
        if not self.read.called or not self.peer.models.list.called:
            raise conflict()
        self.upstream.calls.append("chat")
        return SimpleNamespace(usage=SimpleNamespace(total_tokens=5))

    def verify(self, engine="postgresql"):
        prefix = "POSTGRES" if engine == "postgresql" else "MYSQL"
        settings = {f"CLEVER_TEST_{prefix}_{field}": value for field, value in
                    (("URL", "url"), ("USER", "user"), ("PASSWORD", "secret"))}
        settings["CLEVER_MYSQL_DRIVER_JAR"] = "driver"
        human = {"token": {"id": "human-id", "teams": ["team"], "allowed_model_ids": ["model"]},
                 "access_token": "human"}
        self.gateways.clear()
        self.closed.clear()
        with (patch.dict(os.environ, settings),
              patch.object(smoke, "ThreadingHTTPServer", return_value=nullcontext(self.upstream)),
              patch.object(smoke, "gateway", self.gateway),
              patch.object(smoke, "setup", return_value=human),
              patch.object(smoke, "verify_peer_budget", self.budget_probe),
              patch.object(smoke, "api", self.api),
              patch.object(smoke, "OpenAI", self.openai),
              patch.object(smoke, "subprocess", SimpleNamespace(run=self.docker)),
              patch.object(smoke, "time", self.clock)):
            try:
                smoke.verify("jar", engine, "container")
            finally:
                self.assertEqual(len(self.closed), len(self.gateways))
                for root, _ in self.gateways:
                    self.assertFalse(root.exists())
                self.upstream.shutdown.assert_called()

    def run_outage(self, engine="postgresql", *, duplicate=False, stale=False):
        self.docker.side_effect = None
        self.read.side_effect = [listing("chat"), conflict(), unauthorized()]
        self.peer.models.list.side_effect = [listing("chat"), failure(503, {}), unauthorized()]
        if stale:
            self.peer.models.list.side_effect = None

        def held(**kwargs):
            self.assertTrue(self.upstream.hold.is_set())
            self.upstream.arrived.set()
            self.assertTrue(self.upstream.release.wait(5))
            self.upstream.calls.append("held")
            raise conflict()

        self.client.with_options.return_value.chat.completions.create.side_effect = held
        self.client.chat.completions.with_raw_response.create.side_effect = self.raw
        self.peer.chat.completions.with_raw_response.create.side_effect = self.raw
        self.duplicate = duplicate
        self.verify(engine)

    def raw(self, **kwargs):
        self.assertEqual(self.docker.call_count, 1)
        self.assertGreaterEqual(self.clock.now, 6)
        number = len(self.upstream.calls)
        if self.duplicate and number == 4:
            number = 2
        reply = self.infer(**kwargs)
        return SimpleNamespace(parse=lambda: reply, headers={"x-clever-request-id": str(UUID(int=number))})

    def manage(self, base, method, path, data=None, bearer=None, **options):
        if method == "PUT":
            self.assertEqual(path, "/teams/team/llm/quotas/callers/human-id")
            self.assertEqual(data, {"version": 0, "daily_tokens": 5})
            return 200, {"version": 1, "daily_tokens": 5}
        if path == "/tokens":
            return 201, {"token": {"subject": "bootstrap", "id": "caller"}, "access_token": "bootstrap"}
        if method == "DELETE":
            self.assertEqual((base, bearer, path), ("b", "session-b", "/tokens/caller"))
            self.assertTrue(self.upstream.arrived.is_set())
            self.assertFalse(self.upstream.release.is_set())
            return 204, None
        if path == "/v1/chat/completions":
            self.assertEqual((method, bearer), ("POST", "human"))
            self.assertTrue(options["include_headers"])
            self.quota_calls.append(base)
            result = self.probe_results.pop(0)
            if result == 429:
                return 429, self.denial, {"x-ratelimit-scope": "daily_tokens", "x-ratelimit-limit": "5"}
            self.upstream.calls.append("quota")
            request_id = str(UUID(int=10 + len(self.quota_calls)))
            return result, {"usage": {"total_tokens": 5}}, {"x-clever-request-id": request_id}
        self.assertEqual(method, "GET")
        self.assertEqual(bearer, "session-" + base)
        self.assertEqual(self.docker.call_count, 2)
        prefix = "/teams/team/llm/usage/attempts?request_id="
        self.assertTrue(path.startswith(prefix))
        request_id = path.removeprefix(prefix)
        self.reads.append((base, UUID(request_id).int))
        return 200, {"request_id": request_id, "attempts": [self.attempt]}

    def check_restart(self):
        self.assertEqual(self.docker.call_args_list, [
            call(["docker", "stop", "--time", "1", "container"], check=True, capture_output=True),
            call(["docker", "start", "container"], check=True, capture_output=True),
        ])

    def test_one_restart_cross_reads_and_revocation(self):
        with patch("builtins.print") as output:
            self.run_outage()
        self.check_restart()
        self.assertEqual(self.reads, [("b", 2), ("b", 3), ("a", 4), ("a", 5), ("b", 11), ("a", 12)])
        self.assertEqual(self.quota_calls, ["a", "b", "a", "b"])
        self.assertEqual(self.upstream.calls, ["chat"] * 6 + ["held", "quota", "quota"])
        for human in self.humans:
            human.chat.completions.create.assert_called_once()
        for client in (self.client, self.peer):
            self.assertEqual(client.models.list.call_count, 3)
            self.assertEqual(client.chat.completions.create.call_count, 3)
            self.assertEqual(client.chat.completions.with_raw_response.create.call_count, 2)
        output.assert_any_call("postgresql: settled daily quota, peer HTTP 200, local HTTP 429")
        self.budget_probe.assert_called_once()

    def test_mysql_peer_may_observe_daily_limit_without_dispatch(self):
        self.probe_results = [200, 429, 429]
        with patch("builtins.print") as output:
            self.run_outage("mysql")
        self.check_restart()
        for _, settings in self.gateways:
            self.assertEqual(settings["CLEVER_MYSQL_DRIVER_JAR"], "driver")
        self.assertEqual(self.upstream.calls.count("quota"), 1)
        self.assertEqual(self.quota_calls, ["a", "b", "a"])
        output.assert_any_call("mysql: settled daily quota, peer HTTP 429, local HTTP 429")

    def test_same_day_peer_acceptance_must_still_exhaust_its_local_limit(self):
        self.probe_results = [200, 200, 429, 200]
        with self.assertRaisesRegex(AssertionError, "daily token limit"):
            self.run_outage()

    def test_midnight_rollover_is_not_a_quota_visibility_result(self):
        self.clock.time.side_effect = [86399, 86400]
        self.probe_results = [200, 200, 200, 429]
        with patch("builtins.print") as output:
            self.run_outage()
        output.assert_any_call("postgresql: UTC day changed, daily quota observations are not comparable")
        self.assertEqual(self.reads[-1], ("b", 13))

    def test_unrelated_peer_throttle_is_not_a_quota_refusal(self):
        self.probe_results = [200, 429]
        self.denial["error"]["code"] = "upstream_rate_limit"
        with self.assertRaises(AssertionError):
            self.run_outage()
        self.assertEqual(self.quota_calls, ["a", "b"])

    def test_peer_accepting_human_during_outage_still_restarts_database(self):
        self.humans[1].chat.completions.create.side_effect = None
        with self.assertRaisesRegex(AssertionError, "Human-delegated token was accepted"):
            self.run_outage()
        self.check_restart()
        self.assertEqual(self.upstream.calls, ["chat", "chat"])

    def test_duplicate_request_across_peers_fails_and_restarts_database(self):
        with self.assertRaises(AssertionError):
            self.run_outage(duplicate=True)
        self.check_restart()
        self.assertEqual(self.reads, [])

    def test_loopback_holds_reply_through_delete_and_both_revocation_probes(self):
        with smoke.ThreadingHTTPServer(("127.0.0.1", 0), smoke.HeldProvider) as server:
            server.calls = []
            server.hold = smoke.threading.Event()
            server.hold.set()
            server.arrived = smoke.threading.Event()
            server.release = smoke.threading.Event()
            worker = smoke.threading.Thread(target=server.serve_forever)
            worker.start()
            try:
                with (smoke.ThreadPoolExecutor(max_workers=1) as pool,
                      patch.object(server.release, "wait", wraps=server.release.wait) as wait):
                    result = pool.submit(smoke.api, f"http://127.0.0.1:{server.server_port}", "POST",
                                         "/v1/chat/completions", {"messages": [{"content": "held"}]})
                    try:
                        self.assertTrue(server.arrived.wait(3))
                        self.assertEqual(server.calls, [])
                        self.assertFalse(result.done())
                    finally:
                        server.release.set()
                    status, body = result.result(timeout=3)
                    self.assertEqual((status, body["usage"]["total_tokens"], len(server.calls)), (200, 5, 1))
                    # Leave headroom for scheduling after DELETE (5s) and shared discovery (10s).
                    self.assertTrue(15 < wait.call_args.args[0] < 20)
            finally:
                server.shutdown()
                worker.join()

    def test_peer_accepting_a_new_chat_after_observed_revocation_fails(self):
        def stale_chat(**kwargs):
            if not self.upstream.release.is_set():
                return self.infer(**kwargs)
            self.upstream.calls.append("stale")

        self.peer.chat.completions.create.side_effect = stale_chat
        with self.assertRaisesRegex(AssertionError, "revoked caller was accepted"):
            self.run_outage()
        self.assertEqual(self.upstream.calls[-1], "stale")
        self.assertEqual(self.quota_calls, [])

    def test_stale_peer_fails_and_releases_inflight_request(self):
        with self.assertRaisesRegex(AssertionError, "Revoked caller remained usable"):
            self.run_outage(stale=True)
        self.check_restart()
        self.assertTrue(self.upstream.release.is_set())
        self.assertFalse(self.upstream.hold.is_set())
        self.assertEqual(self.upstream.calls[-1], "held")
        self.assertLess(self.clock.now, 17)

    def test_settlement_requires_matching_request_and_one_reported_success(self):
        for request_id, attempts in (("wrong", [self.attempt]), ("id", [self.attempt] * 2),
                                     ("id", [dict(self.attempt, tokens={"total": 4})]),
                                     ("id", [dict(self.attempt, outcome="failure")]),
                                     ("id", [dict(self.attempt, usage_state="estimated")])):
            with self.subTest(request_id=request_id, attempts=attempts):
                result = {"request_id": request_id, "attempts": attempts}
                with patch.object(smoke, "api", return_value=(200, result)), self.assertRaises(AssertionError):
                    smoke.wait_for_settlements("team", {"id": ("a", "session-a", None)})

    def test_recovery_polls_only_reads_with_a_shared_deadline(self):
        pending = {"request_id": "id", "attempts": [{"outcome": "pending"}]}
        reads = Mock(side_effect=[smoke.URLError("recovering"), (503, None), (200, pending),
                                  (200, {"request_id": "id", "attempts": [self.attempt]})])
        with patch.object(smoke, "api", reads), patch.object(smoke, "time", self.clock):
            smoke.wait_for_settlements("team", {"id": ("a", "session-a", None)})
            self.assertEqual(reads.call_count, 4)
            reads.side_effect = TimeoutError()
            with self.assertRaises(TimeoutError):
                smoke.wait_for_settlements("team", {"id": ("b", "session-b", None)})
        self.assertTrue(all(item.args[1] == "GET" for item in reads.call_args_list))
        self.assertLess(reads.call_args.kwargs["timeout_seconds"], 1)

    def test_publication_race_is_absorbed_by_discovery_before_one_chat(self):
        self.read.side_effect = [unauthorized(), conflict(), failure(503, {"detail": "Data-plane snapshot unavailable"}),
                                 listing("chat")]
        self.peer.models.list.side_effect = [conflict(), listing("chat")]
        with self.assertRaises(Warmed):
            self.verify()
        self.assertEqual(self.read.call_count, 4)
        self.chat.assert_called_once_with(model="chat", messages=[{"role": "user", "content": "outage"}])
        self.assertEqual(self.peer.models.list.call_count, 2)
        self.peer.chat.completions.create.assert_called_once_with(**self.chat.call_args.kwargs)
        self.assertEqual(self.upstream.calls, ["chat", "chat"])
        (first, settings), (second, shared) = self.gateways
        self.assertNotEqual(first, second)
        self.assertEqual(settings, shared)
        self.assertEqual(self.closed, ["b", "a"])

    def test_peer_grant_must_be_exact_before_either_warm_inference(self):
        self.peer.models.list.return_value = listing("chat", "hidden")
        with self.assertRaisesRegex(AssertionError, "Unexpected bootstrap model grants"):
            self.verify()
        self.chat.assert_not_called()
        self.peer.chat.completions.create.assert_not_called()
        self.docker.assert_not_called()

    def test_peer_inference_conflict_is_not_replayed(self):
        self.peer.chat.completions.create.side_effect = [conflict(), AssertionError("peer was replayed")]
        with self.assertRaises(sdk.APIStatusError):
            self.verify()
        self.chat.assert_called_once()
        self.peer.chat.completions.create.assert_called_once()
        self.docker.assert_not_called()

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

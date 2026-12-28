"""Memory and database outage orchestration without invoking Docker, JVMs or live databases."""

from contextlib import contextmanager, nullcontext
from concurrent.futures import Future
import importlib.util
import io
import json
import os
from pathlib import Path
import sys
import tempfile
import threading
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


class HeldRequestDiagnosticsTest(unittest.TestCase):
    def setUp(self):
        self.clock = Clock()
        self.clock.now = 0
        self.arrived = Mock()
        self.arrived.is_set.return_value = False
        self.arrived.wait.side_effect = self.clock.sleep
        self.upstream = SimpleNamespace(arrived=self.arrived)
        self.future = Future()
        self.processes = [Mock(**{"poll.return_value": None}), Mock(**{"poll.return_value": 17})]
        self.replicas = [("a", "private-session-a", self.processes[0]),
                         ("b", "private-session-b", self.processes[1])]
        self.stderr = io.StringIO()

    def diagnose(self, roots):
        with patch.object(smoke, "time", self.clock), patch.object(sys, "stderr", self.stderr):
            with self.assertRaisesRegex(AssertionError, "provider did not receive the held request") as raised:
                smoke.wait_for_held_request("mysql", self.upstream, self.future, roots, self.replicas)
        self.assertNotIn("private-secret", str(raised.exception))
        report = json.loads(self.stderr.getvalue())
        self.assertEqual(report["engine"], "mysql")
        self.assertEqual([item["running"] for item in report["replicas"]], [True, False])
        self.assertNotIn("private-session", self.stderr.getvalue())
        return report

    def test_arrived_request_does_not_consume_its_pending_result(self):
        arrived = threading.Event()
        arrived.set()
        self.upstream.arrived = arrived
        with patch.object(self.future, "result", wraps=self.future.result) as result:
            smoke.wait_for_held_request("mysql", self.upstream, self.future, [], self.replicas)
        result.assert_not_called()
        self.assertFalse(self.future.done())

    def test_early_api_rejection_is_reported_without_waiting_or_leaking_its_body(self):
        for status, code in ((401, "invalid_api_key"), (409, "policy_changed"), (503, "service_unavailable")):
            with self.subTest(status=status):
                self.setUp()
                error = failure(status, {"error": {"code": code, "message": "private-secret"}},
                                {"authorization": "Bearer private-secret"})
                self.future.set_exception(error)
                report = self.diagnose([Path("missing-a"), Path("missing-b")])
                self.assertEqual(report["request"]["state"], "failed")
                self.assertEqual(report["request"]["status"], status)
                self.assertEqual(report["request"]["code"], code)
                self.assertNotIn("private-secret", self.stderr.getvalue())
                self.arrived.wait.assert_not_called()

    def test_unrecognized_error_code_cannot_inject_diagnostic_text(self):
        for code in ("private-secret", {"private-secret": True}, ["private-secret"]):
            with self.subTest(code=code):
                self.setUp()
                self.future.set_exception(failure(503, {"error": {"code": code, "message": "private-secret"}}))
                report = self.diagnose([Path("missing-a"), Path("missing-b")])
                self.assertEqual(report["request"]["status"], 503)
                self.assertEqual(report["request"]["code"], "unrecognized")
                self.assertNotIn("private-secret", self.stderr.getvalue())

    def test_connection_failure_reports_only_its_exception_type(self):
        self.future.set_exception(TimeoutError("private-secret"))
        report = self.diagnose([Path("missing-a"), Path("missing-b")])
        self.assertEqual(report["request"], {"state": "failed", "exception": "TimeoutError"})
        self.assertNotIn("private-secret", self.stderr.getvalue())
        self.arrived.wait.assert_not_called()

    def test_completed_request_without_provider_arrival_still_fails(self):
        self.future.set_result(SimpleNamespace(private="private-secret"))
        report = self.diagnose([Path("missing-a"), Path("missing-b")])
        self.assertEqual(report["request"], {"state": "completed"})
        self.assertNotIn("private-secret", self.stderr.getvalue())
        self.arrived.wait.assert_not_called()

    def test_pending_request_retains_the_original_ten_second_deadline(self):
        report = self.diagnose([Path("missing-a"), Path("missing-b")])
        self.assertEqual(report["request"], {"state": "pending"})
        self.assertAlmostEqual(self.clock.now, 10)
        self.assertFalse(self.future.done())
        self.assertTrue(all(0 < item.args[0] <= 0.05 for item in self.arrived.wait.call_args_list))

    def test_log_diagnostics_are_bounded_and_exclude_messages_and_credentials(self):
        self.future.set_exception(TimeoutError("private-secret"))
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            old = "2026-12-14 00:00:00 WARN [old] outside.tail.OldLogger - private-secret\n"
            tail = ("2026-12-14 00:00:01 INFO [main] private.secret.Logger - private-secret\n"
                    "2026-12-14 00:00:02 WARN [refresh] i.f.c.snapshot.BoundedSnapshot - private-secret\n"
                    "java.sql.SQLTransientConnectionException: private-secret\n"
                    "    at private.secret.Stack.run(Stack.java:1)\n")
            (root / "server.log").write_text(old + "private-secret\n" * 1200 + tail)
            report = self.diagnose([root, root / "missing"])
        diagnostics = json.dumps(report["replicas"][0]["diagnostics"])
        self.assertIn("BoundedSnapshot", diagnostics)
        self.assertIn("SQLTransientConnectionException", diagnostics)
        self.assertNotIn("OldLogger", diagnostics)
        self.assertNotIn("private", self.stderr.getvalue())
        self.assertEqual(report["replicas"][1]["diagnostics"], [])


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
        self.recovery_clients = [Mock(), Mock()]
        for client in self.recovery_clients:
            client.models.list.return_value = listing("chat")
        self.recovery_created = False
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
            human.models.list.return_value = listing("chat")
            human.chat.completions.with_raw_response.create.side_effect = self.raw
        self.live = Mock()
        self.live.models.list.return_value = listing("chat")
        self.live.chat.completions.create.side_effect = failure(503, {})
        self.attempt = {"attempt": 1, "operation": "chat", "outcome": "success",
                        "usage_state": "provider_reported", "tokens": {"total": 5}}
        self.denial = {"error": {"message": "LLM quota exceeded.", "type": "rate_limit_error",
                                 "code": "quota_exceeded", "param": None}}

    @contextmanager
    def gateway(self, jar, root, settings):
        base = ("a", "b", "live")[len(self.gateways)]
        self.gateways.append((root, settings))
        try:
            yield base, "session-" + base, Mock(**{"poll.return_value": None})
        finally:
            self.closed.append(base)

    def openai(self, *, base_url, api_key, max_retries, timeout):
        self.assertEqual(max_retries, 0)
        if base_url == "live/v1":
            self.assertEqual(api_key, "delegated")
            self.assertGreater(timeout, 10)
            return nullcontext(self.live)
        index = ("a/v1", "b/v1").index(base_url)
        if api_key == "bootstrap":
            return nullcontext((self.client, self.peer)[index])
        if api_key == "recovery-bootstrap":
            return nullcontext(self.recovery_clients[index])
        self.assertEqual(api_key, "delegated")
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
        human = {"token": {"id": "human-id", "subject": "owner", "teams": ["team"], "allowed_model_ids": ["model"]},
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

    def run_outage(self, engine="postgresql", *, duplicate=False, stale=False, held_error=None):
        self.docker.side_effect = None
        self.read.side_effect = [listing("chat"), conflict(), unauthorized()]
        self.peer.models.list.side_effect = [listing("chat"), failure(503, {}), unauthorized()]
        if stale:
            self.peer.models.list.side_effect = None

        def held(**kwargs):
            self.assertTrue(self.upstream.hold.is_set())
            self.assertTrue(self.recovery_created, "Held request preceded recovery publication")
            for client in self.recovery_clients:
                self.assertTrue(client.models.list.called, "Held request preceded peer recovery discovery")
            if held_error is not None:
                raise held_error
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
        if self.duplicate and number == 5:
            number = 2
        reply = self.infer(**kwargs)
        return SimpleNamespace(parse=lambda: reply, headers={"x-clever-request-id": str(UUID(int=number))})

    def manage(self, base, method, path, data=None, bearer=None, **options):
        if method == "PUT":
            self.assertEqual(path, "/teams/team/llm/quotas/callers/human-id")
            self.assertEqual(data, {"version": 0, "daily_tokens": 5})
            return 200, {"version": 1, "daily_tokens": 5}
        if path == "/tokens":
            if data["name"] == "outage-human":
                self.assertEqual((base, method, bearer), ("a", "POST", "session-a"))
                self.assertEqual(data, {"name": "outage-human", "team_id": "team",
                                        "permissions": ["llm.invoke"], "allowed_model_ids": ["model"]})
                return 201, {"token": {"id": "delegated-id", "subject": "owner"}, "access_token": "delegated"}
            if data["name"] == "outage-recovery-probe":
                self.assertEqual(self.docker.call_count, 2)
                self.assertEqual(len(self.reads), 6)
                self.assertEqual((base, method), ("a", "POST"))
                self.assertEqual(bearer, self.gateways[0][1]["CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN"])
                self.assertEqual(data, {"name": "outage-recovery-probe", "team_id": "team",
                                        "permissions": ["llm.invoke"], "allowed_model_ids": ["model"]})
                self.recovery_created = True
                return 201, {"token": {"subject": "bootstrap", "id": "recovery-caller"},
                             "access_token": "recovery-bootstrap"}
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
        self.assertEqual(self.reads, [("b", 2), ("b", 3), ("b", 4), ("a", 5), ("a", 6), ("a", 7),
                                      ("b", 11), ("a", 12)])
        self.assertEqual(self.quota_calls, ["a", "b", "a", "b"])
        self.assertEqual(self.upstream.calls, ["chat"] * 8 + ["held", "quota", "quota"])
        for human in self.humans:
            human.models.list.assert_called_once()
            human.chat.completions.with_raw_response.create.assert_called_once()
        self.live.models.list.assert_called_once()
        self.live.chat.completions.create.assert_called_once()
        for client in (self.client, self.peer):
            self.assertEqual(client.models.list.call_count, 3)
            self.assertEqual(client.chat.completions.create.call_count, 3)
            self.assertEqual(client.chat.completions.with_raw_response.create.call_count, 2)
        output.assert_any_call("postgresql: settled daily quota, peer HTTP 200, local HTTP 429")
        self.budget_probe.assert_called_once()

    def test_recovery_is_observed_on_both_replicas_before_the_held_request(self):
        with patch("builtins.print"):
            self.run_outage()
        self.assertTrue(self.recovery_created, "No recovery publication was created after settlement")
        for client in self.recovery_clients:
            client.models.list.assert_called_once()
            client.chat.completions.create.assert_not_called()
        deletions = [item for item in self.api.call_args_list if item.args[1] == "DELETE"]
        self.assertEqual([item.args[2] for item in deletions], ["/tokens/caller"])
        self.assertEqual(self.upstream.calls, ["chat"] * 8 + ["held", "quota", "quota"])

    def test_recovery_discovery_retries_only_reads_until_both_publications_are_visible(self):
        self.recovery_clients[0].models.list.side_effect = [
            unauthorized(), conflict(), failure(503, {"detail": "Data-plane snapshot unavailable"}), listing("chat")]
        self.recovery_clients[1].models.list.side_effect = [unauthorized(), listing("chat")]
        with patch("builtins.print"):
            self.run_outage()
        self.assertEqual([client.models.list.call_count for client in self.recovery_clients], [4, 2])
        for client in self.recovery_clients:
            client.chat.completions.create.assert_not_called()
            client.with_options.assert_not_called()
        creations = [item for item in self.api.call_args_list if item.args[1:3] == ("POST", "/tokens")]
        self.assertEqual(len(creations), 3, "Recovery publication must be created exactly once")
        self.client.with_options.return_value.chat.completions.create.assert_called_once()
        self.assertEqual(self.upstream.calls, ["chat"] * 8 + ["held", "quota", "quota"])
        self.check_restart()

    def assert_no_held_request_or_revocation(self):
        self.client.with_options.assert_not_called()
        self.assertFalse(any(item.args[1] == "DELETE" for item in self.api.call_args_list))
        self.budget_probe.assert_not_called()
        self.assertFalse(self.upstream.hold.is_set())
        self.assertEqual(self.upstream.calls, ["chat"] * 8)
        for client in self.recovery_clients:
            client.chat.completions.create.assert_not_called()
        self.check_restart()

    def test_recovery_discovery_rejects_extra_grants_and_unrelated_errors_before_held_dispatch(self):
        for index in (0, 1):
            for result in (listing("chat", "hidden"), failure(429, {}),
                           failure(409, {"error": {"code": "policy_changed", "retryable": True}})):
                with self.subTest(replica=index, result=result):
                    self.setUp()
                    self.recovery_clients[index].models.list.side_effect = [result]
                    with self.assertRaises((AssertionError, sdk.APIStatusError)):
                        self.run_outage()
                    self.assertTrue(self.recovery_created)
                    self.recovery_clients[index].models.list.assert_called_once()
                    self.assert_no_held_request_or_revocation()

    def test_recovery_discovery_deadline_bounds_reads_and_preserves_cleanup(self):
        self.recovery_clients[1].models.list.side_effect = unauthorized()
        with self.assertRaisesRegex(TimeoutError, "Caller snapshot did not become ready"):
            self.run_outage()
        self.recovery_clients[0].models.list.assert_called_once()
        probes = self.recovery_clients[1].models.list.call_args_list
        self.assertLessEqual(len(probes), 151)
        self.assertTrue(all(0 < item.kwargs["timeout"] <= 5 for item in probes))
        self.assertLess(probes[-1].kwargs["timeout"], probes[0].kwargs["timeout"])
        self.assert_no_held_request_or_revocation()

    def test_recovery_discovery_cannot_dispatch_upstream(self):
        def unexpected_dispatch(**options):
            self.upstream.calls.append("unexpected")
            return listing("chat")

        self.recovery_clients[0].models.list.side_effect = unexpected_dispatch
        with self.assertRaisesRegex(AssertionError, "Model discovery dispatched upstream"):
            self.run_outage()
        self.client.with_options.assert_not_called()
        self.assertFalse(any(item.args[1] == "DELETE" for item in self.api.call_args_list))
        self.assertEqual(self.upstream.calls, ["chat"] * 8 + ["unexpected"])
        self.check_restart()

    def test_recovery_publication_failure_is_not_replayed_or_used_for_inference(self):
        manage = self.manage
        for status, subject in ((503, "bootstrap"), (201, "human")):
            with self.subTest(status=status, subject=subject):
                self.setUp()

                def rejected_publication(base, method, path, data=None, bearer=None, **options):
                    result = manage(base, method, path, data, bearer, **options)
                    if path == "/tokens" and data["name"] == "outage-recovery-probe":
                        return status, {"token": {"subject": subject}, "access_token": "recovery-bootstrap"}
                    return result

                self.api.side_effect = rejected_publication
                with self.assertRaises(AssertionError):
                    self.run_outage()
                creations = [item for item in self.api.call_args_list if item.args[1:3] == ("POST", "/tokens")]
                self.assertEqual(len(creations), 3)
                for client in self.recovery_clients:
                    client.models.list.assert_not_called()
                self.assert_no_held_request_or_revocation()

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

    def test_held_request_rejection_keeps_single_dispatch_and_releases_cleanup(self):
        held_client = self.client.with_options.return_value

        def prepare_held_client(**options):
            self.upstream.arrived.wait = Mock(return_value=False)
            return held_client

        self.client.with_options.side_effect = prepare_held_client
        output = io.StringIO()
        with patch.object(sys, "stderr", output):
            with self.assertRaisesRegex(AssertionError, "provider did not receive the held request"):
                self.run_outage("mysql", held_error=conflict())
        report = json.loads(output.getvalue())
        self.assertEqual(report["request"]["state"], "failed")
        self.assertEqual((report["request"]["status"], report["request"]["code"]), (409, "policy_changed"))
        self.client.with_options.return_value.chat.completions.create.assert_called_once()
        self.assertFalse(any(item.args[1] == "DELETE" for item in self.api.call_args_list))
        self.assertTrue(self.upstream.release.is_set())
        self.assertFalse(self.upstream.hold.is_set())
        self.assertEqual(self.upstream.calls, ["chat"] * 8)
        self.check_restart()
        self.budget_probe.assert_not_called()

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

    def test_memory_peer_rejecting_human_during_outage_still_restarts_database(self):
        self.humans[1].chat.completions.with_raw_response.create.side_effect = failure(503, {})
        with self.assertRaises(sdk.APIStatusError):
            self.run_outage()
        self.check_restart()
        self.humans[1].chat.completions.with_raw_response.create.assert_called_once()
        self.assertEqual(self.reads, [])

    def test_database_accepting_human_during_outage_still_restarts_database(self):
        self.live.chat.completions.create.side_effect = None
        with self.assertRaisesRegex(AssertionError, "Human-delegated token was accepted"):
            self.run_outage()
        self.check_restart()
        self.assertEqual(self.upstream.calls, ["chat", "chat"])

    def test_database_control_rejects_an_outage_503_after_dispatch(self):
        def dispatched(**kwargs):
            self.upstream.calls.append("unexpected")
            raise failure(503, {})

        self.live.chat.completions.create.side_effect = dispatched
        with self.assertRaisesRegex(AssertionError, "database control dispatched"):
            self.run_outage()
        self.check_restart()
        self.live.chat.completions.create.assert_called_once()
        self.assertEqual(self.reads, [])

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
        self.assertEqual(len(self.gateways), 3, "Missing independent database-mode control")
        (first, settings), (second, shared), (live, database) = self.gateways
        self.assertEqual(len({first, second, live}), 3)
        self.assertEqual(settings, shared)
        self.assertNotIn("CLEVER_LLM_ACCOUNTING_MODE", settings)
        self.assertEqual(database, dict(settings, CLEVER_LLM_ACCOUNTING_MODE="database"))
        self.assertEqual(self.closed, ["live", "b", "a"])

    def test_peer_grant_must_be_exact_before_either_warm_inference(self):
        self.peer.models.list.return_value = listing("chat", "hidden")
        with self.assertRaisesRegex(AssertionError, "Unexpected model grants"):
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

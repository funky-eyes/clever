#!/usr/bin/env python3
"""Compare two default memory replicas and a database control across one real database restart."""

import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from datetime import datetime, timezone
from http.server import ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import secrets
import signal
import subprocess
import sys
import tempfile
import threading
import time
from urllib.error import URLError
from uuid import UUID

from openai import APIStatusError, OpenAI
from smoke_llm_openai_sdk import Provider, api, gateway, setup, wait_caller_snapshots


class HeldProvider(Provider):
    def do_GET(self):
        self.server.calls.append((self.path, self.headers, None))
        self.send_error(405, "Model discovery must stay local")

    def do_POST(self):
        if self.server.hold.is_set():
            self.server.arrived.set()
            # Cover DELETE (5s) plus shared revocation discovery (10s) within the 20s upstream limit.
            if not self.server.release.wait(18):
                raise TimeoutError("Held provider response was not released")
        super().do_POST()


def assert_policy_changed(error):
    assert error.status_code == 409 and error.code == "policy_changed", error
    body = error.response.json()
    assert body == {"error": {"code": "policy_changed", "outcome": "unknown", "retryable": False}}, body
    assert body["error"]["retryable"] is False
    assert error.response.headers.get("x-should-retry") == "false"
    assert error.response.headers.get("content-type") == "application/json; charset=utf-8"
    assert "no-store" in {
        value.strip().lower() for value in error.response.headers.get("cache-control", "").split(",")
    }


def recent_server_diagnostics(root):
    """Keep bounded log signatures, excluding messages, SQL and credentials."""
    try:
        with (root / "server.log").open("rb") as log:
            log.seek(0, os.SEEK_END)
            log.seek(max(0, log.tell() - 8192))
            tail = log.read(8192).decode("utf-8", errors="replace")
    except OSError:
        return []
    warnings = re.findall(r"\b(WARN|ERROR)\s+\[[^\r\n]*\]\s+([\w.$]+) -", tail)
    exceptions = re.findall(r"^(?:Caused by: )?([\w.$]+(?:Exception|Error))(?::|$)", tail, re.MULTILINE)
    return sorted(set([f"{level} {logger}" for level, logger in warnings] + exceptions))


def wait_for_held_request(engine, upstream, inflight, roots, replicas):
    """Observe dispatch or an early failure without replaying the inference."""
    deadline = time.monotonic() + 10
    while not upstream.arrived.is_set():
        remaining = deadline - time.monotonic()
        if inflight.done() or remaining <= 0:
            break
        upstream.arrived.wait(min(0.05, remaining))
    if upstream.arrived.is_set():
        return
    request = {"state": "pending"}
    if inflight.done():
        try:
            inflight.result()
        except APIStatusError as error:
            codes = {"invalid_api_key", "policy_changed", "service_unavailable", "quota_exceeded", "budget_exceeded"}
            request = {"state": "failed", "status": error.status_code,
                       "code": error.code if isinstance(error.code, str) and error.code in codes else "unrecognized"}
        except Exception as error:
            request = {"state": "failed", "exception": type(error).__name__}
        else:
            request = {"state": "completed"}
    report = {"engine": engine, "request": request, "provider_calls": len(getattr(upstream, "calls", [])),
              "replicas": [{"running": process.poll() is None, "diagnostics": recent_server_diagnostics(root)}
                           for root, (_, _, process) in zip(roots, replicas, strict=True)]}
    print(json.dumps(report), file=sys.stderr, flush=True)
    raise AssertionError(f"{engine}: provider did not receive the held request")


def wait_for_chat(client, upstream, *, expected_calls=0):
    """Observe the caller and its exact grant without dispatching inference."""
    deadline = time.monotonic() + 15
    while True:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError("Caller snapshot did not become ready")
        try:
            models = client.models.list(timeout=min(5, remaining))
        except APIStatusError as error:
            if error.status_code == 409:
                assert_policy_changed(error)
            elif error.status_code == 401:
                assert error.code == "invalid_api_key" and error.response.json() == {"error": {
                    "type": "authentication_error", "code": "invalid_api_key", "param": None,
                    "message": "A valid Clever API token is required.",
                }}, error
            elif error.status_code == 503:
                assert error.response.json() == {"detail": "Data-plane snapshot unavailable"}, error
            else:
                raise
        else:
            assert [model.id for model in models.data] == ["chat"], "Unexpected model grants"
            return
        finally:
            assert len(upstream.calls) == expected_calls, "Model discovery dispatched upstream"
        time.sleep(0.1)


def require_human_outage(client, args):
    # The authorization store can wait 10 seconds for a database connection.
    try:
        client.chat.completions.create(**args)
    except APIStatusError as error:
        assert error.status_code == 503, (error.status_code, error.code)
    else:
        raise AssertionError("Human-delegated token was accepted during the outage")


def wait_for_settlements(team, pending):
    """Check each acknowledged request via the other replica's management endpoint."""
    deadline = time.monotonic() + 60
    while pending:
        for request_id, (base, session, _) in tuple(pending.items()):
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise TimeoutError(f"{len(pending)} deferred settlements did not recover")
            try:
                status, result = api(base, "GET", f"/teams/{team}/llm/usage/attempts?request_id={request_id}",
                                     bearer=session, timeout_seconds=min(5, remaining))
            except (URLError, TimeoutError):
                continue
            if status != 200:
                continue
            assert result["request_id"] == request_id
            attempts = result["attempts"]
            assert len(attempts) <= 1, "Duplicate attempts for a request"
            if not attempts or attempts[0]["outcome"] == "pending":
                continue
            attempt, = attempts
            assert attempt["attempt"] == 1 and attempt["operation"] == "chat"
            assert attempt["outcome"] == "success" and attempt["usage_state"] == "provider_reported"
            assert attempt["tokens"]["total"] == 5
            del pending[request_id]
        if pending:
            time.sleep(0.25)


def wait_for_revocation(clients, upstream):
    # HeldProvider records the in-flight chat only after it is released.
    before = len(upstream.calls)
    deadline = time.monotonic() + 10
    for client in clients:
        while True:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise AssertionError("Revoked caller remained usable")
            try:
                client.models.list(timeout=min(5, remaining))
            except APIStatusError as error:
                if error.status_code == 401:
                    assert error.code == "invalid_api_key"
                    break
                if error.status_code == 409:
                    assert_policy_changed(error)
                else:
                    assert error.status_code == 503, (error.status_code, error.code)
            finally:
                assert len(upstream.calls) == before, "Model lookup dispatched upstream"
            time.sleep(0.1)


def observe_daily_quota(engine, replicas, team, bearer, args, upstream):
    """Report peer visibility after durable settlement without requiring global admission."""
    first, second = replicas
    seen = set()

    def attempt(source, peer):
        before = len(upstream.calls)
        status, body, headers = api(source[0], "POST", "/v1/chat/completions", args,
                                    bearer=bearer, include_headers=True)
        if status == 429:
            assert body == {"error": {"message": "LLM quota exceeded.", "type": "rate_limit_error",
                                      "code": "quota_exceeded", "param": None}}
            assert headers["x-ratelimit-scope"] == "daily_tokens" and headers["x-ratelimit-limit"] == "5"
            assert len(upstream.calls) == before, "Quota refusal dispatched upstream"
        else:
            assert status == 200 and body["usage"]["total_tokens"] == 5, status
            assert len(upstream.calls) == before + 1
            request_id = headers["x-clever-request-id"]
            assert str(UUID(request_id)) == request_id and request_id not in seen
            seen.add(request_id)
            wait_for_settlements(team, {request_id: peer})
        return status

    day = time.time() // 86400
    initial = attempt(first, second)
    assert initial == 200
    peer = attempt(second, first)
    local = attempt(first, second)
    peer_local = attempt(second, first) if peer == 200 else peer
    if time.time() // 86400 != day:
        print(f"{engine}: UTC day changed, daily quota observations are not comparable")
    else:
        assert local == peer_local == 429, "A replica did not enforce its daily token limit"
        print(f"{engine}: settled daily quota, peer HTTP {peer}, local HTTP {local}")


def verify_peer_budget(replicas, args, upstream):
    """B warms its own budget. Only A's settled spend can exhaust the rest."""
    first, second = replicas
    base, session, _ = first

    def configure(team, model):
        root = f"/teams/{team}/llm/"
        status, item = api(base, "GET", root + "models/" + model, bearer=session)
        assert status == 200 and item["provider_model"] == "vendor-native"
        # The fixture reports two input and three output tokens, costing USD 1 per call.
        status, price = api(base, "PUT", root + f"pricing/{item['provider_id']}?model=vendor-native", {
            "version": 0, "price": {"currency": "USD", "input_per_million": "200000",
                                    "output_per_million": "200000", "hold": "1"},
        }, bearer=session)
        assert status == 200 and price["version"] == 1
        # Keep this probe away from local midnight, even when CI runs at the UTC boundary.
        zone = "UTC" if datetime.now(timezone.utc).hour < 22 else "Asia/Tokyo"
        status, policy = api(base, "PUT", root + "budget", {
            "version": 0, "currency": "USD", "period": "day", "timezone": zone, "limit": "2",
        }, bearer=session)
        assert status == 200 and policy["version"] == 1 and policy["remaining"] == "2"

    # Publish the caller last. Discovery of this grant implies both policies were already present.
    # Token names are unique per subject, including across the two independent test teams.
    name = "budget-" + secrets.token_hex(5)
    token = setup(base, session, f"http://127.0.0.1:{upstream.server_port}/v1/", secrets.token_urlsafe(32),
                  team_name=name, before_token=configure, token_name=name)
    team, = token["token"]["teams"]
    bearer = token["access_token"]
    before = len(upstream.calls)
    wait_caller_snapshots([second[0], first[0]], bearer, ["chat"])
    assert len(upstream.calls) == before
    seen = set()
    for source, peer in ((second, first), (first, second)):
        status, body, headers = api(source[0], "POST", "/v1/chat/completions", args,
                                    bearer=bearer, include_headers=True)
        assert status == 200 and body["usage"]["total_tokens"] == 5, status
        request_id = headers["x-clever-request-id"]
        assert str(UUID(request_id)) == request_id and request_id not in seen
        seen.add(request_id)
        assert len(upstream.calls) == before + len(seen)
        wait_for_settlements(team, {request_id: peer})

    status, budget = api(second[0], "GET", f"/teams/{team}/llm/budget", bearer=second[1])
    assert status == 200 and budget["version"] == 1 and budget["estimated"] == "2"
    assert budget["held"] == budget["uncertain"] == budget["remaining"] == "0"
    # The management read is durable, not a publication barrier. Allow eight 250 ms refresh
    # intervals, then probe exactly once. Retrying inference would mask an extra dispatch.
    time.sleep(2)
    status, body, headers = api(second[0], "POST", "/v1/chat/completions", args,
                                bearer=bearer, include_headers=True)
    assert len(upstream.calls) == before + 2, "Peer budget refusal dispatched upstream"
    assert status == 429 and body["error"]["code"] == "budget_exceeded", status
    assert headers["x-clever-budget-period"] == "day" and int(headers["retry-after"]) > 0
    assert int(headers["x-clever-budget-resets-at-ms"]) == budget["resets_at_ms"]


def verify(jar, engine, container):
    prefix = "POSTGRES" if engine == "postgresql" else "MYSQL"
    settings = {
        "CLEVER_DB_DIALECT": engine,
        "CLEVER_DB_URL": os.environ[f"CLEVER_TEST_{prefix}_URL"],
        "CLEVER_DB_USER": os.environ[f"CLEVER_TEST_{prefix}_USER"],
        "CLEVER_DB_PASSWORD": os.environ[f"CLEVER_TEST_{prefix}_PASSWORD"],
        "CLEVER_JWT_SECRET": secrets.token_urlsafe(48),
        "CLEVER_ENCRYPTION_KEY": base64.b64encode(os.urandom(32)).decode(),
        "CLEVER_BOOTSTRAP_ADMIN_PASSWORD": secrets.token_urlsafe(32),
        "CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN": secrets.token_urlsafe(32),
        "CLEVER_SNAPSHOT_REFRESH_INTERVAL_MS": "250",
        # This restart scenario explicitly allocates time for database recovery. The default
        # retry budget is lower; its exhaustion and drop behavior is tested separately.
        "CLEVER_LLM_USAGE_WRITE_MAX_RETRIES": "120",
        "CLEVER_UPSTREAM_REQUEST_TIMEOUT_MS": "20000",
    }
    if engine == "mysql":
        settings["CLEVER_MYSQL_DRIVER_JAR"] = os.environ["CLEVER_MYSQL_DRIVER_JAR"]

    with ExitStack() as stack:
        upstream = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), HeldProvider))
        upstream.calls = []
        upstream.hold = threading.Event()
        upstream.arrived = threading.Event()
        upstream.release = threading.Event()
        server = threading.Thread(target=upstream.serve_forever, daemon=True)
        server.start()
        stack.callback(server.join)
        stack.callback(upstream.shutdown)
        roots = [Path(stack.enter_context(tempfile.TemporaryDirectory())) for _ in range(2)]
        replicas = [stack.enter_context(gateway(jar, root, settings)) for root in roots]
        (base, session, _), (peer_base, peer_session, _) = replicas
        # A database control must still refuse delegated calls when live verification is unavailable.
        live_root = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        live_base, _, live_process = stack.enter_context(
            gateway(jar, live_root, dict(settings, CLEVER_LLM_ACCOUNTING_MODE="database")))
        assert len({base, peer_base, live_base}) == 3
        human_token = setup(base, session, f"http://127.0.0.1:{upstream.server_port}/v1/", secrets.token_urlsafe(32),
                            team_name="outage-" + secrets.token_hex(5))
        team, = human_token["token"]["teams"]
        # Give the independent human caller a limit before publishing the final bootstrap grant.
        quota = f"/teams/{team}/llm/quotas/callers/{human_token['token']['id']}"
        status, policy = api(base, "PUT", quota, {"version": 0, "daily_tokens": 5}, bearer=session)
        assert status == 200 and policy["version"] == 1 and policy["daily_tokens"] == 5
        # Exercise human delegation during the outage without consuming the daily-quota probe.
        status, delegated = api(base, "POST", "/tokens", {
            "name": "outage-human", "team_id": team, "permissions": ["llm.invoke"],
            "allowed_model_ids": human_token["token"]["allowed_model_ids"],
        }, bearer=session)
        assert status == 201 and delegated["token"]["id"] != human_token["token"]["id"]
        assert delegated["token"]["subject"] == human_token["token"]["subject"] != "bootstrap"
        assert delegated["access_token"] != human_token["access_token"]
        status, token = api(base, "POST", "/tokens", {
            "name": "outage-bootstrap", "team_id": team, "permissions": ["llm.invoke"],
            "allowed_model_ids": human_token["token"]["allowed_model_ids"],
        }, bearer=settings["CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN"])
        assert status == 201, status
        assert token["token"]["subject"] == "bootstrap"

        def clients_for(key, timeout):
            return [stack.enter_context(OpenAI(base_url=url + "/v1", api_key=key, max_retries=0, timeout=timeout))
                    for url, _, _ in replicas]

        clients = clients_for(token["access_token"], 5)
        humans = clients_for(delegated["access_token"], 5)
        live = stack.enter_context(OpenAI(base_url=live_base + "/v1", api_key=delegated["access_token"],
                                          max_retries=0, timeout=20))
        args = {"model": "chat", "messages": [{"role": "user", "content": "outage"}]}

        for client in [*clients, *humans, live]:
            wait_for_chat(client, upstream)
        for client in clients:
            before = len(upstream.calls)
            warm = client.chat.completions.create(**args)
            assert warm.usage.total_tokens == 5
            assert len(upstream.calls) == before + 1, f"{engine}: expected one warm inference per replica"

        pending = {}
        try:
            subprocess.run(["docker", "stop", "--time", "1", container], check=True, capture_output=True)
            # Exceed the normal snapshot age while retaining the configured outage window.
            time.sleep(6)
            before = len(upstream.calls)
            require_human_outage(live, args)
            assert len(upstream.calls) == before, f"{engine}: database control dispatched during the outage"
            for bootstrap, human, peer in zip(clients, humans, reversed(replicas), strict=True):
                for client in (bootstrap, bootstrap, human):
                    before = len(upstream.calls)
                    response = client.chat.completions.with_raw_response.create(**args)
                    assert response.parse().usage.total_tokens == 5
                    assert len(upstream.calls) == before + 1, f"{engine}: expected one outage dispatch"
                    request_id = response.headers["x-clever-request-id"]
                    assert str(UUID(request_id)) == request_id and request_id not in pending
                    pending[request_id] = peer
            assert live_process.poll() is None and all(process.poll() is None for _, _, process in replicas)
        finally:
            subprocess.run(["docker", "start", container], check=True, capture_output=True)

        wait_for_settlements(team, pending)

        # Management reads do not establish that either LLM snapshot has recovered.
        # A token committed after recovery cannot be present in an outage snapshot.
        # Observe it on both replicas before starting the independent revocation race.
        status, recovery = api(base, "POST", "/tokens", {
            "name": "outage-recovery-probe", "team_id": team, "permissions": ["llm.invoke"],
            "allowed_model_ids": human_token["token"]["allowed_model_ids"],
        }, bearer=settings["CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN"])
        assert status == 201 and recovery["token"]["subject"] == "bootstrap"
        assert recovery["access_token"] != token["access_token"]
        before = len(upstream.calls)
        for client in clients_for(recovery["access_token"], 5):
            wait_for_chat(client, upstream, expected_calls=before)
        assert len(upstream.calls) == before, f"{engine}: recovery discovery dispatched upstream"

        # Force revocation after the provider has received a request but before its reply.
        # Once revocation is observed, an already-sent request is either rejected as 401
        # or reported as a non-retryable unknown outcome if its HTTP policy changed.
        # A new request must be rejected without dispatch.
        before = len(upstream.calls)
        upstream.hold.set()
        with ThreadPoolExecutor(max_workers=1) as executor:
            inflight = executor.submit(clients[0].with_options(timeout=25).chat.completions.create, **args)
            try:
                wait_for_held_request(engine, upstream, inflight, roots, replicas)
                status, _ = api(peer_base, "DELETE", "/tokens/" + token["token"]["id"], bearer=peer_session)
                assert status == 204
                wait_for_revocation(clients, upstream)
            finally:
                upstream.hold.clear()
                upstream.release.set()
            try:
                inflight.result(timeout=10)
            except APIStatusError as error:
                if error.status_code == 409:
                    assert_policy_changed(error)
                else:
                    assert (error.status_code, error.code) == (401, "invalid_api_key")
            else:
                raise AssertionError(f"{engine}: response after observed revocation was accepted")
        assert len(upstream.calls) == before + 1, f"{engine}: held request dispatch count changed"
        for client in clients:
            for _ in range(2):
                before = len(upstream.calls)
                try:
                    client.chat.completions.create(**args)
                except APIStatusError as error:
                    assert (error.status_code, error.code) == (401, "invalid_api_key")
                else:
                    raise AssertionError(f"{engine}: revoked caller was accepted")
                assert len(upstream.calls) == before, f"{engine}: request sent after revocation was observed"
        observe_daily_quota(engine, replicas, team, human_token["access_token"], args, upstream)
        verify_peer_budget(replicas, args, upstream)
        print(f"PASS {engine}: settled USD spend on A blocked the next request on warm B without dispatch")
        print(f"PASS {engine}: two memory JVMs, database control 503, restart, six peer settlements and revocation")


def interrupted(signum, _frame):
    raise SystemExit(128 + signum)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, interrupted)
    parser = argparse.ArgumentParser()
    parser.add_argument("jar")
    parser.add_argument("engine", choices=("postgresql", "mysql"))
    parser.add_argument("container")
    options = parser.parse_args()
    verify(Path(options.jar).resolve(strict=True), options.engine, options.container)

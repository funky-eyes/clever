#!/usr/bin/env python3
"""Exercise LLM routing against real HTTP providers and two packaged JVMs sharing PostgreSQL."""

import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import socket
import tempfile
import threading
import time

from openai import APIError, OpenAI
from smoke_llm_openai_sdk import api, gateway


class Target(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        with self.connection:
            payload = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            target = self.server
            assert self.headers.get("X-Clever-Session-ID") is None
            target.arrivals.append(time.monotonic())
            target.hits.append(
                (
                    payload["model"],
                    self.headers["Authorization"] == "Bearer " + target.key,
                )
            )
            mode = target.mode
            if target.delay:
                time.sleep(target.delay)
            if target.before_reply:
                target.before_reply()
            if mode == "lost":
                return
            if mode.startswith("slow"):
                time.sleep(1.8)
            if mode == "timeout":
                time.sleep(3.4)
            failures = {"rate": 429, "slow-rate": 429, "bad": 500, "unavailable": 503, "overloaded": 529}
            if mode in failures:
                self.send_response(failures[mode])
                self.send_header("Content-Length", "0")
                for hint in target.retry_after:
                    self.send_header("Retry-After", hint)
                try:
                    self.end_headers()
                except (BrokenPipeError, ConnectionResetError):
                    pass
                return
            model = payload["model"]
            event = {"id": "r", "model": model, "created": 1}
            if payload.get("stream"):
                event.update(
                    object="chat.completion.chunk",
                    choices=[
                        {
                            "index": 0,
                            "delta": {"role": "assistant", "content": "hello"},
                            "finish_reason": None,
                        }
                    ],
                )
                raw = b"data: " + json.dumps(event).encode() + b"\n\n"
                first_frame_length = len(raw)
                if mode != "partial":
                    event["choices"] = [
                        {"index": 0, "delta": {}, "finish_reason": "stop"}
                    ]
                    raw += b"data: " + json.dumps(event).encode() + b"\n\n"
                    raw += b"data: [DONE]\n\n"
                content_type = "text/event-stream"
            else:
                event.update(
                    object="chat.completion",
                    choices=[
                        {
                            "index": 0,
                            "message": {"role": "assistant", "content": "hello"},
                            "finish_reason": "stop",
                        }
                    ],
                    usage={
                        "prompt_tokens": 2,
                        "completion_tokens": 3,
                        "total_tokens": 5,
                    },
                )
                if mode == "no-usage":
                    event.pop("usage")
                raw = json.dumps(event).encode()
                content_type = "application/json"
            self.send_response(200)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(raw)))
            try:
                self.end_headers()
                if mode == "held-stream" and payload.get("stream"):
                    self.wfile.write(raw[:first_frame_length])
                    self.wfile.flush()
                    if not target.stream_release.wait(3):
                        return
                    raw = raw[first_frame_length:]
                self.wfile.write(raw)
            except (BrokenPipeError, ConnectionResetError):
                pass


def verify(jar):
    settings = {
        "CLEVER_DB_DIALECT": "postgresql",
        "CLEVER_DB_URL": os.environ["CLEVER_TEST_POSTGRES_URL"],
        "CLEVER_DB_USER": os.environ["CLEVER_TEST_POSTGRES_USER"],
        "CLEVER_DB_PASSWORD": os.environ["CLEVER_TEST_POSTGRES_PASSWORD"],
        "CLEVER_JWT_SECRET": secrets.token_urlsafe(48),
        "CLEVER_ENCRYPTION_KEY": base64.b64encode(os.urandom(32)).decode(),
        "CLEVER_BOOTSTRAP_ADMIN_PASSWORD": secrets.token_urlsafe(32),
        "CLEVER_UPSTREAM_REQUEST_TIMEOUT_MS": "3000",
        "CLEVER_SNAPSHOT_REFRESH_INTERVAL_MS": "250",
    }
    with ExitStack() as stack:
        targets = []
        for _ in range(3):
            server = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Target))
            server.hits, server.key, server.mode, server.before_reply = (
                [],
                secrets.token_urlsafe(18),
                "ok",
                None,
            )
            threading.Thread(target=server.serve_forever, daemon=True).start()
            stack.callback(server.shutdown)
            server.arrivals = []
            server.delay = 0
            server.retry_after = ()
            server.stream_release = threading.Event()
            targets.append(server)
        primary, backup, last = targets

        def replica():
            root = Path(stack.enter_context(tempfile.TemporaryDirectory()))
            return stack.enter_context(gateway(jar, root, settings))[:2]

        first, admin = replica()
        second, _ = replica()

        def manage(method, path, body=None, expected=200):
            status, value = api(first, method, path, body, admin)
            assert status == expected, (method, path, status, expected)
            # Allow both replicas to observe successful management mutations before
            # asserting their request-time behavior. Failed writes need no refresh.
            if method in {"POST", "PUT", "PATCH", "DELETE"} and 200 <= status < 300:
                time.sleep(0.8)
            return value

        team = manage(
            "POST", "/teams", {"name": "routing-" + secrets.token_hex(5)}, 201
        )["id"]
        root = f"/teams/{team}/llm/"
        providers = [
            manage(
                "POST",
                root + "providers",
                {
                    "name": f"target-{i}",
                    "base_url": f"http://127.0.0.1:{t.server_port}/v1",
                    "secret": t.key,
                },
                201,
            )["id"]
            for i, t in enumerate(targets)
        ]
        model = manage(
            "POST",
            root + "models",
            {"name": "chat", "provider_id": providers[0], "provider_model": "wire-0"},
            201,
        )["id"]
        path = root + "models/" + model + "/fallbacks"
        rows = [
            {"provider_id": p, "provider_model": f"wire-{i}"}
            for i, p in enumerate(providers)
        ]

        def routes(values):
            old = manage("GET", path)
            return manage("PUT", path, {"version": old["version"], "targets": values})

        assert manage("GET", path)["targets"] == []
        routes(rows[1:])
        manage("PUT", path, {"version": 0, "targets": []}, 409)
        manage("PUT", path, {"version": 1, "targets": [rows[0]]}, 409)
        manage("PUT", path, {"version": 1, "targets": [rows[1], rows[1]]}, 400)
        manage("PUT", path, {"version": 1, "targets": rows}, 400)
        assert manage("GET", path) == {"version": 1, "targets": rows[1:]}
        issued = manage(
            "POST",
            "/tokens",
            {
                "name": "routing-client",
                "team_id": team,
                "permissions": ["llm.invoke"],
                "allowed_model_ids": [model],
            },
            201,
        )
        client = stack.enter_context(
            OpenAI(
                base_url=second + "/v1", api_key=issued["access_token"], max_retries=0
            )
        )
        args = {"model": "chat", "messages": [{"role": "user", "content": "hello"}]}

        def chat():
            return client.chat.completions.create(**args)

        def hits():
            return [len(t.hits) for t in targets]

        def expect(action, status, code):
            try:
                action()
            except APIError as e:
                assert (getattr(e, "status_code", None), e.code) == (status, code), (
                    getattr(e, "status_code", None),
                    e.code,
                )
            else:
                raise AssertionError("Expected refusal")

        def assert_policy_changed(error):
            assert error.status_code == 409 and error.code == "policy_changed", error
            body = error.response.json()
            assert body == {
                "error": {"code": "policy_changed", "outcome": "unknown", "retryable": False}
            }, error.response.text
            assert body["error"]["retryable"] is False
            assert error.response.headers.get("x-should-retry") == "false"
            assert error.response.headers.get("content-type") == "application/json; charset=utf-8"
            assert "no-store" in {
                value.strip().lower() for value in error.response.headers.get("cache-control", "").split(",")
            }

        def expect_stale_fence(action):
            try:
                action()
            except APIError as error:
                status = getattr(error, "status_code", None)
                if status == 409:
                    assert_policy_changed(error)
                else:
                    assert (status, error.code) in {
                        (403, "model_access_denied"), (503, "service_unavailable")
                    }, (status, error.code)
            else:
                raise AssertionError("A changed authorization snapshot was dispatched")

        deadline = time.monotonic() + 10
        while True:
            try:
                models = [m.id for m in client.models.list().data]
            except APIError as error:
                if (getattr(error, "status_code", None), error.code) != (401, "invalid_api_key"):
                    raise
                models = []
            if models == ["chat"]:
                break
            assert time.monotonic() < deadline, ("token or model snapshot did not refresh", models)
            time.sleep(0.1)
        assert chat().model == "chat" and hits() == [1, 0, 0]
        primary.mode = "rate"
        assert chat().model == "chat" and hits() == [2, 1, 0]
        deadline = time.monotonic() + 10
        while True:
            totals = manage("GET", root + "usage?model_id=" + model)
            if (totals["requests"], totals["attempts"], totals["tokens"]["total"]) == (2, 3, 10):
                break
            assert time.monotonic() < deadline, totals
            time.sleep(0.1)
        assert (totals["requests"], totals["attempts"], totals["tokens"]["total"]) == (
            2,
            3,
            10,
        )
        usage = manage("GET", root + "usage?provider_id=" + providers[1])
        assert (usage["attempts"], usage["tokens"]["total"]) == (1, 5)
        backup.mode = last.mode = "rate"
        expect(chat, 429, "upstream_rate_limit")
        assert hits() == [3, 2, 1]
        backup.mode = last.mode = "ok"

        def rotate():
            backup.key = secrets.token_urlsafe(18)
            manage(
                "PUT",
                root + "providers/" + providers[1],
                {"version": 0, "secret": backup.key},
            )

        primary.before_reply = rotate
        expect_stale_fence(chat)
        assert hits() == [4, 2, 1]
        primary.before_reply = None
        assert chat().model == "chat" and hits() == [5, 3, 1]
        primary.before_reply = lambda: routes([])
        expect_stale_fence(chat)
        assert hits() == [6, 3, 1]
        primary.before_reply = None
        routes(rows[1:])

        quota = root + "quotas/targets/" + providers[0]
        manage("PUT", quota, {"version": 0, "daily_tokens": 5})
        primary.mode = "ok"
        assert chat().model == "chat" and hits() == [7, 3, 1]
        assert chat().model == "chat" and hits() == [7, 4, 1]
        manage("PUT", quota, {"version": 1})
        for mode in ("bad", "lost"):
            primary.mode = mode
            expect(chat, 502, "upstream_error")
        assert hits() == [9, 4, 1]
        primary.mode = "partial"
        with client.chat.completions.create(**args, stream=True) as stream:
            assert next(stream).choices[0].delta.content == "hello"
            try:
                list(stream)
            except APIError:
                pass
            else:
                raise AssertionError("Expected incomplete stream error")
        assert hits() == [10, 4, 1]
        primary.mode = "rate"
        manage("PUT", root + "quotas/models/" + model, {"version": 0, "concurrency": 1})
        with client.chat.completions.create(**args, stream=True) as stream:
            assert next(stream).choices[0].delta.content == "hello"
            list(stream)
        assert hits() == [11, 5, 1]

        manage("PUT", root + "quotas/models/" + model, {"version": 1})
        primary.mode, backup.mode = "slow-rate", "slow-ok"
        started = time.monotonic()
        expect(chat, 504, "upstream_timeout")
        assert time.monotonic() - started < 5 and hits() == [12, 6, 1]
        backup.mode = "ok"
        # A bound, non-listening socket can time out on macOS. Use a closed
        # loopback port so the probe exercises connection refusal on both platforms.
        with socket.socket() as refused:
            refused.bind(("127.0.0.1", 0))
            refused_port = refused.getsockname()[1]
        current = manage("GET", root + "providers/" + providers[0])
        manage(
            "PUT",
            root + "providers/" + providers[0],
            {
                "version": current["version"],
                "base_url": f"http://127.0.0.1:{refused_port}/v1",
                "secret": primary.key,
            },
        )
        assert chat().model == "chat" and hits() == [12, 7, 1]
        for i, p in enumerate(providers):
            current = manage("GET", root + "providers/" + p)
            manage(
                "PUT",
                root + "providers/" + p,
                {"version": current["version"], "enabled": False},
            )
            if i == 0:
                assert [m.id for m in client.models.list().data] == ["chat"]
                assert chat().model == "chat" and hits() == [12, 8, 1]
        assert not client.models.list().data
        expect(chat, 403, "model_access_denied")
        assert hits() == [12, 8, 1]
        for i, t in enumerate(targets):
            assert all(
                model_name == f"wire-{i}" and correct_key
                for model_name, correct_key in t.hits
            )
        print(
            "PASS two replicas, ordered JSON/SSE failover, three-attempt cap, target quota bypass, "
            "stable alias and target accounting, rotation/removal fences, no replay after ambiguous or committed "
            "responses, shared deadline, all targets disabled; refused connection and disabled primary; upstream counts 12/8/1"
        )

        # Restore the original two healthy providers. Leave the third disabled.
        def enable(index, enabled):
            provider = root + "providers/" + providers[index]
            entry = manage("GET", provider)
            payload = {"version": entry["version"], "enabled": enabled}
            if index == 0 and enabled:
                payload.update(base_url=f"http://127.0.0.1:{primary.server_port}/v1", secret=primary.key)
            manage("PUT", provider, payload)

        enable(0, True)
        enable(1, True)
        primary.mode = backup.mode = "ok"
        caller_token = issued["access_token"]
        clients = [
            stack.enter_context(OpenAI(base_url=url + "/v1", api_key=caller_token, max_retries=0))
            for url in (first, second)
        ]

        def configure(strategy, first_weight, second_weight):
            version = manage("GET", path)["version"]
            manage("PUT", path, {"version": version, "strategy": strategy, "primary_weight": first_weight,
                                  "targets": [dict(rows[1], weight=second_weight)]})
            policy = manage("GET", path)
            assert policy == {"version": version + 1, "strategy": strategy, "primary_weight": first_weight,
                              "targets": [dict(rows[1], weight=second_weight)]}, policy
            return version + 1

        def routed(replica, key=None):
            previous = hits()
            headers = None if key is None else {"X-Clever-Session-ID": key}
            reply = clients[replica].chat.completions.create(**args, extra_headers=headers)
            delta = [now - before for now, before in zip(hits(), previous)]
            assert reply.model == "chat" and sum(delta) == 1, (reply.model, delta)
            return delta.index(1)

        version = configure("round_robin", 1, 3)
        manage("PUT", path, {"version": version, "targets": rows[1:2], "primary_weight": True}, 400)
        manage("PUT", path, {"version": version, "targets": [dict(rows[1], weight=1.5)]}, 400)
        manage("PUT", path, {"version": version, "targets": rows[1:2], "strategy": "unsupported"}, 400)
        manage("PUT", path, {"version": version - 1, "targets": rows[1:2]}, 409)
        for replica in range(2):
            selected = [routed(replica) for _ in range(24)]
            assert (selected.count(0), selected.count(1)) == (6, 18), selected
        configure("round_robin", 3, 1)
        for replica in range(2):
            selected = [routed(replica) for _ in range(16)]
            assert (selected.count(0), selected.count(1)) == (12, 4), selected

        configure("consistent_hash", 1, 1)
        keys = [f"session-{n}" for n in range(32)]
        pinned = {key: routed(0, key) for key in keys}
        assert set(pinned.values()) == {0, 1}
        assert all(routed(1, key) == target for key, target in pinned.items())
        for replica in range(2):
            selected = [routed(replica) for _ in range(8)]
            assert (selected.count(0), selected.count(1)) == (4, 4), selected

        import http.client
        from urllib.parse import urlsplit
        connection = http.client.HTTPConnection(urlsplit(first).netloc, timeout=5)
        try:
            before = hits()
            payload = json.dumps(args).encode()
            connection.putrequest("POST", "/v1/chat/completions")
            connection.putheader("authorization", f"Bearer {caller_token}")
            connection.putheader("content-type", "application/json")
            connection.putheader("content-length", str(len(payload)))
            connection.putheader("X-Clever-Session-ID", "one")
            connection.putheader("x-clever-session-id", "two")
            connection.endheaders(payload)
            with connection.getresponse() as response:
                assert response.status == 400 and hits() == before
                response.read()
        finally:
            connection.close()

        enable(0, False)
        assert all(routed(i % 2, key) == 1 for i, key in enumerate(keys))
        enable(0, True)
        assert all(routed(i % 2, key) == target for i, (key, target) in enumerate(pinned.items()))

        # The selected target can return a retryable status, but the next dispatch rechecks the caller.
        key = next(key for key, target in pinned.items() if target == 0)
        token_path = "/tokens/" + issued["token"]["id"]
        token_version = manage("GET", token_path)["version"]
        primary.mode = "rate"
        primary.before_reply = lambda: manage(
            "PATCH", token_path, {"version": token_version, "allowed_model_ids": []}, 204)
        before = hits()
        try:
            expect_stale_fence(lambda: clients[1].chat.completions.create(
                **args, extra_headers={"X-Clever-Session-ID": key}))
        finally:
            primary.before_reply = None
        assert hits() == [before[0] + 1, before[1], before[2]]
        print("PASS weighted 6/18 and 12/4 on each replica; 32 sticky keys agreed across replicas; "
              "missing/duplicate key, disable/restore, and grant removal before failover verified")

        manage("PATCH", token_path, {"version": token_version + 1, "allowed_model_ids": [model]}, 204)
        current = manage("GET", path)
        manage("PUT", path, {"version": current["version"], "targets": current["targets"],
                             "strategy": "failover", "primary_weight": 1})
        primary.mode = "ok"

        def save_retry(policy, expected=200, version=None):
            current = manage("GET", path)
            payload = {"version": current["version"] if version is None else version,
                       "targets": current["targets"], "retry_policy": policy}
            return manage("PUT", path, payload, expected)

        initial = {"max_fallbacks": 1, "same_target_retries": 1, "delay_ms": 100,
                   "retryable_statuses": [429, 503, 529], "max_retry_after_ms": 1100}
        current_version = manage("GET", path)["version"]
        for policy in ({"max_fallbacks": -1}, {"same_target_retries": 3}, {"delay_ms": True},
                       {"max_retry_after_ms": 5001}, {"retryable_statuses": [502]},
                       {"retryable_statuses": [429, 429]}):
            save_retry(policy, 400)
        assert manage("GET", path)["version"] == current_version
        save_retry(initial)
        save_retry(initial, 409, current_version)
        status, peer = api(second, "GET", path, bearer=admin)
        assert status == 200 and peer["retry_policy"] == initial

        def delta(previous):
            return [count - old for count, old in zip(hits(), previous)]

        def retry_chat(replica, **options):
            return clients[replica].chat.completions.create(**args, **options)

        def succeed_after_first():
            primary.mode = "ok"
            primary.before_reply = None

        for replica in range(2):
            initial_usage = manage("GET", root + "usage?model_id=" + model)
            before = hits()
            primary.mode, primary.before_reply = "unavailable", succeed_after_first
            assert retry_chat(replica).model == "chat" and delta(before) == [2, 0, 0]
            assert primary.arrivals[-1] - primary.arrivals[-2] >= 0.095
            deadline = time.monotonic() + 10
            while True:
                final_usage = manage("GET", root + "usage?model_id=" + model)
                if final_usage["attempts"] >= initial_usage["attempts"] + 2:
                    break
                assert time.monotonic() < deadline, final_usage
                time.sleep(0.1)
            assert final_usage["requests"] - initial_usage["requests"] == 1
            assert final_usage["attempts"] - initial_usage["attempts"] == 2

        # A valid hint is observed without extending the overall deadline.
        before = hits()
        primary.retry_after = ("1",)
        primary.mode, primary.before_reply = "rate", succeed_after_first
        assert retry_chat(1).model == "chat" and delta(before) == [2, 0, 0]
        assert primary.arrivals[-1] - primary.arrivals[-2] >= 0.995
        before = hits()
        primary.mode, primary.retry_after = "rate", ("2",)
        expect(lambda: retry_chat(1), 429, "upstream_rate_limit")
        assert delta(before) == [1, 0, 0]
        save_retry({"max_retry_after_ms": 4000})
        before = hits()
        primary.retry_after = ("4",)
        expect(lambda: retry_chat(0), 429, "upstream_rate_limit")
        assert delta(before) == [1, 0, 0]
        primary.retry_after = ()

        # Same-target attempts finish before the first alternative is tried.
        before = hits()
        primary.mode = "overloaded"
        assert retry_chat(1).model == "chat" and delta(before) == [2, 1, 0]
        save_retry({"max_fallbacks": 0})
        before = hits()
        expect(lambda: retry_chat(1), 502, "upstream_error")
        assert delta(before) == [2, 0, 0]

        save_retry({"max_fallbacks": 1, "retryable_statuses": [503]})
        for mode, status, code in (("rate", 429, "upstream_rate_limit"), ("lost", 502, "upstream_error")):
            primary.mode = mode
            before = hits()
            expect(lambda: retry_chat(0), status, code)
            assert delta(before) == [1, 0, 0], mode
        primary.mode = "partial"
        before = hits()
        with retry_chat(1, stream=True) as stream:
            assert next(stream).choices[0].delta.content == "hello"
            try:
                list(stream)
            except APIError:
                pass
            else:
                raise AssertionError("Expected incomplete stream")
        assert delta(before) == [1, 0, 0]

        def rotate_before_repeat():
            current = manage("GET", root + "providers/" + providers[0])
            primary.key = secrets.token_urlsafe(18)
            manage("PUT", root + "providers/" + providers[0],
                   {"version": current["version"], "secret": primary.key})
            primary.before_reply = None

        before = hits()
        primary.mode, primary.before_reply = "unavailable", rotate_before_repeat
        expect_stale_fence(lambda: retry_chat(1))
        assert delta(before) == [1, 0, 0]
        save_retry(None)
        assert "retry_policy" not in manage("GET", path)
        before = hits()
        primary.mode = "rate"
        assert retry_chat(1).model == "chat" and delta(before) == [1, 1, 0]
        print("PASS configurable retries on two replicas, 100 ms delay/1 s Retry-After, caps and deadline, "
              "503/529 selection, attempt attribution, credential fence, ambiguity and SSE commitment")

        def save_health(policy, expected=200, **changes):
            current = manage("GET", path)
            payload = {"version": current["version"], "targets": current["targets"], "health_policy": policy}
            return manage("PUT", path, dict(payload, **changes), expected)

        def phases(replica=1):
            status, policy = api((first, second)[replica], "GET", path, bearer=admin)
            assert status == 200
            return {t["provider_id"]: t["status"] for t in policy["target_health"]}

        def wait_phase(target, desired, replica=1):
            until = time.monotonic() + 12
            while time.monotonic() < until:
                if phases(replica)[providers[target]] == desired:
                    return
                time.sleep(0.04)
            raise AssertionError((target, desired, replica, phases(replica)))

        current_version = manage("GET", path)["version"]
        for bad in ({"failure_threshold": 0}, {"failure_threshold": False}, {"cooldown_ms": 249},
                    {"cooldown_ms": 300001}, {"probe_url": "https://example.invalid"}):
            save_health(bad, 400)
        assert manage("GET", path)["version"] == current_version
        health = {"failure_threshold": 2, "cooldown_ms": 3000}
        save_health(health)
        save_health(health, 409, version=current_version)
        assert phases(0) == phases(1) == {providers[0]: "healthy", providers[1]: "healthy"}
        quota_path = root + "quotas/models/" + model
        quota_version = manage("GET", quota_path)["version"]
        manage("PUT", quota_path, {"version": quota_version, "daily_tokens": 1})
        before = hits()
        expect(lambda: retry_chat(0), 429, "quota_exceeded")
        assert delta(before) == [0, 0, 0] and set(phases().values()) == {"healthy"}
        manage("PUT", quota_path, {"version": quota_version + 1})

        primary.mode = "unavailable"
        before = hits()
        expect(lambda: retry_chat(0), 502, "upstream_error")
        assert phases(0)[providers[0]] == "healthy"
        expect(lambda: retry_chat(0), 502, "upstream_error")
        assert delta(before) == [2, 0, 0]
        assert phases(0) == {providers[0]: "cooldown", providers[1]: "healthy"}
        assert phases(1) == {providers[0]: "healthy", providers[1]: "healthy"}
        before = hits()
        assert retry_chat(0).model == "chat"
        expect(lambda: retry_chat(1), 502, "upstream_error")
        assert delta(before) == [1, 1, 0]

        # Expiry allows a trial. A failed trial starts a fresh cooldown.
        wait_phase(0, "recovery_due", 0)
        before = hits()
        expect(lambda: retry_chat(0), 502, "upstream_error")
        assert delta(before) == [1, 0, 0]
        assert phases(0)[providers[0]] == "cooldown"

        # A second request on the same replica routes around its in-flight recovery.
        wait_phase(0, "recovery_due", 0)
        entered, release = threading.Event(), threading.Event()

        def hold_recovery():
            entered.set()
            if not release.wait(2.5):
                raise AssertionError("Recovery fixture timed out")

        before = hits()
        primary.mode, primary.before_reply = "ok", hold_recovery
        with ThreadPoolExecutor(max_workers=1) as pool:
            pending = pool.submit(retry_chat, 0)
            try:
                assert entered.wait(2)
                assert phases(0)[providers[0]] == "recovering"
                assert retry_chat(0).model == "chat"
                assert delta(before) == [1, 1, 0]
            finally:
                primary.before_reply = None
                release.set()
            assert pending.result(5).model == "chat"
        assert phases(0)[providers[0]] == phases(1)[providers[0]] == "healthy"
        before = hits()
        assert retry_chat(1).model == "chat" and delta(before) == [1, 0, 0]

        # A stream admitted before cooldown stays open and cannot clear newer failure state.
        health["failure_threshold"] = 1
        save_health(health)
        primary.mode = "held-stream"
        before = hits()
        with retry_chat(0, stream=True) as held:
            assert next(held).choices[0].delta.content == "hello"
            primary.mode = "unavailable"
            try:
                expect(lambda: retry_chat(0), 502, "upstream_error")
                assert phases(0)[providers[0]] == "cooldown"
            finally:
                primary.stream_release.set()
            assert any(c.choices and c.choices[0].finish_reason == "stop" for c in held)
        assert delta(before) == [2, 0, 0]
        assert phases(0)[providers[0]] == "cooldown"
        assert phases(1)[providers[0]] == "healthy"

        # Once all targets are cooling, fail closed without consuming attempts.
        save_health(health, retry_policy={"retryable_statuses": [503]})
        primary.mode = backup.mode = "unavailable"
        before = hits()
        expect(lambda: retry_chat(0), 502, "upstream_error")
        assert delta(before) == [1, 1, 0]
        assert set(phases(0).values()) == {"cooldown"}
        assert set(phases(1).values()) == {"healthy"}
        expect(lambda: retry_chat(0), 503, "upstream_unavailable")
        assert delta(before) == [1, 1, 0]

        # A configuration change fences old health state. An upstream timeout opens a new cooldown.
        save_health(health, retry_policy=None)
        assert set(phases(1).values()) == {"healthy"}
        primary.mode, backup.mode = "timeout", "ok"
        before = hits()
        expect(lambda: retry_chat(0), 504, "upstream_timeout")
        assert delta(before) == [1, 0, 0]
        assert phases(0)[providers[0]] == "cooldown"

        # Rotating the upstream credential starts with fresh health.
        rotate_before_repeat()
        assert phases()[providers[0]] == "healthy"
        primary.mode = "ok"
        before = hits()
        assert retry_chat(1).model == "chat" and delta(before) == [1, 0, 0]
        assert primary.hits[-1][1]
        save_health(None)
        assert "health_policy" not in manage("GET", path)
        print("PASS per-replica target health, failure threshold and timeout, all-target 503, "
              "node-local single-flight recovery, live SSE and version fencing")

        from urllib.parse import quote

        def price(n, rate, currency="USD", model_name=None, expected=200, numeric=False):
            name = model_name or f"wire-{n}"
            location = root + f"pricing/{providers[n]}?model=" + quote(name, safe="")
            version = manage("GET", location)["version"]
            return manage("PUT", location, {"version": version, "price": {
                "currency": currency, "input_per_million": int(rate) if numeric else rate,
                "output_per_million": rate, "hold": "1",
            }}, expected)

        def spending(replica=1):
            status, result = api((first, second)[replica], "GET", root + "budget", bearer=admin)
            assert status == 200
            return result

        def wait_spending(predicate):
            deadline = time.monotonic() + 10
            while True:
                value = spending(1)
                if predicate(value):
                    return value
                assert time.monotonic() < deadline, value
                time.sleep(0.1)

        def limit(amount, currency="USD", expected=200):
            config = spending(0)
            return manage("PUT", root + "budget", {
                "version": config["version"], "currency": currency, "daily_limit": amount}, expected)

        limit("1")
        before = hits()
        expect(lambda: retry_chat(1), 503, "budget_price_unavailable")
        assert delta(before) == [0, 0, 0]
        price(0, "100000", expected=400, numeric=True)
        assert price(0, "100000")["version"] == 1
        price(1, "200000")
        entered, release = threading.Event(), threading.Event()

        def hold_price():
            entered.set()
            if not release.wait(2.5):
                raise AssertionError("Budget fixture timed out")

        primary.mode, primary.before_reply = "ok", hold_price
        before = hits()
        with ThreadPoolExecutor(max_workers=1) as pool:
            pending = pool.submit(retry_chat, 0)
            try:
                assert entered.wait(2)
                peer = spending(1)
                assert peer["held"] == "0", peer
                try:
                    retry_chat(0)
                except APIError as error:
                    assert (error.status_code, error.code) == (429, "budget_exceeded"), error
                    assert int(error.response.headers["retry-after"]) > 0
                else:
                    raise AssertionError("A second local request dispatched beyond the hold")
                assert delta(before) == [1, 0, 0]
                assert price(0, "200000")["version"] == 2
            finally:
                primary.before_reply = None
                release.set()
            try:
                assert pending.result(5).model == "chat"
            except APIError as error:
                # Price refresh changes the coherent generation after dispatch. The
                # result may be withheld, but accounting must retain the old price.
                if error.status_code == 409:
                    assert_policy_changed(error)
                else:
                    assert (error.status_code, error.code) == (503, "service_unavailable"), error
            assert delta(before) == [1, 0, 0]
        peer = wait_spending(lambda value: value["estimated"] == "0.5")
        assert (peer["estimated"], peer["held"], peer["remaining"]) == ("0.5", "0", "0.5"), peer

        limit("2")
        assert retry_chat(1).model == "chat"
        peer = wait_spending(lambda value: value["estimated"] == "1.5")
        assert peer["estimated"] == "1.5", peer
        limit("2", "CNY", 409)
        price(0, "200000", "CNY")
        before = hits()
        expect(lambda: retry_chat(0), 503, "budget_price_unavailable")
        assert delta(before) == [0, 0, 0]
        price(0, "200000")
        model_path = root + "models/" + model
        model_config = manage("GET", model_path)
        manage("PUT", model_path, {"version": model_config["version"], "provider_model": "Wire-0"})
        expect(lambda: retry_chat(1), 503, "budget_price_unavailable")
        assert delta(before) == [0, 0, 0]
        model_config = manage("GET", model_path)
        manage("PUT", model_path, {"version": model_config["version"], "provider_model": "wire-0"})

        limit("3")
        primary.mode, backup.mode = "rate", "ok"
        before = hits()
        assert retry_chat(0).model == "chat" and delta(before) == [1, 1, 0]
        wait_spending(lambda value: value["estimated"] == "2.5")
        status, platform = api(second, "GET", root + "spend?provider_id=" + providers[1], bearer=admin)
        assert status == 200 and platform["estimated_spend"] == [
            {"currency": "USD", "estimated": "1", "held": "0", "uncertain": "0"}], platform

        limit("3.5")
        primary.mode = "no-usage"
        assert retry_chat(1).usage is None
        peer = wait_spending(lambda value: value["uncertain"] == "1")
        assert (peer["estimated"], peer["uncertain"], peer["remaining"]) == ("2.5", "1", "0"), peer
        before = hits()
        expect(lambda: retry_chat(1), 429, "budget_exceeded")
        assert delta(before) == [0, 0, 0]

        limit("4.5")
        price(0, "400000")
        primary.mode = "ok"
        assert retry_chat(0).model == "chat"
        peer = wait_spending(lambda value: value["estimated"] == "4.5")
        assert (peer["estimated"], peer["uncertain"], peer["overrun"]) == ("4.5", "1", "1"), peer
        before = hits()
        expect(lambda: retry_chat(0), 429, "budget_exceeded")
        assert delta(before) == [0, 0, 0]
        limit("20")
        token_version = manage("GET", token_path)["version"]
        manage("PATCH", token_path, {"version": token_version, "allowed_model_ids": []}, 204)
        expect(lambda: retry_chat(1), 403, "model_access_denied")
        assert delta(before) == [0, 0, 0] and spending(0)["held"] == "0"
        print("PASS node-local team budget: exclusive local admission, price versions, currency/model fencing, "
              "refund before fallback, separate unknown usage, overrun and revoked-access denial")

        manage("PATCH", token_path, {"version": token_version + 1, "allowed_model_ids": [model]}, 204)
        limit(None)

        def metric_strategy(strategy, **kwargs):
            current = manage("GET", path)
            manage("PUT", path, {"version": current["version"], "targets": current["targets"],
                                 "strategy": strategy, **kwargs})
            status, peer = api(second, "GET", path, bearer=admin)
            assert status == 200 and peer.get("strategy", "failover") == strategy
            return peer

        def chosen(replica, *, settle=False):
            before = hits()
            if settle:
                raw = clients[replica].chat.completions.with_raw_response.create(**args)
                assert raw.parse().model == "chat"
                request_id = raw.headers["x-clever-request-id"]
            else:
                assert retry_chat(replica).model == "chat"
            attempts = delta(before)
            assert sum(attempts) == 1, attempts
            if settle:
                # Each replica has an ordered writer. Observing its last request settled
                # also fences the earlier submissions before taking the shared baseline.
                deadline = time.monotonic() + 10
                while True:
                    status, result = api(first, "GET", root + "usage/attempts?request_id=" + request_id,
                                         bearer=admin)
                    assert status == 200, (status, result)
                    rows = result["attempts"]
                    if len(rows) == 1 and rows[0]["outcome"] == "success":
                        break
                    assert time.monotonic() < deadline, result
                    time.sleep(0.1)
            return attempts.index(1)

        def clear_price(index):
            price_path = root + f"pricing/{providers[index]}?model=wire-{index}"
            version = manage("GET", price_path)["version"]
            manage("PUT", price_path, {"version": version, "price": None})

        metric_strategy("least_cost")
        primary.mode = backup.mode = "ok"
        price(0, "400000")
        price(1, "100000")
        assert [chosen(0), chosen(1)] == [1, 1]
        price(1, "500000")
        assert [chosen(1, settle=True), chosen(0, settle=True)] == [0, 0]

        totals = manage("GET", root + "usage?model_id=" + model)
        before = hits()
        primary.mode = "rate"
        assert retry_chat(1).model == "chat" and delta(before) == [1, 1, 0]
        deadline = time.monotonic() + 10
        while True:
            later = manage("GET", root + "usage?model_id=" + model)
            if later["attempts"] >= totals["attempts"] + 2:
                break
            assert time.monotonic() < deadline, later
            time.sleep(0.1)
        assert later["requests"] == totals["requests"] + 1
        assert later["attempts"] == totals["attempts"] + 2
        primary.mode = "ok"
        price(1, "100000", "CNY")
        before = hits()
        expect(lambda: retry_chat(0), 503, "routing_price_unavailable")
        assert delta(before) == [0, 0, 0]
        clear_price(0)
        assert [chosen(0), chosen(1)] == [1, 1]
        clear_price(1)
        before = hits()
        expect(lambda: retry_chat(1), 503, "routing_price_unavailable")
        assert delta(before) == [0, 0, 0]
        price(0, "200000")
        price(1, "100000")

        metric_strategy("least_cost", health_policy={"failure_threshold": 1, "cooldown_ms": 3000})
        backup.mode = "unavailable"
        expect(lambda: retry_chat(0), 502, "upstream_error")
        assert phases(0)[providers[1]] == "cooldown"
        assert chosen(0) == 0
        backup.mode = "ok"

        # Fresh registrations isolate controlled latency from earlier traffic.
        for index, target in enumerate((primary, backup)):
            provider_path = root + "providers/" + providers[index]
            version = manage("GET", provider_path)["version"]
            target.key = secrets.token_urlsafe(18)
            manage("PUT", provider_path, {"version": version, "secret": target.key})

        metric_strategy("least_latency", health_policy=None)
        assert chosen(0) == 0
        metric_strategy("round_robin", primary_weight=1)
        primary.delay, backup.delay = 0.24, 0.015
        picks = [chosen(0) for _ in range(16)]
        assert picks.count(0) == picks.count(1) == 8
        metric_strategy("least_latency")
        assert [chosen(0), chosen(1)] == [1, 0]
        metric_strategy("round_robin")
        primary.delay, backup.delay = 0.015, 0.24
        picks = [chosen(1) for _ in range(16)]
        assert picks.count(0) == picks.count(1) == 8
        metric_strategy("least_latency")
        assert [chosen(1), chosen(0)] == [0, 1]

        metric_strategy("least_busy")
        primary.delay = backup.delay = 0
        assert [chosen(0), chosen(1)] == [0, 0]
        primary.mode = "held-stream"
        primary.stream_release.clear()
        before = hits()
        with retry_chat(0, stream=True) as held:
            assert next(held).choices[0].delta.content == "hello"
            try:
                assert chosen(0) == 1
                assert chosen(1) == 0
                assert delta(before) == [2, 1, 0]
            finally:
                primary.stream_release.set()
            assert any(c.choices and c.choices[0].finish_reason == "stop" for c in held)
        primary.mode = "ok"
        until = time.monotonic() + 5
        while manage("GET", root + "usage?model_id=" + model)["usage_states"]["pending"]:
            assert time.monotonic() < until
            time.sleep(0.05)
        assert chosen(1) == 0
        enable(0, False)
        assert [chosen(0), chosen(1)] == [1, 1]
        print("PASS two-replica metric routing: current prices, price gates, usage on fallback, local latency changes, "
              "node-local live stream load, deterministic ties, cooldown and disabled-target eligibility")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    verify(parser.parse_args().jar.resolve())

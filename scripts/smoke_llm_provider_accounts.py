#!/usr/bin/env python3
"""Verify API-key account failover using two JVMs, one disposable PostgreSQL, and a real HTTP provider."""

import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, suppress
from decimal import Decimal
from http.server import ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import tempfile
import threading
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from smoke_llm_openai_sdk import api, gateway
from smoke_llm_responses import Provider as ResponsesProvider, TEXT, USAGE


TARGET_COOLDOWN_MS = 750


class Provider(ResponsesProvider):
    def handle(self):
        with suppress(BrokenPipeError, ConnectionResetError):
            super().handle()

    def do_POST(self):
        assert self.path == "/v1/responses"
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        account = self.server.auth.get(self.headers["Authorization"])
        assert account is not None, "unexpected upstream credential selection"
        previous = body.get("previous_response_id")
        with self.server.lock:
            self.server.hits.append((account, previous))
            previous_available = previous is None or self.server.stored.get(previous) == account
            failure = self.server.failures.get(account)
            broken_stream = body.get("stream") and self.server.break_next_stream
            if broken_stream:
                self.server.break_next_stream = False
            self.response_id = f"resp_provider_{len(self.server.hits)}"
            if previous_available and failure is None and not broken_stream:
                self.server.successes += 1
                if body["store"]:
                    self.server.stored[self.response_id] = account

        if not previous_available:
            self.reply(404, {"error": {"code": "response_not_found"}})
        elif failure is not None:
            self.reply(429, {"error": {"code": failure, "message": "private fixture diagnostic"}}, retry_after="8")
        elif body.get("stream"):
            self.stream(body, "bad-late" if broken_stream else "normal")
        else:
            _, item, _ = self.items(body)
            self.reply(200, self.response(body, "completed", [item]))

    def response(self, body, status, items):
        return dict(super().response(body, status, items), id=self.response_id, store=body["store"])

    def reply(self, status, body, retry_after=None):
        payload = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        if retry_after is not None:
            self.send_header("Retry-After", retry_after)
        self.end_headers()
        self.wfile.write(payload)


def inference(base, caller, model, previous=None, stream=False, expect=200, terminal="response.completed"):
    body = {"model": model, "input": "account affinity", "store": True, "stream": stream}
    if previous is not None:
        body["previous_response_id"] = previous
    request = Request(base + "/v1/responses", data=json.dumps(body).encode(), headers={
        "Content-Type": "application/json", "Authorization": "Bearer " + caller,
    })
    try:
        result = urlopen(request, timeout=12)
    except HTTPError as error:
        result = error
    with result:
        raw = result.read()
        assert result.status == expect, (result.status, expect)
        request_id = result.headers["x-clever-request-id"]
        if stream and expect == 200:
            assert result.headers["Content-Type"].startswith("text/event-stream")
            events = [json.loads(line[6:]) for line in raw.decode().splitlines() if line.startswith("data: ")]
            assert events[0]["type"] == "response.created" and events[-1]["type"] == terminal
            if terminal == "error":
                assert events[-1]["code"] == "upstream_error"
                assert any(event["type"] == "response.output_text.delta" for event in events)
                return events[-1], request_id
            assert "".join(event["delta"] for event in events if event["type"] == "response.output_text.delta") == TEXT
            return events[-1]["response"], request_id
        return json.loads(raw), request_id


def verify(jar):
    settings = {
        "CLEVER_DB_DIALECT": "postgresql",
        "CLEVER_DB_URL": os.environ["CLEVER_TEST_POSTGRES_URL"],
        "CLEVER_DB_USER": os.environ["CLEVER_TEST_POSTGRES_USER"],
        "CLEVER_DB_PASSWORD": os.environ["CLEVER_TEST_POSTGRES_PASSWORD"],
        "CLEVER_BOOTSTRAP_ADMIN_PASSWORD": "A1!" + secrets.token_urlsafe(24),
        "CLEVER_JWT_SECRET": secrets.token_urlsafe(48),
        "CLEVER_ENCRYPTION_KEY": base64.b64encode(os.urandom(32)).decode(),
        "CLEVER_SNAPSHOT_REFRESH_INTERVAL_MS": "250",
    }
    with ExitStack() as stack:
        origin = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Provider))
        origin.lock = threading.Lock()
        origin.hits, origin.stored, origin.successes = [], {}, 0
        origin.failures, origin.break_next_stream = {}, False
        keys = {slot: secrets.token_urlsafe(28) for slot in ("primary", "secondary", "rotated")}
        origin.auth = {"Bearer " + key: slot for slot, key in keys.items()}
        threading.Thread(target=origin.serve_forever, daemon=True).start()
        stack.callback(origin.shutdown)

        def replica():
            root = Path(stack.enter_context(tempfile.TemporaryDirectory(prefix="clever-account-replica-")))
            return stack.enter_context(gateway(jar, root, settings, startup_timeout=100))

        first, admin, process1 = replica()
        second, _, process2 = replica()
        assert first != second and process1.pid != process2.pid

        def manage(method, path, body=None, expect=200, peer=first):
            status, value = api(peer, method, path, body, admin)
            assert status == expect, (method, path, status, expect)
            if method in {"POST", "PUT", "PATCH", "DELETE"} and 200 <= status < 300:
                # Give both replicas a chance to publish the new coherent generation.
                time.sleep(0.8)
            return value

        alias = "account-pool-" + secrets.token_hex(6)
        team = manage("POST", "/teams", {"name": alias}, 201)["id"]
        provider = manage("POST", "/llm/providers", {
            "name": alias, "secret": keys["primary"], "base_url": f"http://127.0.0.1:{origin.server_port}/v1",
        }, 201)["id"]
        model = manage("POST", "/llm/models", {
            "name": alias, "provider_id": provider, "provider_model": "wire", "capability": "responses_state",
        }, 201)["id"]
        manage("PUT", f"/llm/models/{model}/fallbacks", {
            "version": 0, "targets": [],
            "health_policy": {"failure_threshold": 1, "cooldown_ms": TARGET_COOLDOWN_MS},
        })
        manage("PUT", f"/llm/models/{model}/teams/{team}", {}, 204)
        team_llm = f"/teams/{team}/llm"
        grant, = manage("GET", team_llm + "/models")["items"]
        caller = manage("POST", "/tokens", {
            "name": alias, "team_id": team, "permissions": ["llm.invoke"], "allowed_model_ids": [grant["id"]],
        }, 201)["access_token"]
        manage("PUT", f"/llm/pricing/{provider}?model=wire", {"version": 0, "price": {
            "currency": "USD", "input_per_million": "1000000", "cached_input_per_million": "1000000",
            "output_per_million": "1000000", "hold": "9",
        }})
        manage("PUT", team_llm + "/budget", {"version": 0, "currency": "USD", "daily_limit": "999"})

        accounts_path = f"/llm/providers/{provider}/accounts"

        def view(peer=first):
            data = manage("GET", accounts_path, peer=peer)
            raw = json.dumps(data)
            assert all(key not in raw for key in keys.values())
            return data

        def wait_accounts(predicate, peer=second):
            deadline = time.monotonic() + 10
            while True:
                value = view(peer)
                if predicate(value["accounts"]):
                    return value["accounts"]
                assert time.monotonic() < deadline, value
                time.sleep(0.1)

        def wait_caller(peer):
            deadline = time.monotonic() + 10
            while True:
                status, result = api(peer, "GET", "/v1/models", bearer=caller)
                if status == 200 and any(row.get("id") == alias for row in result.get("data", [])):
                    return
                assert status in (200, 401, 403, 503), (status, result)
                assert time.monotonic() < deadline, (status, result)
                time.sleep(0.1)

        def replace(current, enabled, key=None, expected=200, peer=first):
            version = next(item["version"] for item in current["accounts"] if item["slot"] == "secondary")
            body = {"provider_version": current["provider_version"], "version": version, "enabled": enabled}
            if key is not None:
                body["secret"] = keys[key]
            return manage("PUT", accounts_path + "/secondary", body, expect=expected, peer=peer)

        def caller_explanation(request_id):
            query = f"?request_id={request_id}"
            deadline = time.monotonic() + 10
            while True:
                status, result = api(second, "GET", "/v1/request-explanations" + query, bearer=caller)
                assert status == 200, (status, result)
                if result["explanation"] is not None:
                    return result
                assert time.monotonic() < deadline, result
                time.sleep(0.1)

        def check_throttle_explanation(request_id, reason, attempt_reasons):
            query = f"?request_id={request_id}"
            deadline = time.monotonic() + 10
            while True:
                operator = manage("GET", team_llm + "/usage/explain" + query, peer=second)["explanation"]
                if operator is not None and operator.get("reason") == reason:
                    break
                assert time.monotonic() < deadline, operator
                time.sleep(0.1)
            assert operator["reason"] == reason
            assert [attempt.get("reason") for attempt in operator["attempts"]] == attempt_reasons
            assert "private fixture diagnostic" not in json.dumps(operator)
            result = caller_explanation(request_id)
            assert result["explanation"]["reason"] == reason
            assert "attempts" not in result["explanation"]
            redacted = json.dumps(result)
            assert all(value not in redacted for value in (provider, secondary, *keys.values(), "private fixture diagnostic"))

        wait_caller(first)
        wait_caller(second)
        legacy, _ = inference(first, caller, alias)
        initial = view(second)
        primary, missing = initial["accounts"]
        assert primary["id"] == provider and primary["enabled"] and missing["id"] is None
        assert api(second, "GET", accounts_path, bearer=caller)[0] in (401, 403)
        enabled = replace(initial, True, "secondary", peer=second)
        secondary = enabled["accounts"][1]["id"]
        assert secondary and secondary != provider
        replace(initial, False, expected=409)

        continued_legacy, _ = inference(second, caller, alias, legacy["id"])
        assert continued_legacy["previous_response_id"] == legacy["id"]
        assert [account for account, _ in origin.hits] == ["primary", "primary"]

        origin.failures["primary"] = "rate_limit_exceeded"
        bound, request_id = inference(first, caller, alias)
        assert bound["id"].startswith("resp_clever2_") and secondary not in json.dumps(bound)
        assert [account for account, _ in origin.hits[-2:]] == ["primary", "secondary"]
        primary_state, secondary_state = wait_accounts(
            lambda accounts: accounts[0]["last_reason"] == "rate_limited"
            and accounts[0]["rate_limit_count"] == 1 and accounts[1]["attempts_24h"] >= 1
            and accounts[1]["input_tokens_24h"] is not None
            and Decimal(str(accounts[1]["input_tokens_24h"])) == USAGE["input_tokens"])
        # The other replica uses the asynchronously persisted cooldown after refresh.
        time.sleep(0.4)
        assert primary_state["last_reason"] == "rate_limited" and primary_state["rate_limit_count"] == 1
        target_health = manage("GET", f"/llm/models/{model}/fallbacks", peer=second)["target_health"]
        assert target_health == [{"provider_id": provider, "status": "healthy"}]
        assert secondary_state["attempts_24h"] == 1
        assert Decimal(str(secondary_state["input_tokens_24h"])) == USAGE["input_tokens"]
        baseline = len(origin.hits)
        cooling, _ = inference(second, caller, alias, continued_legacy["id"], expect=404)
        assert cooling["error"]["code"] == "previous_response_not_found" and len(origin.hits) == baseline

        with ThreadPoolExecutor(max_workers=6) as workers:
            calls = [workers.submit(inference, peer, caller, alias) for peer in [first, second] * 3]
            assert all(result.result()[0]["model"] == alias for result in calls)
        assert [account for account, _ in origin.hits[baseline:]] == ["secondary"] * 6
        explanation = caller_explanation(request_id)
        assert explanation["explanation"] is not None
        redacted = json.dumps(explanation)
        assert all(value not in redacted for value in (provider, secondary, *keys.values()))

        origin.failures.clear()
        remaining = primary_state["cooldown_until_ms"] / 1000 - time.time()
        assert remaining <= 9, "Retry-After should produce a bounded account cooldown"
        time.sleep(max(0, remaining) + 0.15)
        inference(first, caller, alias)
        assert origin.hits[-1][0] == "primary"
        continuation, _ = inference(second, caller, alias, bound["id"], stream=True)
        assert continuation["previous_response_id"] == bound["id"] and origin.hits[-1][0] == "secondary"
        assert origin.hits[-1][1].startswith("resp_provider_") and origin.hits[-1][1] != bound["id"]

        baseline = len(origin.hits)
        origin.break_next_stream = True
        inference(first, caller, alias, stream=True, terminal="error")
        assert [account for account, _ in origin.hits[baseline:]] == ["primary"]
        # A broken stream still feeds target health. The next checks exercise account-only throttling after recovery.
        time.sleep(TARGET_COOLDOWN_MS / 1_000 + 0.2)
        baseline = len(origin.hits)
        origin.failures["secondary"] = "rate_limit_exceeded"
        limited, limited_id = inference(first, caller, alias, continuation["id"], expect=429)
        assert limited["error"]["code"] == "upstream_rate_limit"
        assert [account for account, _ in origin.hits[baseline:]] == ["secondary"]
        check_throttle_explanation(limited_id, "upstream_rate_limited", ["upstream_rate_limited"])
        # Let the second replica observe the persisted secondary cooldown.
        time.sleep(0.4)
        origin.failures.clear()
        baseline = len(origin.hits)
        inference(second, caller, alias, continuation["id"], expect=404)
        assert len(origin.hits) == baseline

        rotated = replace(view(second), True, "rotated", peer=second)
        assert rotated["accounts"][1]["id"] == secondary
        assert rotated["accounts"][1]["version"] > enabled["accounts"][1]["version"]
        baseline = len(origin.hits)
        stale, _ = inference(first, caller, alias, continuation["id"], expect=404)
        assert stale["error"]["code"] == "previous_response_not_found" and len(origin.hits) == baseline

        origin.failures["primary"] = "insufficient_quota"
        current, exhausted_then_retried = inference(second, caller, alias)
        assert [account for account, _ in origin.hits[-2:]] == ["primary", "rotated"]
        check_throttle_explanation(exhausted_then_retried, "completed", ["upstream_quota_exhausted", None])
        observed = wait_accounts(lambda accounts: accounts[0]["last_reason"] == "quota_exhausted"
                                 and accounts[0]["rate_limit_count"] == 2
                                 and accounts[1]["attempts_24h"] >= 10
                                 and accounts[1]["output_tokens_24h"] is not None
                                 and Decimal(str(accounts[1]["output_tokens_24h"])) == 9 * USAGE["output_tokens"],
                                 peer=first)
        assert observed[0]["last_reason"] == "quota_exhausted" and observed[0]["rate_limit_count"] == 2
        assert observed[1]["attempts_24h"] == 10
        assert Decimal(str(observed[1]["output_tokens_24h"])) == 9 * USAGE["output_tokens"]

        replace(view(), False, peer=first)
        baseline = len(origin.hits)
        disabled, _ = inference(second, caller, alias, current["id"], expect=404)
        assert disabled["error"]["code"] == "previous_response_not_found" and len(origin.hits) == baseline
        exhausted, exhausted_id = inference(second, caller, alias, expect=429)
        assert exhausted["error"] == limited["error"]
        assert [account for account, _ in origin.hits[baseline:]] == ["primary"]
        check_throttle_explanation(exhausted_id, "upstream_quota_exhausted", ["upstream_quota_exhausted"])
        deadline = time.monotonic() + 10
        while True:
            budget = manage("GET", team_llm + "/budget", peer=second)
            if Decimal(budget["estimated"]) == USAGE["total_tokens"] * origin.successes:
                break
            assert time.monotonic() < deadline, budget
            time.sleep(0.1)
        assert Decimal(budget["estimated"]) == USAGE["total_tokens"] * origin.successes
        assert Decimal(budget["held"]) == 0 and Decimal(budget["uncertain"]) == 9
        print("PASS two JVMs: account cooldown, concurrent failover, usage and budget settlement, scoped privacy, "
              "JSON/SSE continuation, post-commit no-replay, credential rotation and disable")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    args = parser.parse_args()
    verify(args.jar.resolve())

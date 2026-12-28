#!/usr/bin/env python3
"""Verify native stateful Responses with two JVMs, a browser console, and disposable PostgreSQL."""

import argparse
import base64
from contextlib import ExitStack
from http.server import ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import tempfile
import threading
import time

from openai import OpenAI

from smoke_llm_console import browser, configure
from smoke_llm_openai_sdk import api, expect_error, gateway, wait_caller_revoked, wait_caller_snapshots
from smoke_llm_responses import ARGUMENTS, TEXT, TOOL, Provider as NativeProvider


TTL_SECONDS = 20
NOT_FOUND = "previous_response_not_found"
STATEFUL = "responses_state"


class Provider(NativeProvider):
    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        assert self.path == "/v1/responses", self.path
        self.server.hits.append(body)
        assert self.headers["Authorization"] == "Bearer " + self.server.key
        previous = body.get("previous_response_id")
        status = self.server.status
        if status == 200 and previous is not None and previous not in self.server.stored:
            status = 404
        if status != 200:
            self.reply(status, {"error": "private diagnostic"})
            return

        self.response_id = f"resp_origin_{self.server.name}_{len(self.server.hits)}"
        if body["store"]:
            self.server.stored.add(self.response_id)
        if body.get("stream"):
            self.stream(body, "normal")
        else:
            _, item, _ = self.items(body)
            self.reply(200, self.response(body, "completed", [item]))

    def response(self, body, status, items):
        return dict(super().response(body, status, items), id=self.response_id, store=body["store"],
                    previous_response_id=body.get("previous_response_id"))

    def reply(self, status, body):
        raw = json.dumps(body, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("X-Provider-Private", "private-header")
        self.end_headers()
        self.wfile.write(raw)


def verify(jar):
    settings = {
        "CLEVER_SNAPSHOT_REFRESH_INTERVAL_MS": "250",
        "CLEVER_DB_DIALECT": "postgresql",
        "CLEVER_DB_URL": os.environ["CLEVER_TEST_POSTGRES_URL"],
        "CLEVER_DB_USER": os.environ["CLEVER_TEST_POSTGRES_USER"],
        "CLEVER_DB_PASSWORD": os.environ["CLEVER_TEST_POSTGRES_PASSWORD"],
        "CLEVER_BOOTSTRAP_ADMIN_PASSWORD": "A1!" + secrets.token_urlsafe(24),
        "CLEVER_JWT_SECRET": secrets.token_urlsafe(48),
        "CLEVER_ENCRYPTION_KEY": base64.b64encode(os.urandom(32)).decode(),
        "CLEVER_LLM_RESPONSE_AFFINITY_TTL_SECONDS": str(TTL_SECONDS),
    }
    with ExitStack() as stack:
        def origin(name):
            server = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Provider))
            server.name, server.key, server.status = name, secrets.token_urlsafe(30), 200
            server.hits, server.stored = [], set()
            threading.Thread(target=server.serve_forever, daemon=True).start()
            stack.callback(server.shutdown)
            return server

        primary, backup = origin("primary"), origin("backup")

        def replica():
            root = Path(stack.enter_context(tempfile.TemporaryDirectory()))
            return stack.enter_context(gateway(jar, root, settings, startup_timeout=150))

        first, admin, proc1 = replica()
        second, _, proc2 = replica()
        assert first != second and proc1.pid != proc2.pid
        actor, session = configure(first, admin, secrets.token_hex(6))
        other_actor, other_session = configure(first, admin, secrets.token_hex(6))

        def manage(method, path, bearer, data=None, status=200, peer=first):
            code, result = api(peer, method, path, data, bearer)
            assert code == status, (method, path, code, status)
            return result

        root = f"/teams/{actor['team']}/llm/"
        other_root = f"/teams/{other_actor['team']}/llm/"

        def provider(server, team_root, bearer):
            return manage("POST", team_root + "providers", bearer, {
                "name": f"{server.name.title()} affinity fixture",
                "adapter": "openai",
                "base_url": f"http://127.0.0.1:{server.server_port}/v1",
                "secret": server.key,
            }, 201)

        preferred = provider(primary, root, session)
        fallback = provider(backup, root, session)
        browser_model = [{"name": "affinity", "provider": preferred["name"], "upstream": "primary-private"}]
        browser(first, actor, "responses-stateful-create", models=browser_model)
        browser(second, actor, "responses-stateful-read", models=browser_model)
        by_name = {row["name"]: row for row in manage("GET", root + "models", session, peer=second)["items"]}
        alias = by_name["affinity"]
        assert alias["capability"] == STATEFUL

        def model(team_root, bearer, name, provider_id, capability):
            return manage("POST", team_root + "models", bearer, {
                "name": name, "provider_id": provider_id, "provider_model": "primary-private",
                "capability": capability,
            }, 201)["id"]

        other_alias = model(root, session, "affinity-secondary", preferred["id"], STATEFUL)
        stateless = model(root, session, "native-stateless", preferred["id"], "responses")
        other_provider = provider(primary, other_root, other_session)
        other_team_model = model(other_root, other_session, "affinity", other_provider["id"], STATEFUL)
        manage("PUT", root + f"models/{alias['id']}/fallbacks", session, {
            "version": 0,
            "targets": [{"provider_id": fallback["id"], "provider_model": "backup-private"}],
            "retry_policy": {"same_target_retries": 1, "max_fallbacks": 1, "retryable_statuses": [429, 503]},
        })

        def issue(owner, bearer, grants):
            return manage("POST", "/tokens", bearer, {
                "name": "affinity-smoke-" + secrets.token_hex(6), "team_id": owner["team"],
                "permissions": ["llm.invoke"], "allowed_model_ids": grants,
            }, 201)["access_token"]

        token = issue(actor, session, [alias["id"], other_alias, stateless])
        different_caller = issue(actor, session, [alias["id"]])
        other_team = issue(other_actor, other_session, [other_team_model])
        wait_caller_snapshots((first, second), token, ("affinity", "affinity-secondary", "native-stateless"))
        for bearer in (different_caller, other_team):
            wait_caller_snapshots((second,), bearer, ("affinity",))

        def sdk(base, access=token):
            return stack.enter_context(OpenAI(base_url=base + "/v1", api_key=access, max_retries=0))

        a, b = sdk(first), sdk(second)
        outsider, another = sdk(second, other_team), sdk(second, different_caller)

        def hits():
            return len(primary.hits), len(backup.hits)

        primary.status = 429
        started = a.responses.create(model="affinity", input="東京", tools=[TOOL])
        assert hits() == (2, 1)
        primary.status = 200
        assert started.store is True and started.id.startswith("resp_clever1_")
        assert started.model == "affinity" and started.usage.total_tokens == 7
        raw_start, = backup.stored
        assert raw_start not in started.model_dump_json()
        assert backup.hits[-1]["model"] == "backup-private"
        call = started.output[0]
        assert (call.name, call.arguments) == ("lookup", ARGUMENTS)

        continuation_started = time.monotonic()
        with b.responses.create(model="affinity", previous_response_id=started.id,
                                input=[{"type": "function_call_output", "call_id": call.call_id, "output": TEXT}],
                                stream=True) as stream:
            frames = list(stream)
        assert frames[0].type == "response.created" and frames[-1].type == "response.completed"
        assert "".join(frame.delta for frame in frames if frame.type == "response.output_text.delta") == TEXT
        continued = frames[-1].response
        assert continued.id.startswith("resp_clever1_") and continued.id != started.id
        for frame in frames:
            if hasattr(frame, "response"):
                assert frame.response.id == continued.id
                assert frame.response.previous_response_id == started.id
                assert frame.response.model == "affinity"
        assert hits() == (2, 2) and backup.hits[-1]["previous_response_id"] == raw_start
        assert backup.hits[-1]["input"][0]["call_id"] == call.call_id

        raw_continued, = backup.stored - {raw_start}
        finished = a.responses.create(model="affinity", previous_response_id=continued.id, input="北京")
        assert finished.previous_response_id == continued.id and finished.output_text == TEXT
        assert hits() == (2, 3) and backup.hits[-1]["previous_response_id"] == raw_continued

        baseline = hits()
        replacement = "A" if continued.id[-6] != "A" else "B"
        altered = continued.id[:-6] + replacement + continued.id[-5:]
        for client, name, previous in (
            (b, "affinity", raw_start),
            (b, "affinity", altered),
            (b, "affinity-secondary", continued.id),
            (another, "affinity", continued.id),
            (outsider, "affinity", continued.id),
        ):
            expect_error(lambda: client.responses.create(model=name, input="blocked", previous_response_id=previous),
                         404, NOT_FOUND)
        expect_error(lambda: b.responses.create(model="native-stateless", input="blocked",
                                                previous_response_id=continued.id), 400, "invalid_request")
        expect_error(lambda: b.responses.create(model="native-stateless", input="blocked", store=True),
                     400, "invalid_request")
        assert hits() == baseline

        for index, status in enumerate((404, 410, 503), 1):
            backup.status = status
            expect_error(lambda: b.responses.create(
                model="affinity", previous_response_id=continued.id, input="failed", stream=status == 410),
                502 if status == 503 else 404, "upstream_error" if status == 503 else NOT_FOUND)
            assert hits() == (baseline[0], baseline[1] + index)
            assert backup.hits[-1]["previous_response_id"] == raw_continued
        backup.status = 200

        before = hits()
        primary.status = 503
        expect_error(lambda: b.responses.create(model="affinity", input="ambiguous creation"), 502, "upstream_error")
        assert hits() == (before[0] + 1, before[1])
        primary.status = 200
        old = b.responses.create(model="affinity", input="keep until expiry")
        issued_at = time.monotonic()
        raw_old = next(iter(primary.stored))
        plain = b.responses.create(model="native-stateless", input="stateless")
        assert plain.store is False and plain.id.startswith("resp_origin_primary_")
        assert primary.hits[-1]["store"] is False and plain.id not in primary.stored

        backup.key = secrets.token_urlsafe(28)
        manage("PUT", root + "providers/" + fallback["id"], session, {"version": 0, "secret": backup.key})
        # Wait for a grant issued after rotation on the same snapshot, without replaying a POST.
        rotation_probe = issue(actor, session, [alias["id"]])
        wait_caller_snapshots((second,), rotation_probe, ("affinity",))
        before = hits()
        expect_error(lambda: b.responses.create(model="affinity", previous_response_id=continued.id, input="rotated"),
                     404, NOT_FOUND)
        assert hits() == before
        assert time.monotonic() - continuation_started < TTL_SECONDS - 1, "Rotation check overlapped expiry"

        # The upstream continues to retain the original response after the gateway handle expires.
        time.sleep(max(0, TTL_SECONDS + 0.5 - (time.monotonic() - issued_at)))
        expect_error(lambda: a.responses.create(model="affinity", previous_response_id=old.id, input="expired"),
                     404, NOT_FOUND)
        assert raw_old in primary.stored and hits() == before

        fresh = a.responses.create(model="affinity", input="check the published caller delegation")
        before = hits()
        manage("DELETE", f"/teams/{actor['team']}/members/{actor['username']}", admin)
        wait_caller_revoked(second, token)
        for previous in (fresh.id, "resp_unknown"):
            expect_error(lambda: b.responses.create(model="affinity", previous_response_id=previous, input="blocked"),
                         401, "invalid_api_key")
        assert hits() == before
        print("PASS stateful Responses: browser create/read across two JVMs, fallback pinning, JSON/SSE continuation, "
              "tool outputs, scoped denials, expiry, credential rotation, published caller delegation and bounded errors")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    verify(parser.parse_args().jar.resolve())

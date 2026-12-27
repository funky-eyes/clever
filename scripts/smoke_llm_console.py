#!/usr/bin/env python3
"""Run two packaged JVMs, two team administrators, a Chromium console and the OpenAI SDK against disposable PostgreSQL."""

import argparse
import base64
from contextlib import ExitStack
import json
import os
from pathlib import Path
import secrets
import subprocess
import tempfile
import threading
import time

from openai import APIStatusError, OpenAI
from smoke_llm_openai_sdk import Provider, ThreadingHTTPServer, api, gateway, policy_changed_probe


def configure(base, admin, suffix):
    username = "llm-console-" + suffix
    password = "A1!" + secrets.token_urlsafe(24)
    status, team = api(base, "POST", "/teams", {"name": username}, admin)
    assert status == 201, status
    tid = team["id"]
    status, _ = api(
        base,
        "POST",
        "/users",
        {
            "username": username,
            "password": password,
            "role_assignments": [
                {"role": "team_admin", "scope": "team", "scope_id": tid}
            ],
        },
        admin,
    )
    assert status == 201, status
    status, login = api(
        base, "POST", "/auth/login", {"username": username, "password": password}
    )
    assert status == 200, status
    return {"username": username, "password": password, "team": tid}, login[
        "access_token"
    ]


def browser(base, actor, phase, **options):
    result = subprocess.run(
        ["node", str(Path(__file__).with_suffix(".mjs"))],
        input=json.dumps(dict(actor, base=base, phase=phase, **options)),
        text=True,
        stdout=subprocess.PIPE,
        timeout=150,
        check=True,
    )
    return json.loads(result.stdout) if result.stdout else {}


def denied(call, status, code):
    try:
        call()
    except APIStatusError as error:
        assert (error.status_code, error.code) == (status, code), (
            error.status_code,
            error.code,
        )
    else:
        raise AssertionError("Expected denial")


def await_models(client, expected, timeout=20):
    """Observe the caller grant on the serving replica before any inference is sent."""
    deadline = time.monotonic() + timeout
    while True:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise AssertionError("Caller grant did not reach the serving replica")
        try:
            actual = [model.id for model in client.models.list(timeout=min(5, remaining)).data]
            if actual == expected:
                return
        except APIStatusError as error:
            # Only a new read-only discovery probe is safe during a snapshot change.
            if error.status_code == 409:
                body = error.response.json()
                if not (isinstance(body, dict) and set(body) == {"error"}
                        and policy_changed_probe(error.status_code, body, error.response.headers)):
                    raise
            elif error.status_code not in (401, 403, 503):
                raise
        time.sleep(0.1)


def verify(jar):
    settings = {
        "CLEVER_DB_DIALECT": "postgresql",
        "CLEVER_DB_URL": os.environ["CLEVER_TEST_POSTGRES_URL"],
        "CLEVER_DB_USER": os.environ["CLEVER_TEST_POSTGRES_USER"],
        "CLEVER_DB_PASSWORD": os.environ["CLEVER_TEST_POSTGRES_PASSWORD"],
        "CLEVER_JWT_SECRET": secrets.token_urlsafe(48),
        "CLEVER_ENCRYPTION_KEY": base64.b64encode(os.urandom(32)).decode(),
        "CLEVER_BOOTSTRAP_ADMIN_PASSWORD": "A1!" + secrets.token_urlsafe(24),
    }
    with ExitStack() as stack:
        server = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Provider))
        server.calls = []
        threading.Thread(target=server.serve_forever, daemon=True).start()
        stack.callback(server.shutdown)

        def replica():
            root = Path(stack.enter_context(tempfile.TemporaryDirectory()))
            return stack.enter_context(gateway(jar, root, settings))[0:2]

        first, admin = replica()
        second, _ = replica()
        operator = {"username": "smoke", "password": settings["CLEVER_BOOTSTRAP_ADMIN_PASSWORD"]}
        status, teams = api(first, "GET", "/teams", bearer=admin)
        assert status == 200 and teams["total"] == 0
        platform_key = browser(
            first,
            operator,
            "platform",
            provider=f"http://127.0.0.1:{server.server_port}/v1",
            key=secrets.token_urlsafe(32),
        )
        with OpenAI(base_url=second + "/v1", api_key=platform_key["token"], max_retries=0) as platform_client:
            # The browser committed quota before issuing this token. The replica's
            # composite snapshot can expose its grant only after observing that quota.
            await_models(platform_client, ["shared-chat"])
            assert len(server.calls) == 0
            response = platform_client.chat.completions.create(
                model="shared-chat", messages=[{"role": "user", "content": "platform acceptance"}]
            )
            assert response.model == "shared-chat"
        assert len(server.calls) == 1
        for _ in range(100):
            status, usage = api(first, "GET", "/llm/usage", bearer=admin)
            assert status == 200
            if usage["requests"] == 1:
                break
            time.sleep(0.05)
        assert status == 200 and usage["requests"] == 1
        browser(first, operator, "platform-usage")
        browser(first, operator, "platform-pagination")
        assert api(first, "GET", "/teams", bearer=admin)[1]["total"] == 0
        server.calls.clear()
        actor, session = configure(first, admin, secrets.token_hex(6))
        other, second_session = configure(first, admin, secrets.token_hex(6))
        browser(first, operator, "platform-grant", teams=[actor["username"], other["username"]])
        for target, bearer, expected in ((actor, session, []), (other, second_session, ["shared-chat"])):
            status, page = api(second, "GET", f"/teams/{target['team']}/llm/models", bearer=bearer)
            assert status == 200 and [row["name"] for row in page["items"]] == expected
        original, rotated = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
        root = f"/teams/{actor['team']}/llm/"
        status, standby = api(
            first,
            "POST",
            root + "providers",
            {
                "name": "Standby",
                "base_url": f"http://127.0.0.1:{server.server_port}/v1",
                "secret": secrets.token_urlsafe(32),
            },
            session,
        )
        assert status == 201
        issued = browser(
            first,
            actor,
            "configure",
            provider=f"http://127.0.0.1:{server.server_port}/v1",
            oldKey=original,
            newKey=rotated,
        )
        status, providers = api(second, "GET", root + "providers", bearer=session)
        assert (
            status == 200 and providers["can_manage"] and len(providers["items"]) == 2
        )
        (provider,) = [p for p in providers["items"] if p["name"] == "Primary"]
        assert (
            provider["has_secret"]
            and original not in str(providers)
            and rotated not in str(providers)
        )
        status, models = api(second, "GET", root + "models", bearer=session)
        assert status == 200
        (model,) = models["items"]
        status, policy = api(
            second, "GET", root + "models/" + model["id"] + "/fallbacks", bearer=session
        )
        assert status == 200 and policy == {
            "version": model["version"],
            "strategy": "least_busy",
            "primary_weight": 2,
            "targets": [
                {"provider_id": standby["id"], "provider_model": "standby-native", "weight": 1}
            ],
            "retry_policy": {
                "max_fallbacks": 1, "same_target_retries": 2, "delay_ms": 125,
                "retryable_statuses": [429, 503], "max_retry_after_ms": 1500,
            },
            "health_policy": {"failure_threshold": 2, "cooldown_ms": 1200},
            "target_health": [
                {"provider_id": provider["id"], "status": "healthy"},
                {"provider_id": standby["id"], "status": "healthy"},
            ],
        }
        status, price = api(second, "GET", root + "pricing/" + provider["id"] + "?model=vendor-native", bearer=session)
        assert status == 200 and price == {"version": 1, "price": {
            "currency": "USD", "input_per_million": "100000", "cached_input_per_million": "100000",
            "output_per_million": "100000", "hold": "1",
        }}
        status, budget = api(second, "GET", root + "budget", bearer=session)
        assert status == 200 and budget["daily_limit"] == "10" and budget["remaining"] == "10"

        status, tokens = api(
            second, "GET", "/tokens?team_id=" + actor["team"], bearer=session
        )
        assert status == 200
        (caller,) = [r for r in tokens["tokens"] if r["name"] == "acceptance-client"]
        client = stack.enter_context(
            OpenAI(base_url=second + "/v1", api_key=issued["token"], max_retries=0)
        )
        # The team quota and pricing were committed before this token was issued.
        await_models(client, ["chat"])
        assert len(server.calls) == 0
        args = {
            "model": "chat",
            "messages": [{"role": "user", "content": "acceptance"}],
        }
        response = client.chat.completions.create(**args)
        assert response.model == "chat" and response.usage.total_tokens == 5
        with client.chat.completions.create(
            **args, stream=True, stream_options={"include_usage": True}
        ) as stream:
            chunks = list(stream)
        assert (
            any(c.choices and c.choices[0].delta.content for c in chunks)
            and chunks[-1].usage.total_tokens == 5
        )
        for _ in range(100):
            status, usage = api(first, "GET", root + "usage", bearer=session)
            assert status == 200
            if usage["usage_states"]["pending"] == 0 and usage["tokens"]["total"] == 10:
                break
            time.sleep(0.05)
        assert usage["tokens"]["total"] == 10
        status, budget = api(second, "GET", root + "budget", bearer=session)
        assert status == 200 and budget["estimated"] == "1" and budget["remaining"] == "9", budget
        denied(lambda: client.chat.completions.create(**args), 429, "quota_exceeded")
        status, quota = api(first, "GET", root + "quotas/models/" + model["id"], bearer=session)
        assert status == 200
        status, _ = api(first, "PUT", root + "quotas/models/" + model["id"], {"version": quota["version"]}, session)
        assert status == 200
        status, _ = api(first, "PUT", root + "budget", {
            "version": budget["version"], "currency": "USD", "daily_limit": "1",
        }, session)
        assert status == 200
        # Both replicas refresh their bounded routing snapshots in the background.
        time.sleep(5)
        denied(lambda: client.chat.completions.create(**args), 429, "budget_exceeded")
        assert len(server.calls) == 2
        for base in (first, second):
            for path in (
                "providers",
                "providers/" + provider["id"],
                "models",
                "models/" + model["id"],
                "usage",
                "budget",
                "spend",
                "pricing/" + provider["id"] + "?model=vendor-native",
                "models/" + model["id"] + "/fallbacks",
                "quotas/targets/" + provider["id"],
                "quotas/models/" + model["id"],
                "quotas/callers/" + caller["id"],
            ):
                assert api(base, "GET", root + path, bearer=second_session)[0] == 403, (
                    path
                )
            for path, body in (
                (
                    "providers/" + provider["id"],
                    {"version": provider["version"], "secret": None},
                ),
                (
                    "models/" + model["id"],
                    {"version": model["version"], "enabled": False},
                ),
                (
                    "models/" + model["id"] + "/fallbacks",
                    {"version": model["version"], "targets": []},
                ),
                ("quotas/models/" + model["id"], {"version": 1}),
            ):
                assert api(base, "PUT", root + path, body, second_session)[0] == 403, (
                    path
                )
            assert (
                api(
                    base,
                    "GET",
                    "/tokens?team_id=" + actor["team"],
                    bearer=second_session,
                )[0]
                == 403
            )
            status, own = api(
                base, "GET", "/tokens?team_id=" + other["team"], bearer=second_session
            )
            assert status == 200 and all(
                t["teams"] == [other["team"]] for t in own["tokens"]
            )
            assert (
                api(base, "GET", "/tokens/" + caller["id"], bearer=second_session)[0]
                == 404
            )
            assert (
                api(base, "DELETE", "/tokens/" + caller["id"], bearer=second_session)[0]
                == 404
            )
            assert (
                api(
                    base,
                    "POST",
                    "/tokens",
                    {
                        "name": "foreign",
                        "team_id": actor["team"],
                        "permissions": ["llm.invoke"],
                        "allowed_model_ids": [model["id"]],
                    },
                    second_session,
                )[0]
                == 403
            )
            assert (
                api(
                    base,
                    "POST",
                    "/tokens",
                    {
                        "name": "foreign-grant",
                        "team_id": other["team"],
                        "permissions": ["llm.invoke"],
                        "allowed_model_ids": [model["id"]],
                    },
                    second_session,
                )[0]
                == 400
            )
        viewer = {
            "username": "reader-" + secrets.token_hex(6),
            "team": actor["team"],
            "password": "A1!" + secrets.token_urlsafe(24),
        }
        status, _ = api(
            first,
            "POST",
            "/users",
            {
                "username": viewer["username"],
                "password": viewer["password"],
                "role_assignments": [
                    {"role": "viewer", "scope": "team", "scope_id": actor["team"]}
                ],
            },
            admin,
        )
        assert status == 201
        browser(second, viewer, "reader")
        browser(second, dict(other, team=actor["team"]), "foreign")
        browser(second, actor, "verify")
        deadline = time.monotonic() + 10
        while True:
            try:
                client.chat.completions.create(**args)
            except APIStatusError as error:
                if (error.status_code, error.code) == (401, "invalid_api_key"):
                    break
                assert (error.status_code, error.code) == (429, "budget_exceeded"), (
                    error.status_code, error.code
                )
                assert time.monotonic() < deadline, "Revoked token remained usable in the snapshot"
                time.sleep(0.1)
            else:
                raise AssertionError("Revoked token reached the upstream")
        browser(second, actor, "chat-routing")
        assert len(server.calls) == 2
        assert all(
            headers.get("Authorization") == "Bearer " + rotated
            and body["model"] == "vendor-native"
            for _, headers, body in server.calls
        )
        print(
            "PASS Chromium console setup, metric routing, target health, pricing and team budget, key rotation, caller grants and revocation, model quota and usage; "
            "two team admins, two PostgreSQL-backed JVMs, SDK discovery/JSON/SSE, two upstream calls, 10 tokens"
        )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    verify(parser.parse_args().jar.resolve())

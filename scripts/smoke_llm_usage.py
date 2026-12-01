#!/usr/bin/env python3
"""Verify accounted usage over real JSON/SSE sockets across two Clever replicas sharing a disposable PostgreSQL DB."""
import argparse
import base64
from contextlib import ExitStack
import os
from pathlib import Path
import secrets
import tempfile
import threading
import time
from urllib.request import Request, urlopen

from openai import APIError, OpenAI
from smoke_llm_openai_sdk import Provider, ThreadingHTTPServer, api, gateway, setup


def verify(jar):
    settings = {
        "CLEVER_DB_DIALECT": "postgresql",
        "CLEVER_DB_URL": os.environ["CLEVER_TEST_POSTGRES_URL"],
        "CLEVER_DB_USER": os.environ["CLEVER_TEST_POSTGRES_USER"],
        "CLEVER_DB_PASSWORD": os.environ["CLEVER_TEST_POSTGRES_PASSWORD"],
        "CLEVER_JWT_SECRET": secrets.token_urlsafe(48),
        "CLEVER_ENCRYPTION_KEY": base64.b64encode(os.urandom(32)).decode(),
        "CLEVER_BOOTSTRAP_ADMIN_PASSWORD": secrets.token_urlsafe(32),
    }
    with ExitStack() as stack:
        provider = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Provider))
        provider.calls = []
        provider.cancelled = threading.Event()
        threading.Thread(target=provider.serve_forever, daemon=True).start()
        stack.callback(provider.shutdown)
        roots = [Path(stack.enter_context(tempfile.TemporaryDirectory())) for _ in range(2)]
        first, admin, _ = stack.enter_context(gateway(jar, roots[0], settings, startup_timeout=150))
        second, _, _ = stack.enter_context(gateway(jar, roots[1], settings, startup_timeout=150))
        suffix = secrets.token_hex(8)
        endpoint = f"http://127.0.0.1:{provider.server_port}"
        issued = setup(first, admin, endpoint, secrets.token_urlsafe(24), "usage-" + suffix)
        token = issued["token"]
        team, = token["teams"]
        model, = token["allowed_model_ids"]
        path = f"/teams/{team}/llm/usage"
        status, other = api(first, "POST", "/teams", {"name": "other-" + suffix}, admin)
        assert status == 201
        status, scoped = api(first, "POST", "/tokens", {"name": "usage-reader-" + suffix, "team_id": team,
                                                        "permissions": ["llm.read"]}, admin)
        assert status == 201
        reader = scoped["access_token"]
        assert api(second, "GET", f"/teams/{other['id']}/llm/usage", bearer=reader)[0] == 403
        assert api(second, "GET", path, bearer=issued["access_token"])[0] == 403
        assert api(second, "GET", path + "?model_id=a&model_id=b", bearer=reader)[0] == 400

        client = stack.enter_context(OpenAI(base_url=first + "/v1", api_key=issued["access_token"], max_retries=0))
        def chat(mode, **options):
            return client.chat.completions.create(model="chat", messages=[{"role":"user","content":mode}], **options)

        reply = chat("cached")
        assert reply.usage.prompt_tokens_details.cached_tokens == 1
        assert chat("missing-usage").usage is None
        with chat("cached", stream=True) as stream:
            assert all(chunk.usage is None for chunk in stream)
        with chat("missing-usage", stream=True, stream_options={"include_usage":True}) as stream:
            assert all(chunk.usage is None for chunk in stream)
        with chat("role-only", stream=True) as stream:
            assert all(not choice.delta.content for chunk in stream for choice in chunk.choices)
        for mode in ("partial", "usage-before-eof"):
            with chat(mode, stream=True) as stream:
                try:
                    list(stream)
                except APIError:
                    pass
                else:
                    raise AssertionError("expected a partial stream to fail")
        with chat("abort", stream=True) as stream:
            assert next(stream).choices[0].delta.content
        assert provider.cancelled.wait(3)
        query = path + f"?caller_id={token['id']}&model_id={model}"
        for base in (second, first):
            for _ in range(100):
                status, usage = api(base, "GET", query, bearer=reader)
                assert status == 200
                if usage["usage_states"]["pending"] == 0:
                    break
                time.sleep(.05)
            assert usage["requests"] == usage["attempts"] == 8 and usage["first_content_events"] == 7, usage
            # Successful and interrupted estimates stay distinct from provider measurements.
            assert usage["tokens"] == {"input":71,"output":22,"cached":2,"total":93}, usage
            assert usage["estimated_tokens"] == {"attempts":4,"input":63,"output":10,"total":73}, usage
            assert usage["usage_states"] == {
                "pending":0,"provider_reported":3,"estimated":2,"unavailable":0,"incomplete":3
            }, usage
            assert usage["outcomes"] == {"success":5,"client_closed":1,"upstream_error":2,"timeout":0,"shutdown":0}, usage
            with urlopen(Request(base + query, headers={"Authorization":"Bearer " + reader}), timeout=5) as r:
                assert "no-store" in r.headers["Cache-Control"]
            empty = api(base, "GET", path+"?caller_id=unknown", bearer=reader)[1]
            assert empty["tokens"]["total"] is None and empty["estimated_tokens"] == {"attempts":0}, empty
        print("PASS two replicas, 8 attempts, 4 estimates including 2 interrupted, 3 successful provider reports; total 93 including 73 estimated")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    verify(parser.parse_args().jar.resolve())

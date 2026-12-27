#!/usr/bin/env python3
"""Verify OpenAI SDK embeddings through two unpacked JVM installations and one PostgreSQL database."""

import argparse
import base64
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import struct
import threading
import time

from openai import OpenAI

from smoke_llm_openai_sdk import api, expect_error, gateway, wait_caller_revoked, wait_caller_snapshots, wait_model_update


class Provider(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    disable_nagle_algorithm = True

    def log_message(self, *args):
        pass

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.server.calls.append((self.path, self.headers, body))
        source = body["input"]
        batch = isinstance(source, list) and not isinstance(source[0], int)
        count = len(source) if batch else 1
        dims = body.get("dimensions", 2)
        embedding = [0.5] * dims
        if body.get("encoding_format") == "base64":
            embedding = base64.b64encode(struct.pack(f"<{dims}f", *embedding)).decode()
        reply = {
            "object": "list",
            "model": "wire-private",
            "data": [{"object": "embedding", "index": i, "embedding": embedding} for i in reversed(range(count))],
            "usage": {"prompt_tokens": 3 * count, "total_tokens": 3 * count},
            "vendor_field": "private diagnostic",
        }
        status = {"rate": 429, "bad-key": 401, "redirect": 307}.get(self.server.mode, 200)
        if self.server.mode == "fallback" and self.path == "/v1/embeddings":
            status = 429
        if self.server.mode == "duplicate":
            reply["data"][0]["index"] = 0
        elif self.server.mode == "dimension":
            reply["data"][0]["embedding"] = [0.5]
        elif self.server.mode == "missing-usage":
            reply.pop("usage")
        elif self.server.mode == "bad-usage":
            reply["usage"]["total_tokens"] = 2
        raw = json.dumps(reply).encode()
        if self.server.mode == "json":
            raw += b"{}"
        elif self.server.mode == "big":
            raw = b"x" * 8192
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("X-Provider-Private", "private-header")
        if status == 307:
            self.send_header("Location", "/redirect")
        self.end_headers()
        try:
            if self.server.mode == "slow":
                self.wfile.write(raw[:1])
                self.wfile.flush()
                time.sleep(2)
                raw = raw[1:]
            self.wfile.write(raw)
        except (BrokenPipeError, ConnectionResetError):
            pass


def exercise(installations):
    settings = {
        "CLEVER_DB_DIALECT": "postgresql",
        "CLEVER_LLM_ACCOUNTING_MODE": "database",
        "CLEVER_DB_URL": os.environ["CLEVER_TEST_POSTGRES_URL"],
        "CLEVER_DB_USER": os.environ["CLEVER_TEST_POSTGRES_USER"],
        "CLEVER_DB_PASSWORD": os.environ["CLEVER_TEST_POSTGRES_PASSWORD"],
        "CLEVER_JWT_SECRET": secrets.token_urlsafe(48),
        "CLEVER_ENCRYPTION_KEY": base64.b64encode(os.urandom(32)).decode(),
        "CLEVER_BOOTSTRAP_ADMIN_PASSWORD": secrets.token_urlsafe(32),
        "CLEVER_UPSTREAM_REQUEST_TIMEOUT_MS": "950",
        "CLEVER_UPSTREAM_MAX_RESPONSE_BYTES": "4096",
    }
    if java := os.getenv("CLEVER_TEST_JAVA_LAUNCHER"):
        settings["CLEVER_JAVA"] = java
    with ExitStack() as stack:
        provider = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Provider))
        provider.calls, provider.mode = [], "ok"
        threading.Thread(target=provider.serve_forever, daemon=True).start()
        stack.callback(provider.shutdown)
        first, admin, _ = stack.enter_context(gateway(None, installations[0], settings, installed=True))
        second, _, _ = stack.enter_context(gateway(None, installations[1], settings, installed=True))

        def manage(method, path, body=None, expected=200, replica=first):
            status, value = api(replica, method, path, body, admin)
            assert status == expected, (method, path, status, expected)
            return value

        def create_team():
            return manage("POST", "/teams", {"name": "embedding-" + secrets.token_hex(6)}, 201)["id"]

        team = create_team()
        other_team = create_team()
        root = f"/teams/{team}/llm/"
        key = secrets.token_urlsafe(20)
        vendor = manage("POST", root + "providers", {
            "name": "loopback",
            "secret": key,
            "base_url": f"http://127.0.0.1:{provider.server_port}/v1/",
        }, 201)["id"]

        def model(name, capability):
            return manage("POST", root + "models", {
                "name": name, "capability": capability, "provider_id": vendor, "provider_model": "wire-private",
            }, 201)["id"]

        public_id = model("embed-public", "embeddings")
        hidden_id = model("embed-hidden", "embeddings")
        chat_id = model("chat-public", "chat")

        def token(selected, for_team=team):
            return manage("POST", "/tokens", {
                "name": "sdk-" + secrets.token_hex(5),
                "team_id": for_team, "permissions": ["llm.invoke"], "allowed_model_ids": selected,
            }, 201)

        issued = token([public_id, chat_id])
        access = issued["access_token"]
        wait_caller_snapshots((first, second), access, ("embed-public", "chat-public"))

        def sdk(replica, credential=access):
            return stack.enter_context(OpenAI(base_url=replica + "/v1", api_key=credential, max_retries=0))

        a, b = sdk(first), sdk(second)

        def embed(client, input="你好", model="embed-public", **params):
            return client.embeddings.create(input=input, model=model, **params)

        assert sorted(x.id for x in a.models.list().data) == ["chat-public", "embed-public"]
        expect_error(lambda: embed(b, model="embed-hidden"), 403, "model_access_denied")
        expect_error(lambda: embed(b, model="chat-public"), 403, "model_access_denied")
        expect_error(lambda: b.chat.completions.create(model="embed-public", messages=[
            {"role": "user", "content": "hello"},
        ]), 403, "model_access_denied")
        foreign = token([], other_team)["access_token"]
        wait_caller_snapshots((first, second), foreign)
        expect_error(lambda: embed(sdk(second, foreign)), 403, "model_access_denied")
        expect_error(lambda: embed(sdk(second, "invalid")), 401, "invalid_api_key")
        for raw in (b'{"model":"embed-public","input":[]}', b'{"model":"embed-public","input":["text",1]}',
                    b'{"model":"embed-public","input":"x","input":"y"}', b'{"model":"embed-public","input":"x"}{}'):
            assert api(second, "POST", "/v1/embeddings", raw, access)[0] == 400
        assert api(second, "POST", "/v1/embeddings", {"model":"embed-public", "input":"a" * 1048576}, access)[0] == 413
        assert not provider.calls

        # The SDK requests base64 by default and decodes float32 on behalf of the caller.
        result = embed(a)
        assert result.model == "embed-public" and result.data[0].embedding == [0.5, 0.5]
        batch = embed(b, ["中文", "日本語"], encoding_format="float", dimensions=3, user="consumer")
        assert batch.model == "embed-public" and [row.index for row in batch.data] == [0, 1]
        assert all(row.embedding == [0.5, 0.5, 0.5] for row in batch.data)
        assert batch.usage.model_dump() == {"prompt_tokens": 6, "total_tokens": 6}
        assert "private" not in batch.model_dump_json()
        assert len(embed(a, [10, 20]).data) == 1
        assert len(embed(b, [[10], [20, 30]]).data) == 2
        for path, headers, body in provider.calls:
            assert path == "/v1/embeddings" and headers.get("Authorization") == "Bearer " + key
            assert headers.get("Content-Type") == "application/json" and headers.get("Accept") == "application/json"
            assert body["model"] == "wire-private"
        assert provider.calls[0][2]["encoding_format"] == "base64"
        assert provider.calls[1][2]["input"] == ["中文", "日本語"] and provider.calls[1][2]["user"] == "consumer"

        totals_path = root + f"usage?caller_id={issued['token']['id']}&model_id={public_id}&provider_id={vendor}"
        totals = manage("GET", totals_path, replica=second)
        assert (totals["requests"], totals["attempts"]) == (4, 4)
        assert totals["tokens"] == {"input": 18, "output": 0, "total": 18, "cached": None}
        assert manage("GET", totals_path)["tokens"] == totals["tokens"]

        for mode, status, code in (
            ("duplicate", 502, "upstream_error"), ("dimension", 502, "upstream_error"),
            ("bad-usage", 502, "upstream_error"), ("json", 502, "upstream_error"),
            ("big", 502, "upstream_response_too_large"), ("rate", 429, "upstream_rate_limit"),
            ("bad-key", 502, "upstream_error"), ("redirect", 502, "upstream_error"),
            ("slow", 504, "upstream_timeout"),
        ):
            provider.mode = mode
            hits = len(provider.calls)
            expect_error(lambda: embed(a, ["one", "two"], encoding_format="float", dimensions=2), status, code)
            assert len(provider.calls) == hits + 1
        provider.mode = "missing-usage"
        status, result = api(first, "POST", "/v1/embeddings", {"model": "embed-public", "input": "x"}, access)
        assert status == 200 and "usage" not in result and result["model"] == "embed-public"
        totals = manage("GET", totals_path, replica=second)
        assert (totals["requests"], totals["attempts"], totals["tokens"]["total"]) == (14, 14, 18)
        provider.mode = "ok"
        quota_path = root + "quotas/models/" + public_id
        manage("PUT", quota_path, {"version": 0, "daily_tokens": 3})
        wait_model_update(manage, (first, second), team, public_id, "embed-public")
        assert embed(a).usage.total_tokens == 3
        hits = len(provider.calls)
        expect_error(lambda: embed(b), 429, "quota_exceeded")
        assert len(provider.calls) == hits
        hidden_access = token([hidden_id])["access_token"]
        wait_caller_snapshots((first, second), hidden_access, ("embed-hidden",))
        hidden = sdk(second, hidden_access)
        assert embed(hidden, model="embed-hidden").model == "embed-hidden"
        backup_key = secrets.token_urlsafe(20)
        backup = manage("POST", root + "providers", {
            "name": "backup",
            "secret": backup_key,
            "base_url": f"http://127.0.0.1:{provider.server_port}/backup/v1",
        }, 201)["id"]
        manage("PUT", root + "models/" + hidden_id + "/fallbacks", {
            "version": 0,
            "targets": [{"provider_id": backup, "provider_model": "wire-backup"}],
        })
        wait_model_update(manage, (first, second), team, hidden_id, "embed-hidden")
        provider.mode = "fallback"
        assert embed(hidden, model="embed-hidden").model == "embed-hidden"
        backup_call = provider.calls[-1]
        assert backup_call[0] == "/backup/v1/embeddings"
        assert backup_call[1].get("Authorization") == "Bearer " + backup_key
        assert backup_call[2]["model"] == "wire-backup"
        attempts = manage("GET", root + f"usage?model_id={hidden_id}", replica=second)
        assert (attempts["requests"], attempts["attempts"], attempts["tokens"]["total"]) == (2, 3, 6)
        manage("DELETE", "/tokens/" + issued["token"]["id"], expected=204)
        hits = len(provider.calls)
        wait_caller_revoked(second, access)
        expect_error(lambda: embed(b), 401, "invalid_api_key")
        assert len(provider.calls) == hits
        print("PASS two installed replicas, four SDK input shapes, float/base64, zero-dispatch grant/capability fences, "
              "provider bounds/timeout, managed fallback, shared quota, revocation and caller/alias/provider counts")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("first", type=Path)
    parser.add_argument("second", type=Path)
    args = parser.parse_args()
    exercise([args.first.resolve(), args.second.resolve()])

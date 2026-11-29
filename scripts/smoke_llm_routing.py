#!/usr/bin/env python3
"""Exercise ordered dispatch against real HTTP providers and two packaged JVMs sharing PostgreSQL."""

import argparse
import base64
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
            target.hits.append(
                (
                    payload["model"],
                    self.headers["Authorization"] == "Bearer " + target.key,
                )
            )
            mode = target.mode
            if target.before_reply:
                target.before_reply()
            if mode == "lost":
                return
            if mode.startswith("slow"):
                time.sleep(0.8)
            if mode in ("rate", "slow-rate", "bad"):
                self.send_response(500 if mode == "bad" else 429)
                self.send_header("Content-Length", "0")
                self.end_headers()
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
                raw = json.dumps(event).encode()
                content_type = "application/json"
            self.send_response(200)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            try:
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
        "CLEVER_UPSTREAM_REQUEST_TIMEOUT_MS": "1250",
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

        assert [m.id for m in client.models.list().data] == ["chat"]
        assert chat().model == "chat" and hits() == [1, 0, 0]
        primary.mode = "rate"
        assert chat().model == "chat" and hits() == [2, 1, 0]
        totals = manage("GET", root + "usage?model_id=" + model)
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
        expect(chat, 403, "model_access_denied")
        assert hits() == [4, 2, 1]
        primary.before_reply = None
        assert chat().model == "chat" and hits() == [5, 3, 1]
        primary.before_reply = lambda: routes([])
        expect(chat, 403, "model_access_denied")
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
        assert time.monotonic() - started < 3 and hits() == [12, 6, 1]
        backup.mode = "ok"
        with socket.socket() as refused:
            refused.bind(("127.0.0.1", 0))
            current = manage("GET", root + "providers/" + providers[0])
            manage(
                "PUT",
                root + "providers/" + providers[0],
                {
                    "version": current["version"],
                    "base_url": f"http://127.0.0.1:{refused.getsockname()[1]}/v1",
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


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    verify(parser.parse_args().jar.resolve())

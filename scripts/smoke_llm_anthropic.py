#!/usr/bin/env python3
"""Exercise Anthropic Messages wire translation through two installed Clever JVMs."""

import argparse
import base64
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import socket
import threading
import time

from openai import APIError, OpenAI

from smoke_llm_openai_sdk import api, expect_error, gateway

TOOL = {"type": "function", "function": {"name": "lookup", "strict": True,
        "parameters": {"type": "object", "properties": {"city": {"type": "string"}},
                       "required": ["city"], "additionalProperties": False}}}
ARGUMENT = {"city": "東京"}
ARGUMENTS = json.dumps(ARGUMENT, ensure_ascii=False, separators=(",", ":"))
USAGE = {"input_tokens": 5, "output_tokens": 3, "cache_read_input_tokens": 2, "cache_creation_input_tokens": 4}


class Provider(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    disable_nagle_algorithm = True

    def log_message(self, *args):
        pass

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        native = self.path == "/v1/messages"
        self.server.hits.append((self.path, body, dict(self.headers.items())))
        mode = self.server.mode
        if native and mode == "fallback":
            self.reply(429, {"error": "private diagnostic"})
        elif native and body.get("stream"):
            self.stream(body, mode)
        elif native and mode == "invalid":
            self.reply(200, {"type": "message", "detail": "private diagnostic"})
        elif native and mode == "big":
            self.reply(200, {"padding": "x" * 16384})
        elif native:
            call = bool(body.get("tools"))
            content = ([{"type": "tool_use", "id": "toolu_1", "name": "lookup", "input": ARGUMENT}]
                       if call else [{"type": "text", "text": "你好，Claude"}])
            self.reply(200, {"id": "msg_1", "type": "message", "role": "assistant", "model": "private-model",
                             "content": content, "stop_reason": "tool_use" if call else "end_turn",
                             "usage": USAGE, "private": "private diagnostic"})
        else:
            assert self.path == "/backup/v1/chat/completions"
            self.reply(200, {"id": "cmpl_1", "object": "chat.completion", "created": 1, "model": "backup-private",
                             "choices": [{"index": 0, "finish_reason": "stop",
                                          "message": {"role": "assistant", "content": "fallback success"}}],
                             "usage": {"prompt_tokens": 1, "completion_tokens": 2, "total_tokens": 3}})

    def reply(self, status, value):
        raw = json.dumps(value).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("X-Provider-Private", "private-header")
        self.end_headers()
        try:
            self.wfile.write(raw)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def stream(self, request, mode):
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True

        def event(kind, **data):
            payload = json.dumps(dict(type=kind, **data), ensure_ascii=False)
            raw = (f"event: {kind}\r\ndata: {payload}\r\n\r\n").encode()
            boundary = raw.find("京".encode())
            if boundary >= 0:
                self.wfile.write(raw[:boundary + 1])
                self.wfile.flush()
                raw = raw[boundary + 1:]
            self.wfile.write(raw)
            self.wfile.flush()

        try:
            event("message_start", message={"type": "message", "role": "assistant", "id": "msg_1",
                "model": "private-model", "content": [], "usage": dict(USAGE, output_tokens=0)})
            event("ping")
            if request.get("tools"):
                event("content_block_start", index=0, content_block={
                    "type": "tool_use", "id": "toolu_1", "name": "lookup", "input": {},
                })
                for chunk in (ARGUMENTS[:9], ARGUMENTS[9:]):
                    event("content_block_delta", index=0, delta={"type": "input_json_delta", "partial_json": chunk})
                stop = "tool_use"
            else:
                event("content_block_start", index=0, content_block={"type": "text", "text": ""})
                event("content_block_delta", index=0, delta={"type": "text_delta", "text": "你好，"})
                if mode == "gated":
                    if not self.server.release.wait(3):
                        return
                elif mode == "abort":
                    self.connection.settimeout(5)
                    if self.connection.recv(1) == b"":
                        self.server.cancelled.set()
                    return
                elif mode == "bad-event":
                    event("content_block_delta", index=1, delta={"type": "text_delta", "text": "private diagnostic"})
                    return
                event("content_block_delta", index=0, delta={"type": "text_delta", "text": "Claude"})
                stop = "end_turn"
            event("content_block_stop", index=0)
            event("message_delta", delta={"stop_reason": stop}, usage={"output_tokens": 3})
            event("message_stop")
        except socket.timeout:
            return
        except (BrokenPipeError, ConnectionResetError):
            if mode == "abort":
                self.server.cancelled.set()


def exercise(installs):
    settings = {
        "CLEVER_DB_DIALECT": "postgresql",
        "CLEVER_DB_URL": os.environ["CLEVER_TEST_POSTGRES_URL"],
        "CLEVER_DB_USER": os.environ["CLEVER_TEST_POSTGRES_USER"],
        "CLEVER_DB_PASSWORD": os.environ["CLEVER_TEST_POSTGRES_PASSWORD"],
        "CLEVER_JWT_SECRET": secrets.token_urlsafe(48),
        "CLEVER_ENCRYPTION_KEY": base64.b64encode(os.urandom(32)).decode(),
        "CLEVER_BOOTSTRAP_ADMIN_PASSWORD": secrets.token_urlsafe(32),
        "CLEVER_UPSTREAM_REQUEST_TIMEOUT_MS": "1400",
        "CLEVER_UPSTREAM_MAX_RESPONSE_BYTES": "8192",
    }
    if java := os.getenv("CLEVER_TEST_JAVA_LAUNCHER"):
        settings["CLEVER_JAVA"] = java
    with ExitStack() as stack:
        server = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Provider))
        server.hits, server.mode = [], "ok"
        server.release, server.cancelled = threading.Event(), threading.Event()
        threading.Thread(target=server.serve_forever, daemon=True).start()
        stack.callback(server.shutdown)
        first, admin, _ = stack.enter_context(gateway(None, installs[0], settings, installed=True))
        second, _, _ = stack.enter_context(gateway(None, installs[1], settings, installed=True))
        endpoint = f"http://127.0.0.1:{server.server_port}"

        def manage(method, path, data=None, status=200, replica=first):
            actual, result = api(replica, method, path, data, admin)
            assert actual == status, (method, path, actual, status)
            return result

        team, other = [manage("POST", "/teams", {"name": secrets.token_hex(8)}, 201)["id"] for _ in range(2)]
        root, isolated = (f"/teams/{team}/llm/", f"/teams/{other}/llm/")
        key, backup_key, other_key = [secrets.token_urlsafe(24) for _ in range(3)]

        def provider(path, name, adapter, base, secret):
            row = manage("POST", path + "providers", dict(name=name, adapter=adapter, base_url=base, secret=secret), 201)
            assert row["adapter"] == adapter and row["has_secret"] is True and "secret" not in row
            return row["id"]

        primary = provider(root, "native", "anthropic", endpoint + "/v1", key)
        backup = provider(root, "fallback", "openai", endpoint + "/backup/v1", backup_key)
        outsider = provider(isolated, "native", "anthropic", endpoint + "/v1", other_key)

        def model(path, name, provider_id, capability, status=201):
            return manage("POST", path + "models", {
                "name": name, "provider_id": provider_id, "provider_model": "private-model",
                "capability": capability,
            }, status)

        public = model(root, "public", primary, "chat")["id"]
        model(root, "invalid-embedding", primary, "embeddings", 400)
        model(root, "invalid-responses", primary, "responses", 400)
        model(root, "invalid-team", outsider, "chat", 404)
        other_model = model(isolated, "public", outsider, "chat")["id"]
        embed = model(root, "embedding", backup, "embeddings")["id"]
        manage("PUT", root + f"models/{embed}/fallbacks",
               {"version": 0, "targets": [{"provider_id": primary, "provider_model": "unknown"}]}, 400)
        manage("PUT", root + f"providers/{primary}", {"version": 0, "adapter": "openai"}, 400)

        def client(replica, team, grants):
            issued = manage("POST", "/tokens", {"name": secrets.token_hex(8), "team_id": team,
                "permissions": ["llm.invoke"], "allowed_model_ids": grants}, 201)
            return stack.enter_context(OpenAI(base_url=replica + "/v1", api_key=issued["access_token"], max_retries=0))

        a, b = client(first, team, [public]), client(second, other, [other_model])
        message = {"role": "user", "content": "你好"}
        args = dict(model="public", messages=[{"role": "developer", "content": "instructions"}, message])
        expect_error(lambda: a.embeddings.create(model="public", input="x"), 403, "model_access_denied")
        expect_error(lambda: a.responses.create(model="public", input="x"), 403, "model_access_denied")
        expect_error(lambda: a.chat.completions.create(**args, temperature=1.5), 400, "invalid_request")
        assert not server.hits

        response = a.chat.completions.create(**args)
        assert response.model == "public" and response.choices[0].message.content == "你好，Claude"
        assert response.usage.total_tokens == 14 and response.usage.prompt_tokens_details.cached_tokens == 2
        path, data, headers = server.hits[-1]
        assert path == "/v1/messages" and data["model"] == "private-model" and data["max_tokens"] == 1024
        assert data["system"][0]["text"] == "instructions"
        lower = {k.lower(): v for k, v in headers.items()}
        assert lower["x-api-key"] == key and lower["anthropic-version"] == "2023-06-01"
        assert "authorization" not in lower and "cookie" not in lower
        assert b.chat.completions.create(**args).model == "public"
        assert {k.lower(): v for k, v in server.hits[-1][2].items()}["x-api-key"] == other_key

        tool_response = a.chat.completions.create(**args, tools=[TOOL], tool_choice="required",
                                                  parallel_tool_calls=False, max_completion_tokens=100)
        call = tool_response.choices[0].message.tool_calls[0]
        assert call.id == "toolu_1" and json.loads(call.function.arguments) == ARGUMENT
        native = server.hits[-1][1]
        assert native["tools"][0]["input_schema"] == TOOL["function"]["parameters"]
        assert native["tool_choice"] == {"type": "any", "disable_parallel_tool_use": True}
        assert native["max_tokens"] == 100
        tool_history = [message, {"role": "assistant", "tool_calls": [call.model_dump(exclude_none=True)]},
                        {"role": "tool", "tool_call_id": call.id, "content": "live result"}]
        assert a.chat.completions.create(model="public", messages=tool_history).model == "public"
        blocks = server.hits[-1][1]["messages"]
        assert blocks[1]["content"][0]["input"] == ARGUMENT
        assert blocks[2]["content"][0]["tool_use_id"] == call.id

        provider_calls = len(server.hits)
        if not server.release.is_set():
            server.mode = "gated"
        with a.chat.completions.create(**args, stream=True, stream_options={"include_usage": True}) as stream:
            pieces, final = [], None
            for event in stream:
                if event.choices and (value := event.choices[0].delta.content):
                    pieces.append(value)
                    server.release.set()
                elif event.usage:
                    final = event.usage
        assert "".join(pieces) == "你好，Claude" and final.total_tokens == 14
        assert len(server.hits) == provider_calls + 1
        server.mode = "ok"
        with a.chat.completions.create(**args, tools=[TOOL], stream=True, stream_options={"include_usage": True}) as stream:
            events = list(stream)
        calls = [tc for event in events for choice in event.choices for tc in (choice.delta.tool_calls or [])]
        assert calls[0].id == "toolu_1" and calls[0].function.name == "lookup"
        assert json.loads("".join(tc.function.arguments or "" for tc in calls)) == ARGUMENT
        assert events[-2].choices[0].finish_reason == "tool_calls" and events[-1].usage.total_tokens == 14

        usage_path = root + f"usage?model_id={public}&provider_id={primary}"
        for _ in range(40):
            totals = manage("GET", usage_path, replica=second)
            if totals["tokens"]["total"] == 70:
                break
            time.sleep(0.05)
        assert totals["requests"] == 5 and totals["tokens"] == {"input": 55, "output": 15, "total": 70, "cached": 10}

        manage("PUT", root + f"models/{public}/fallbacks",
               {"version": 0, "targets": [{"provider_id": backup, "provider_model": "backup-private"}]})
        server.mode = "fallback"
        assert a.chat.completions.create(**args).choices[0].message.content == "fallback success"
        assert [hit[0] for hit in server.hits[-2:]] == ["/v1/messages", "/backup/v1/chat/completions"]
        assert {k.lower(): v for k, v in server.hits[-1][2].items()}["authorization"] == "Bearer " + backup_key
        for mode, code in [("invalid", "upstream_error"), ("big", "upstream_response_too_large")]:
            server.mode = mode
            released = len(server.hits)
            expect_error(lambda: a.chat.completions.create(**args), 502, code)
            assert len(server.hits) == released + 1
        server.mode = "bad-event"
        released = len(server.hits)
        try:
            with a.chat.completions.create(**args, stream=True) as stream:
                list(stream)
        except APIError as exc:
            assert "private diagnostic" not in str(exc)
        else:
            raise AssertionError("Expected sanitized stream error")
        assert len(server.hits) == released + 1
        server.mode = "abort"
        started = time.monotonic()
        with a.chat.completions.create(**args, stream=True) as stream:
            for event in stream:
                if event.choices and event.choices[0].delta.content:
                    break
        assert server.cancelled.wait(max(0, 1.1 - (time.monotonic() - started)))
        print("PASS Anthropic Messages JSON/SSE, tool round-trip, cache usage, team credentials, "
              "incompatible targets, mixed-provider fallback, bounds and upstream cancellation")


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("first", type=Path)
    cli.add_argument("second", type=Path)
    args = cli.parse_args()
    exercise([args.first.resolve(), args.second.resolve()])

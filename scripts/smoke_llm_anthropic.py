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

from smoke_llm_openai_sdk import api, expect_error, gateway, wait_caller_snapshots, wait_model_update

TOOL = {"type": "function", "function": {"name": "lookup", "strict": True,
        "parameters": {"type": "object", "properties": {"city": {"type": "string"}},
                       "required": ["city"], "additionalProperties": False}}}
ARGUMENT = {"city": "東京"}
ARGUMENTS = json.dumps(ARGUMENT, ensure_ascii=False, separators=(",", ":"))
USAGE = {"input_tokens": 5, "output_tokens": 3, "cache_read_input_tokens": 2, "cache_creation_input_tokens": 4}
CHAT_USAGE = {"prompt_tokens": 8, "completion_tokens": 3, "total_tokens": 11,
              "prompt_tokens_details": {"cached_tokens": 2}}


class Provider(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    disable_nagle_algorithm = True

    def log_message(self, *args):
        pass

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        native = self.path.endswith("/v1/messages")
        self.server.hits.append((self.path, body, dict(self.headers.items())))
        mode = self.server.mode
        if self.path.endswith("/v1/messages/count_tokens"):
            if self.path == "/v1/messages/count_tokens" and mode == "fallback":
                self.reply(429, {"error": "private diagnostic"})
            elif mode == "invalid-count":
                self.reply(200, {"input_tokens": "private diagnostic"})
            elif mode == "count-provider-error":
                self.reply(502, {"error": "private diagnostic"})
            else:
                self.reply(200, {"input_tokens": 37, "internal": "private diagnostic"})
        elif self.path == "/v1/messages" and mode in ("fallback", "bridge-bad-event"):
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
                             "stop_sequence": None, "usage": USAGE})
        elif "max_completion_tokens" in body:
            assert self.path == "/backup/v1/chat/completions"
            self.chat(body, mode)
        else:
            assert self.path == "/backup/v1/chat/completions"
            self.reply(200, {"id": "cmpl_1", "object": "chat.completion", "created": 1, "model": "backup-private",
                             "choices": [{"index": 0, "finish_reason": "stop",
                                          "message": {"role": "assistant", "content": "fallback success"}}],
                             "usage": {"prompt_tokens": 1, "completion_tokens": 2, "total_tokens": 3}})

    def chat(self, request, mode):
        envelope = {"id": "cmpl_bridge", "created": 1, "model": "backup-private"}
        names = [item["function"]["name"] for item in request.get("tools", [])]
        args = ('{"city":"x","city":"duplicate"}' if mode == "bad-tool" else ARGUMENTS)
        if not request.get("stream"):
            message = {"role": "assistant", "content": "fallback success"}
            stop = "stop"
            if names:
                message["content"] = None
                message["tool_calls"] = [{"type": "function", "id": "call_0",
                    "function": {"name": names[0], "arguments": args}}]
                stop = "tool_calls"
            self.reply(200, dict(envelope, object="chat.completion", usage=CHAT_USAGE,
                choices=[{"index": 0, "finish_reason": stop, "message": message}]))
            return
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True

        def chunk(delta=None, stop=None, usage=None):
            choice = [] if delta is None else [{"index": 0, "delta": delta, "finish_reason": stop}]
            payload = json.dumps(dict(envelope, object="chat.completion.chunk", choices=choice, usage=usage),
                                 ensure_ascii=False)
            self.wfile.write(f"data: {payload}\r\n\r\n".encode())
            self.wfile.flush()

        try:
            chunk({"role": "assistant"})
            if names:
                for index, name in enumerate(names):
                    chunk({"tool_calls": [{"index": index, "id": f"call_{index}", "type": "function",
                                          "function": {"name": name, "arguments": args[:9]}}]})
                for index in reversed(range(len(names))):
                    chunk({"tool_calls": [{"index": index, "function": {"arguments": args[9:]}}]})
                chunk({}, "tool_calls")
            else:
                chunk({"content": "你好，"})
                if mode == "bridge-gated" and not self.server.release.wait(3):
                    return
                if mode == "bridge-abort":
                    self.connection.settimeout(5)
                    if self.connection.recv(1) == b"":
                        self.server.cancelled.set()
                    return
                if mode == "bridge-bad-event":
                    self.wfile.write(b"data: private diagnostic\n\n")
                    self.wfile.flush()
                    return
                chunk({"content": "OpenAI"})
                chunk({}, "stop")
            chunk(usage=CHAT_USAGE)
            self.wfile.write(b"data: [DONE]\n\n")
            self.wfile.flush()
        except socket.timeout:
            pass
        except (BrokenPipeError, ConnectionResetError):
            if mode == "bridge-abort":
                self.server.cancelled.set()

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
                "model": "private-model", "content": [], "stop_reason": None, "stop_sequence": None,
                "usage": dict(USAGE, output_tokens=0)})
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
            event("message_delta", delta={"stop_reason": stop, "stop_sequence": None}, usage={"output_tokens": 3})
            event("message_stop")
        except socket.timeout:
            return
        except (BrokenPipeError, ConnectionResetError):
            if mode == "abort":
                self.server.cancelled.set()


def exercise(installs, native_sdk=False):
    settings = {
        "CLEVER_DB_DIALECT": "postgresql",
        "CLEVER_LLM_ACCOUNTING_MODE": "database",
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

        def client(replica, team, grants, name="public"):
            issued = manage("POST", "/tokens", {"name": secrets.token_hex(8), "team_id": team,
                "permissions": ["llm.invoke"], "allowed_model_ids": grants}, 201)
            wait_caller_snapshots((first, second), issued["access_token"], (name,))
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
        assert totals["requests"] == 5 and totals["tokens"] == {"input": 55, "output": 15, "total": 70, "cached": 10, "cache_creation": 20}

        manage("PUT", root + f"models/{public}/fallbacks",
               {"version": 0, "targets": [{"provider_id": backup, "provider_model": "backup-private"}]})
        wait_model_update(manage, (first, second), team, public, "public")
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
        server.mode = "ok"
        cache_alias = manage("POST", root + "models", {
            "name": "prompt-cache", "provider_id": primary, "provider_model": "claude-cache-fixture",
            "anthropic_prompt_cache": {"ttl": "1h", "max_breakpoints": 2},
        }, 201)["id"]
        cache = client(second, team, [cache_alias], "prompt-cache")
        request = dict(args, model="prompt-cache")
        marker = {"type": "ephemeral", "ttl": "1h"}
        result = cache.chat.completions.create(**request)
        assert result.usage.total_tokens == 14
        payload = server.hits[-1][1]
        assert payload["system"][-1]["cache_control"] == marker
        assert payload["messages"][-1]["content"][-1]["cache_control"] == marker
        manage("PUT", root + f"models/{cache_alias}/fallbacks",
               {"version": 0, "targets": [{"provider_id": backup, "provider_model": "backup-private"}]})
        wait_model_update(manage, (first, second), team, cache_alias, "prompt-cache")
        server.mode = "fallback"
        assert cache.chat.completions.create(**request).choices[0].message.content == "fallback success"
        assert server.hits[-2][1]["system"][-1]["cache_control"] == marker
        assert "cache_control" not in json.dumps(server.hits[-1][1])
        if native_sdk:
            native_clients(
                stack, server, manage, first, second, team, root, public, b.api_key,
                primary, backup, embed, key, backup_key, other_key, endpoint,
            )


def native_clients(stack, server, manage, first, second, team, root, public, other_token,
                   primary, backup, embed, upstream_key, backup_key, other_key, endpoint):
    from anthropic import Anthropic, APIError as AnthropicError, APIStatusError as AnthropicStatus
    from urllib.error import HTTPError
    from urllib.request import Request, urlopen

    native_token = manage("POST", "/tokens", {"name": secrets.token_hex(8), "team_id": team,
        "permissions": ["llm.invoke"], "allowed_model_ids": [public]}, 201)
    token = native_token["access_token"]
    caller_id = native_token["token"]["id"]
    wait_caller_snapshots((first, second), token, ("public",))
    native = stack.enter_context(Anthropic(base_url=first, api_key=token, max_retries=0))
    replica = stack.enter_context(Anthropic(base_url=second, api_key=token, max_retries=0))
    foreign = stack.enter_context(Anthropic(base_url=second, api_key=other_token, max_retries=0))
    args = dict(model="public", max_tokens=128, messages=[{"role": "user", "content": "你好"}])
    tool = {"name": "lookup", "input_schema": TOOL["function"]["parameters"]}

    def denied(call, status, code):
        try:
            call()
        except AnthropicStatus as exc:
            assert exc.status_code == status
            assert exc.body.get("error", exc.body)["type"] == code
            assert "private diagnostic" not in str(exc)
        else:
            raise AssertionError("Expected Anthropic API error")

    def raw(body, status, extra=None, path="/v1/messages"):
        request = Request(first + path, method="POST", data=body, headers={
            "Content-Type": "application/json", "X-API-Key": token, **(extra or {}),
        })
        try:
            with urlopen(request, timeout=5) as result:
                assert result.status == status
                return json.load(result)
        except HTTPError as exc:
            assert exc.code == status
            return json.load(exc)

    server.mode = "ok"
    usage_path = root + f"usage?model_id={public}&provider_id={primary}&caller_id={caller_id}"
    openai_only = manage("POST", root + "models", {
        "name": "openai-only", "provider_id": backup, "provider_model": "private-model",
    }, 201)["id"]
    issued = manage("POST", "/tokens", {"name": secrets.token_hex(8), "team_id": team,
        "permissions": ["llm.invoke"], "allowed_model_ids": [openai_only, embed]}, 201)
    wait_caller_snapshots((first, second), issued["access_token"], ("openai-only", "embedding"))
    bridge = stack.enter_context(Anthropic(base_url=first, api_key=issued["access_token"], max_retries=0))
    before = len(server.hits)
    denied(lambda: bridge.messages.create(**dict(args, model="openai-only", top_k=8)), 403, "permission_error")
    denied(lambda: bridge.messages.create(**dict(args, model="embedding", top_k=8)), 403, "permission_error")
    denied(lambda: bridge.messages.create(**dict(args, model="embedding")), 403, "permission_error")
    denied(lambda: foreign.messages.create(**dict(args, model="openai-only")), 403, "permission_error")
    denied(lambda: native.messages.create(**dict(args, max_tokens=0)), 400, "invalid_request_error")
    denied(lambda: native.messages.create(**dict(args, messages=[{"role": "user", "content": [
        {"type": "tool_result", "tool_use_id": "unknown", "content": "invalid"},
    ]}])), 400, "invalid_request_error")
    assert raw(b'{"model":"public","model":"public"}', 400)["type"] == "error"
    assert raw(json.dumps(args).encode(), 401, {"Authorization": "Bearer " + token})["type"] == "error"
    assert raw(json.dumps(args).encode(), 400, {"Anthropic-Version": "invalid"})["type"] == "error"
    assert len(server.hits) == before

    result = native.messages.create(**args)
    assert result.model == "public" and result.content[0].text == "你好，Claude"
    assert result.usage.cache_read_input_tokens == 2 and result.stop_reason == "end_turn"
    path, body, headers = server.hits[-1]
    assert path == "/v1/messages" and body["model"] == "private-model" and body["messages"] == args["messages"]
    headers = {k.lower(): v for k, v in headers.items()}
    assert headers["x-api-key"] == upstream_key and "authorization" not in headers
    assert foreign.messages.create(**args).model == "public"
    assert {k.lower(): v for k, v in server.hits[-1][2].items()}["x-api-key"] == other_key

    with replica.messages.stream(**args, tools=[tool]) as stream:
        streamed = stream.get_final_message()
    call = streamed.content[0]
    assert streamed.model == "public" and streamed.stop_reason == "tool_use"
    assert call.id == "toolu_1" and call.input == ARGUMENT
    history = args["messages"] + [
        {"role": "assistant", "content": [call.model_dump(exclude_none=True)]},
        {"role": "user", "content": [{"type": "tool_result", "tool_use_id": call.id, "content": "tool reply"}]},
    ]
    assert native.messages.create(**dict(args, messages=history)).model == "public"
    assert server.hits[-1][1]["messages"][-1]["content"][0]["tool_use_id"] == call.id
    for _ in range(40):
        usage = manage("GET", usage_path, replica=second)
        if usage["tokens"]["total"] == 42:
            break
        time.sleep(0.05)
    assert usage["requests"] == 3 and usage["tokens"] == {"input": 33, "output": 9, "total": 42, "cached": 6, "cache_creation": 12}

    standby_key = secrets.token_urlsafe(24)
    standby = manage("POST", root + "providers", {
        "name": "native-standby", "adapter": "anthropic", "base_url": endpoint + "/native-backup/v1",
        "secret": standby_key,
    }, 201)["id"]
    manage("PUT", root + f"models/{public}/fallbacks", {"version": 1, "targets": [
        {"provider_id": backup, "provider_model": "backup-private"},
        {"provider_id": standby, "provider_model": "standby-private"},
    ]})
    wait_model_update(manage, (first, second), team, public, "public")
    server.mode = "fallback"
    assert native.messages.create(**args).content[0].text == "fallback success"
    assert [hit[0] for hit in server.hits[-2:]] == ["/v1/messages", "/backup/v1/chat/completions"]
    assert native.messages.create(**args, top_k=4).model == "public"
    assert [hit[0] for hit in server.hits[-2:]] == ["/v1/messages", "/native-backup/v1/messages"]
    assert {k.lower(): v for k, v in server.hits[-1][2].items()}["x-api-key"] == standby_key
    server.mode = "bad-event"
    before = len(server.hits)
    try:
        with native.messages.stream(**args) as stream:
            stream.get_final_message()
    except AnthropicError as exc:
        assert "private diagnostic" not in str(exc)
    else:
        raise AssertionError("Expected sanitized Anthropic stream error")
    assert len(server.hits) == before + 1
    server.mode = "abort"
    server.cancelled.clear()
    started = time.monotonic()
    with native.messages.stream(**args) as stream:
        assert next(iter(stream.text_stream)) == "你好，"
    assert server.cancelled.wait(max(0, 1.1 - (time.monotonic() - started)))
    print("PASS caller-facing Anthropic SDK JSON/SSE, tools, team grants, usage, compatible and native-only failover, "
          "sanitized stream failure and cancellation")

    count_path = "/v1/messages/count_tokens"
    count_args = dict(model="public", system="Count the following message", tools=[tool],
        messages=[{"role": "user", "content": [
            {"type": "text", "text": "你好"},
            {"type": "image", "source": {"type": "url", "url": "https://example.org/image.png"}},
        ]}])
    counted = manage("POST", "/tokens", {"name": secrets.token_hex(8), "team_id": team,
        "permissions": ["llm.invoke"], "allowed_model_ids": [public]}, 201)
    count_id = counted["token"]["id"]
    wait_caller_snapshots((first, second), counted["access_token"], ("public",))
    count_client = stack.enter_context(Anthropic(
        base_url=second, api_key=counted["access_token"], max_retries=0,
    ))
    manage("PUT", root + f"quotas/callers/{count_id}", {"version": 0, "daily_tokens": 1})
    wait_model_update(manage, (first, second), team, public, "public")
    server.mode = "ok"
    before = len(server.hits)
    denied(lambda: bridge.messages.count_tokens(**dict(count_args, model="openai-only")), 403, "permission_error")
    denied(lambda: foreign.messages.count_tokens(**dict(count_args, model="openai-only")), 403, "permission_error")
    denied(lambda: count_client.messages.count_tokens(**dict(count_args, messages=[])), 400, "invalid_request_error")
    assert raw(json.dumps(dict(count_args, stream=True)).encode(), 400, path=count_path)["type"] == "error"
    assert len(server.hits) == before

    assert count_client.messages.count_tokens(**count_args).input_tokens == 37
    path, body, headers = server.hits[-1]
    assert path == count_path and body == dict(count_args, model="private-model")
    headers = {k.lower(): v for k, v in headers.items()}
    assert headers["x-api-key"] == upstream_key and "authorization" not in headers
    assert raw(json.dumps(count_args).encode(), 200, path=count_path) == {"input_tokens": 37}
    count_usage_path = root + f"usage?model_id={public}&caller_id={count_id}"
    usage = manage("GET", count_usage_path)
    assert usage["requests"] == 1 and all(value is None for value in usage["tokens"].values())

    for mode in ("invalid-count", "count-provider-error"):
        server.mode = mode
        before = len(server.hits)
        denied(lambda: count_client.messages.count_tokens(**count_args), 502, "api_error")
        assert len(server.hits) == before + 1
    server.mode = "fallback"
    assert count_client.messages.count_tokens(**count_args).input_tokens == 37
    assert [hit[0] for hit in server.hits[-2:]] == [count_path, "/native-backup" + count_path]
    assert {k.lower(): v for k, v in server.hits[-1][2].items()}["x-api-key"] == standby_key

    server.mode = "ok"
    assert count_client.messages.create(**args).usage.output_tokens == 3
    before = len(server.hits)
    denied(lambda: count_client.messages.create(**args), 429, "rate_limit_error")
    assert len(server.hits) == before
    assert count_client.messages.count_tokens(**count_args).input_tokens == 37
    usage = manage("GET", count_usage_path)
    assert usage["requests"] == 6 and usage["attempts"] == 7
    assert usage["tokens"] == {"input": 11, "output": 3, "total": 14, "cached": 2, "cache_creation": 4}
    print("PASS Anthropic SDK token counting, text/tool/image wire shape, zero-dispatch rejections, "
          "native failover and separation from inference Token quotas")


    bridge_args = dict(count_args, model="openai-only", max_tokens=128, temperature=0.2,
                       stop_sequences=["stop-here"])
    result = bridge.messages.create(**bridge_args, tool_choice={"type": "tool", "name": "lookup",
                                                               "disable_parallel_tool_use": True})
    call = result.content[0]
    assert (result.model, result.stop_reason, call.id, call.input) == ("openai-only", "tool_use", "call_0", ARGUMENT)
    assert (result.usage.input_tokens, result.usage.output_tokens, result.usage.cache_read_input_tokens) == (6, 3, 2)
    path, body, headers = server.hits[-1]
    assert path == "/backup/v1/chat/completions" and body["model"] == "private-model"
    assert body["max_completion_tokens"] == 128 and body["stop"] == ["stop-here"] and body["temperature"] == 0.2
    assert body["parallel_tool_calls"] is False and body["tool_choice"] == {
        "type": "function", "function": {"name": "lookup"}}
    assert body["tools"][0]["function"]["parameters"] == tool["input_schema"]
    assert body["messages"][0] == {"role": "system", "content": count_args["system"]}
    assert body["messages"][1]["content"][1] == {
        "type": "image_url", "image_url": {"url": "https://example.org/image.png"}}
    headers = {k.lower(): v for k, v in headers.items()}
    assert headers["authorization"] == "Bearer " + backup_key and "x-api-key" not in headers
    assert "anthropic-version" not in headers
    history = bridge_args["messages"] + [
        {"role": "assistant", "content": [call.model_dump(exclude_none=True)]},
        {"role": "user", "content": [{"type": "tool_result", "tool_use_id": call.id, "content": "observed"},
                                     {"type": "text", "text": "continue"}]},
    ]
    simple = dict(args, model="openai-only")
    assert bridge.messages.create(**dict(simple, messages=history)).content[0].text == "fallback success"
    messages = server.hits[-1][1]["messages"]
    assert json.loads(messages[-3]["tool_calls"][0]["function"]["arguments"]) == ARGUMENT
    assert messages[-2] == {"role": "tool", "tool_call_id": call.id, "content": "observed"}
    assert messages[-1] == {"role": "user", "content": [{"type": "text", "text": "continue"}]}

    server.mode = "bridge-gated"
    server.release.clear()
    with bridge.messages.stream(**simple) as stream:
        pieces = iter(stream.text_stream)
        assert next(pieces) == "你好，"
        server.release.set()
        assert "".join(pieces) == "OpenAI"
        result = stream.get_final_message()
    assert result.model == "openai-only" and result.stop_reason == "end_turn"
    assert (result.usage.input_tokens, result.usage.output_tokens, result.usage.cache_read_input_tokens) == (6, 3, 2)
    assert server.hits[-1][1]["stream_options"] == {"include_usage": True}

    server.mode = "ok"
    with bridge.messages.stream(**simple, tools=[tool, dict(tool, name="weather")]) as stream:
        result = stream.get_final_message()
    assert result.stop_reason == "tool_use"
    assert [(block.id, block.name, block.input) for block in result.content] == [
        ("call_0", "lookup", ARGUMENT), ("call_1", "weather", ARGUMENT)]
    bridge_id = issued["token"]["id"]
    accounting = root + f"usage?model_id={openai_only}&provider_id={backup}&caller_id={bridge_id}"
    for _ in range(40):
        usage = manage("GET", accounting, replica=second)
        if usage["tokens"]["total"] == 44:
            break
        time.sleep(0.05)
    assert usage["requests"] == 4 and usage["tokens"] == {"input": 32, "output": 12, "total": 44, "cached": 8}

    server.mode = "bad-tool"
    denied(lambda: bridge.messages.create(**simple, tools=[tool]), 502, "api_error")
    server.mode = "bridge-bad-event"
    before = len(server.hits)
    try:
        with native.messages.stream(**args) as stream:
            stream.get_final_message()
    except AnthropicError as exc:
        assert "private diagnostic" not in str(exc)
    else:
        raise AssertionError("Expected an Anthropic error after the bridged stream started")
    assert [hit[0] for hit in server.hits[before:]] == ["/v1/messages", "/backup/v1/chat/completions"]

    server.mode = "bridge-abort"
    server.cancelled.clear()
    started = time.monotonic()
    with bridge.messages.stream(**simple) as stream:
        assert next(iter(stream.text_stream)) == "你好，"
    assert server.cancelled.wait(max(0, 1.1 - (time.monotonic() - started)))
    print("PASS Anthropic SDK to Chat Completions JSON/SSE, tool history and parallel deltas, images, "
          "usage, zero-dispatch fences, mixed failover, no stream replay and cancellation")


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("first", type=Path)
    cli.add_argument("second", type=Path)
    cli.add_argument("--native-sdk", action="store_true", help="also exercise the Anthropic Python SDK")
    args = cli.parse_args()
    exercise([args.first.resolve(), args.second.resolve()], args.native_sdk)

#!/usr/bin/env python3
"""Verify bridged Responses with two JVMs, real HTTP providers and a shared PostgreSQL database."""

import argparse
import base64
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import tempfile
import threading
import time

import httpx
from openai import OpenAI

from smoke_llm_console import browser, configure
from smoke_llm_openai_sdk import api, expect_error, gateway, wait_caller_snapshots
from smoke_llm_responses import ARGUMENTS, TEXT, TOOL


class Provider(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        anthropic = self.path == "/claude/v1/messages"
        native = self.path == "/chat/v1/responses"
        assert anthropic or native or self.path == "/chat/v1/chat/completions", self.path
        assert self.headers["x-api-key" if anthropic else "Authorization"] == (
            self.server.key if anthropic else "Bearer " + self.server.key
        )
        self.server.hits.append((self.path, body))
        tools = bool(body.get("tools"))
        if native:
            assert body["store"] is False
            self.json({"object": "response", "id": "resp_native_fixture", "model": body["model"],
                       "created_at": 1, "status": "completed", "output": [
                           {"type": "message", "role": "assistant", "id": "msg_native",
                            "status": "completed", "content": [{"type": "output_text", "text": TEXT}]},
                       ], "usage": {"input_tokens": 5, "output_tokens": 2, "total_tokens": 7}})
            return

        ident = "call_bridge_1"
        usage = {"prompt_tokens": 5, "completion_tokens": 2, "total_tokens": 7,
                 "prompt_tokens_details": {"cached_tokens": 1}}
        anthropic_usage = {"input_tokens": 4, "output_tokens": 2, "cache_read_input_tokens": 1}
        header = {"id": "provider_private_id", "model": body["model"]}
        if anthropic:
            assert body["model"] == "anthropic-private"
            stop = "tool_use" if tools else "end_turn"
            call = {"type": "tool_use", "id": ident, "name": "lookup", "input": json.loads(ARGUMENTS)}
            block = {"type": "text", "text": TEXT}
            result = dict(header, type="message", role="assistant", content=[call if tools else block],
                          stop_reason=stop, usage=anthropic_usage)
        else:
            assert body["model"] == "chat-private"
            stop = "tool_calls" if tools else "stop"
            call = {"id": ident, "type": "function", "function": {"name": "lookup", "arguments": ARGUMENTS}}
            message = {"role": "assistant", "content": None if tools else TEXT}
            if tools:
                message["tool_calls"] = [call]
            result = dict(header, object="chat.completion", created=1, usage=usage,
                          choices=[{"index": 0, "finish_reason": stop, "message": message}])
        if not body.get("stream"):
            self.json(result)
            return
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True
        try:
            if anthropic:
                self.frame({"type": "message_start", "message": dict(
                    result, content=[], usage=dict(anthropic_usage, output_tokens=0))})
                started = dict(call, input={}) if tools else dict(block, text="")
                self.frame({"type": "content_block_start", "index": 0, "content_block": started})
                first, second = (ARGUMENTS[:7], ARGUMENTS[7:]) if tools else (TEXT[:3], TEXT[3:])
                key, kind = ("partial_json", "input_json_delta") if tools else ("text", "text_delta")
                self.frame({"type": "content_block_delta", "index": 0, "delta": {"type": kind, key: first}})
                self.frame({"type": "content_block_delta", "index": 0, "delta": {"type": kind, key: second}})
                self.frame({"type": "content_block_stop", "index": 0})
                self.frame({"type": "message_delta", "delta": {"stop_reason": stop},
                            "usage": {"output_tokens": 2}})
                self.frame({"type": "message_stop"})
            else:
                assert body["stream_options"]["include_usage"] is True
                def chunk(delta, finish=None):
                    self.frame(dict(header, object="chat.completion.chunk", created=1,
                                    choices=[{"index": 0, "delta": delta, "finish_reason": finish}]))
                chunk({"role": "assistant"})
                if tools:
                    chunk({"tool_calls": [dict(call, index=0, function={"name": "lookup", "arguments": ARGUMENTS[:7]})]})
                    chunk({"tool_calls": [{"index": 0, "function": {"arguments": ARGUMENTS[7:]}}]})
                else:
                    chunk({"content": TEXT[:3]})
                    if self.server.mode == "truncate":
                        return
                    if self.server.mode == "live":
                        assert self.server.release_tail.wait(3), "text delta was not delivered live"
                    chunk({"content": TEXT[3:]})
                chunk({}, stop)
                self.frame(dict(header, object="chat.completion.chunk", created=1, choices=[], usage=usage))
                self.frame("[DONE]")
        except (BrokenPipeError, ConnectionResetError):
            pass

    def frame(self, value):
        text = value if isinstance(value, str) else json.dumps(value, ensure_ascii=False)
        self.wfile.write(("data: " + text + "\n\n").encode())
        self.wfile.flush()

    def json(self, value):
        data = json.dumps(value, ensure_ascii=False).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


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
    }
    with ExitStack() as stack:
        origin = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Provider))
        origin.hits, origin.mode, origin.key = [], "normal", secrets.token_urlsafe(30)
        origin.release_tail = threading.Event()
        threading.Thread(target=origin.serve_forever, daemon=True).start()
        stack.callback(origin.shutdown)

        def replica():
            root = Path(stack.enter_context(tempfile.TemporaryDirectory()))
            return stack.enter_context(gateway(jar, root, settings, startup_timeout=150))

        first, admin, proc1 = replica()
        second, _, proc2 = replica()
        assert first != second and proc1.pid != proc2.pid
        actor, session = configure(first, admin, secrets.token_hex(6))
        team = actor["team"]
        root = f"/teams/{team}/llm/"

        def manage(method, suffix, payload=None, status=200, peer=first):
            code, data = api(peer, method, root + suffix, payload, session)
            assert code == status, (method, suffix, code, status)
            return data

        chat = manage("POST", "providers", {
            "name": "Chat-only fixture", "adapter": "openai", "secret": origin.key,
            "base_url": f"http://127.0.0.1:{origin.server_port}/chat/v1",
        }, 201)
        anthropic = manage("POST", "providers", {
            "name": "Anthropic fixture", "adapter": "anthropic", "secret": origin.key,
            "base_url": f"http://127.0.0.1:{origin.server_port}/claude/v1",
        }, 201)
        manage("POST", "models", {"name": "invalid-native", "provider_id": anthropic["id"],
                                  "provider_model": "anthropic-private", "capability": "responses"}, 400)
        models = [
            {"name": "chat-bridge", "provider": chat["name"], "upstream": "chat-private"},
            {"name": "anthropic-bridge", "provider": anthropic["name"], "upstream": "anthropic-private"},
        ]
        browser(first, actor, "responses-bridge-create", models=models)
        browser(second, actor, "responses-bridge-read", models=models)
        config = {row["name"]: row for row in manage("GET", "models", peer=second)["items"]}
        assert {model["capability"] for model in config.values()} == {"responses_bridge"}
        native = manage("POST", "models", {"name": "native", "provider_id": chat["id"],
                                            "provider_model": "native-private", "capability": "responses"}, 201)
        code, issued = api(first, "POST", "/tokens", {
            "name": "responses-bridge-smoke", "team_id": team, "permissions": ["llm.invoke"],
            "allowed_model_ids": [native["id"]] + [row["id"] for row in config.values()],
        }, session)
        assert code == 201
        wait_caller_snapshots((first, second), issued["access_token"], ("chat-bridge", "anthropic-bridge", "native"))

        def client(base):
            return stack.enter_context(OpenAI(base_url=base + "/v1", api_key=issued["access_token"], max_retries=0))

        a, b = client(first), client(second)
        assert {entry.id for entry in b.models.list().data} == {"chat-bridge", "anthropic-bridge", "native"}
        for extra in ({"store": True}, {"previous_response_id": "resp_old"}, {"background": True}):
            assert api(first, "POST", "/v1/responses", {"model": "chat-bridge", "input": "hello", **extra},
                       issued["access_token"])[0] == 400
        expect_error(lambda: b.chat.completions.create(
            model="chat-bridge", messages=[{"role": "user", "content": "hello"}]), 403, "model_access_denied")
        assert origin.hits == []

        expected = {"chat-bridge": 0, "anthropic-bridge": 0}
        for name, sdk in (("chat-bridge", a), ("anthropic-bridge", b)):
            result = sdk.responses.create(model=name, input="你好", instructions="Follow instructions", max_output_tokens=64)
            assert result.model == name and result.output_text == TEXT and result.id.startswith("resp_")
            assert result.usage.total_tokens == 7 and result.usage.input_tokens_details.cached_tokens == 1
            request = origin.hits[-1][1]
            if name == "chat-bridge":
                # Legacy instruction policy maps leading instructions to system on compatible origins.
                assert request["messages"][0] == {"role": "system", "content": "Follow instructions"}
                assert request["max_completion_tokens"] == 64
            else:
                assert request["system"][0]["text"] == "Follow instructions" and request["max_tokens"] == 64
            assert "store" not in request
            expected[name] += 1

        for name, sdk in (("chat-bridge", b), ("anthropic-bridge", a)):
            selected = {"type": "function", "name": "lookup"}
            reply = sdk.responses.create(model=name, input="tool please", tools=[TOOL], tool_choice=selected)
            call = reply.output[0]
            assert (call.call_id, call.name, call.arguments) == ("call_bridge_1", "lookup", ARGUMENTS)
            with sdk.responses.create(model=name, input="tool please", tools=[TOOL], stream=True) as stream:
                events = list(stream)
            assert [event.sequence_number for event in events] == list(range(len(events)))
            assert "".join(event.delta for event in events
                           if event.type == "response.function_call_arguments.delta") == ARGUMENTS
            assert events[-1].type == "response.completed"
            final = events[-1].response
            assert final.model == name and final.output[0].call_id == call.call_id and final.usage.total_tokens == 7
            expected[name] += 2

        follow = b.responses.create(model="anthropic-bridge", input=[
            {"role": "user", "content": "look it up"},
            {"type": "function_call", "name": "lookup", "call_id": "call_bridge_1", "arguments": ARGUMENTS},
            {"type": "function_call_output", "call_id": "call_bridge_1", "output": TEXT},
        ])
        assert follow.output_text == TEXT
        replay = origin.hits[-1][1]["messages"]
        assert replay[1]["content"][0]["id"] == replay[2]["content"][0]["tool_use_id"] == "call_bridge_1"
        expected["anthropic-bridge"] += 1

        origin.mode = "live"
        with b.responses.create(model="chat-bridge", input="stream please", stream=True) as stream:
            streamed = []
            for event in stream:
                streamed.append(event)
                if event.type == "response.output_text.delta":
                    origin.release_tail.set()
        assert "".join(event.delta for event in streamed if event.type == "response.output_text.delta") == TEXT
        assert streamed[-1].type == "response.completed" and streamed[-1].response.output_text == TEXT
        expected["chat-bridge"] += 1
        assert a.responses.create(model="native", input="native").id == "resp_native_fixture"
        assert origin.hits[-1][0] == "/chat/v1/responses"

        for name, count in expected.items():
            path = "usage?model_id=" + config[name]["id"]
            for _ in range(40):
                usage = manage("GET", path, peer=second)
                if (usage["requests"], usage["attempts"], usage["tokens"]["total"]) == (count, count, count * 7):
                    break
                time.sleep(0.05)
            else:
                raise AssertionError("Bridge usage did not settle across replicas")

        origin.mode = "truncate"
        hits = len(origin.hits)
        response = httpx.post(first + "/v1/responses", headers={"Authorization": "Bearer " + issued["access_token"]},
                              json={"model": "chat-bridge", "input": "truncated", "stream": True}, timeout=7)
        assert response.status_code == 200
        assert "event: error" in response.text and "event: response.completed" not in response.text
        assert len(origin.hits) == hits + 1
        print("PASS Responses bridge on two JVM replicas: Chromium create/read, both upstream adapters, SDK JSON/SSE, "
              "live text, tool replay, terminal failure, native dispatch, denied inputs and shared usage")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    options = parser.parse_args()
    verify(options.jar.resolve())

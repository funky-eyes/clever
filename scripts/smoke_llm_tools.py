#!/usr/bin/env python3
"""Exercise OpenAI function tools on two packaged JVMs using real HTTP and the OpenAI SDK."""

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
from urllib.parse import urlencode

from openai import APIError, APIStatusError, OpenAI
from smoke_llm_openai_sdk import (api, expect_error, gateway, policy_changed_probe, setup,
                                  wait_caller_snapshots)


def tool(name):
    return {
        "type": "function",
        "function": {
            "name": name,
            "parameters": {
                "type": "object",
                "properties": {"place": {"type": "string"}},
            },
        },
    }


def call(index, name, arguments):
    return {
        "id": "call_" + str(index),
        "type": "function",
        "function": {"name": name, "arguments": arguments},
    }


USAGE = {"prompt_tokens": 2, "completion_tokens": 3, "total_tokens": 5}
ARGUMENTS = '{"place":"東京"}'


class TrackingProviderServer(ThreadingHTTPServer):
    def get_request(self):
        connection = super().get_request()
        self.accepted.append(True)
        return connection


class Provider(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def do_POST(self):
        payload = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        authorized = self.headers.get_all("Authorization") == [
            "Bearer " + self.server.key
        ]
        self.server.hits.append((authorized, self.path, payload))
        mode = payload["messages"][-1]["content"]
        if payload.get("stream"):
            self.stream(mode)
            return
        message = {
            "role": "assistant",
            "content": None,
            "tool_calls": [call(0, "weather", ARGUMENTS)],
        }
        reason = "tool_calls"
        if mode == "unknown-output":
            message["tool_calls"][0]["function"]["name"] = "other"
        if payload["messages"][-1]["role"] == "tool":
            message = {"role": "assistant", "content": "東京 17°C"}
            reason = "stop"
        result = {
            "object": "chat.completion",
            "id": "tools-buffered",
            "created": 1,
            "model": "vendor-native",
            "choices": [{"index": 0, "finish_reason": reason, "message": message}],
            "usage": USAGE,
        }
        response = json.dumps(result, ensure_ascii=False).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(response)))
        self.end_headers()
        self.wfile.write(response)

    def stream(self, mode):
        self.close_connection = True
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Connection", "close")
        self.end_headers()

        def send(delta=None, reason=None, usage=None):
            packet = {
                "object": "chat.completion.chunk",
                "id": "tools-stream",
                "created": 1,
                "model": "vendor-native",
                "choices": []
                if delta is None
                else [{"index": 0, "delta": delta, "finish_reason": reason}],
            }
            if usage is not None:
                packet["usage"] = usage
            self.wfile.write(
                b"data: " + json.dumps(packet, ensure_ascii=False).encode() + b"\n\n"
            )
            self.wfile.flush()

        try:
            if mode == "whole-calls":
                send({"role": "assistant", "tool_calls": [call(0, "weather", ARGUMENTS)]})
                send({"tool_calls": [call(1, "time", "{}")]})
                send({}, "stop")
                send(usage=USAGE)
                self.wfile.write(b"data: [DONE]\n\n")
                return
            first = {"index": 0, **call(0, "weather", ARGUMENTS[:10])}
            if mode == "bad-first":
                first["index"] = 128
            send({"role": "assistant", "tool_calls": [first]})
            if mode == "bad-first":
                return
            if mode == "bad-mid":
                send(
                    {
                        "tool_calls": [
                            {"index": 3, "function": {"arguments": "out of order"}}
                        ]
                    }
                )
                return
            if not self.server.release.wait(5):
                return
            send(
                {
                    "tool_calls": [
                        {"index": 0, "function": {"arguments": ARGUMENTS[10:]}},
                        {"index": 1, **call(1, "time", "{}")},
                    ],
                }
            )
            send({}, "tool_calls")
            send(usage=USAGE)
            self.wfile.write(b"data: [DONE]\n\n")
        except (BrokenPipeError, ConnectionResetError):
            pass


def expect_invalid_without_dispatch(action, providers, wait_for_snapshot):
    """Validate malformed input only; never replay inference or an observed provider dispatch."""
    def assert_no_dispatch():
        assert all(not provider.accepted and not provider.hits for provider in providers), (
            "invalid request reached a provider"
        )

    for attempt in range(3):
        assert_no_dispatch()
        try:
            action()
        except APIStatusError as exc:
            assert_no_dispatch()
            detail = exc.response.json()
            if exc.status_code == 400:
                error = detail["error"]
                assert error["code"] == "invalid_request" and set(error) == {"type", "code", "param", "message"}
                assert "private diagnostic" not in exc.response.text
                assert "x-provider-private" not in exc.response.headers
                return
            # The local mock providers prove there was no dispatch. Treat the exact
            # unknown-outcome response as no result, then issue a new validation
            # only after read-only discovery; never retry a real inference request.
            assert isinstance(detail, dict) and set(detail) == {"error"} and policy_changed_probe(
                exc.status_code, detail, exc.response.headers
            ), (exc.status_code, detail)
            assert attempt < 2, "invalid request validation did not settle"
            wait_for_snapshot()
            time.sleep(0.3)
            wait_for_snapshot()
            assert_no_dispatch()
        else:
            raise AssertionError("Expected 400 invalid_request")
    raise AssertionError("invalid request validation did not settle")


def verify(jar):
    settings = {
        "CLEVER_DB_DIALECT": "postgresql",
        "CLEVER_DB_URL": os.environ["CLEVER_TEST_POSTGRES_URL"],
        "CLEVER_DB_USER": os.environ["CLEVER_TEST_POSTGRES_USER"],
        "CLEVER_DB_PASSWORD": os.environ["CLEVER_TEST_POSTGRES_PASSWORD"],
        "CLEVER_JWT_SECRET": secrets.token_urlsafe(48),
        "CLEVER_ENCRYPTION_KEY": base64.b64encode(os.urandom(32)).decode(),
        "CLEVER_BOOTSTRAP_ADMIN_PASSWORD": secrets.token_urlsafe(32),
        "CLEVER_UPSTREAM_REQUEST_TIMEOUT_MS": "8000",
        "CLEVER_SNAPSHOT_REFRESH_INTERVAL_MS": "250",
        "CLEVER_LLM_CHAT_COMPLETE_TOOL_DELTAS": "true",
    }
    with ExitStack() as stack:
        providers = []
        for _ in range(2):
            upstream = stack.enter_context(
                TrackingProviderServer(("127.0.0.1", 0), Provider)
            )
            upstream.accepted = []
            upstream.key, upstream.hits, upstream.release = (
                secrets.token_urlsafe(32),
                [],
                threading.Event(),
            )
            threading.Thread(target=upstream.serve_forever, daemon=True).start()
            stack.callback(upstream.shutdown)
            providers.append(upstream)
        primary, backup = providers

        def replica():
            root = Path(stack.enter_context(tempfile.TemporaryDirectory()))
            return stack.enter_context(gateway(jar, root, settings))[:2]

        first, admin = replica()
        second, _ = replica()
        model_id = None

        def configure_fallback(team, allowed_model_id):
            nonlocal model_id
            model_id = allowed_model_id
            root = f"/teams/{team}/llm/"
            status, models = api(first, "GET", root + "models", bearer=admin)
            assert status == 200
            model = next(m for m in models["items"] if m["id"] == allowed_model_id)
            status, alternate = api(
                first,
                "POST",
                root + "providers",
                {
                    "name": "backup",
                    "base_url": f"http://127.0.0.1:{backup.server_port}/v1",
                    "secret": backup.key,
                },
                admin,
            )
            assert status == 201
            status, _ = api(
                first,
                "PUT",
                root + "models/" + model["id"] + "/fallbacks",
                {
                    "version": model["version"],
                    "targets": [
                        {"provider_id": alternate["id"], "provider_model": "backup-native"}
                    ],
                },
                admin,
            )
            assert status == 200

        # Publish the credential last. A replica that discovers it in the
        # repeatable-read snapshot must also see the committed fallback route.
        token = setup(
            first, admin, f"http://127.0.0.1:{primary.server_port}/v1", primary.key,
            before_token=configure_fallback,
        )
        team = token["token"]["teams"][0]
        root = f"/teams/{team}/llm/"
        # Discovery verifies the token and model without dispatching inference.
        wait_caller_snapshots((first, second), token["access_token"], ("chat",))
        assert not primary.hits and not backup.hits
        sdk = stack.enter_context(
            OpenAI(
                base_url=second + "/v1", api_key=token["access_token"], max_retries=0
            )
        )
        tools = [tool("weather"), tool("time")]

        def chat(content, **kwargs):
            return sdk.chat.completions.create(
                model="chat", messages=[{"role": "user", "content": content}], **kwargs
            )

        for bad in (
            {"tools": [tool("bad name")]},
            {"tools": [tool("time"), tool("time")]},
            {
                "tools": tools,
                "tool_choice": {"type": "function", "function": {"name": "missing"}},
            },
        ):
            expect_invalid_without_dispatch(
                lambda: chat("invalid", **bad), providers,
                lambda: wait_caller_snapshots((first, second), token["access_token"], ("chat",)),
            )
        status, _ = api(
            second,
            "POST",
            "/v1/chat/completions",
            {
                "model": "chat",
                "messages": [{"role": "tool", "content": "missing ID"}],
            },
            token["access_token"],
        )
        assert status == 400 and not primary.hits and not backup.hits

        choice = {"type": "function", "function": {"name": "weather"}}
        try:
            buffered = chat(
                "buffered", tools=tools, tool_choice=choice, parallel_tool_calls=False
            )
        except APIStatusError:
            # Keep only connection/request counts; never replay unknown outcomes.
            print("Initial tools inference failed; provider accepted/request counts:",
                  [(len(p.accepted), len(p.hits)) for p in providers], flush=True)
            raise
        item = buffered.choices[0]
        emitted = item.message.tool_calls[0]
        assert (
            buffered.model == "chat"
            and item.finish_reason == "tool_calls"
            and item.message.content is None
        )
        assert (
            buffered.usage.total_tokens == 5 and emitted.function.arguments == ARGUMENTS
        )
        assert (
            primary.hits[-1][2]["tool_choice"] == choice
            and primary.hits[-1][2]["parallel_tool_calls"] is False
        )

        follow_up = [
            {"role": "user", "content": "weather"},
            {
                "role": "assistant",
                "content": None,
                "tool_calls": [emitted.model_dump()],
            },
            {"role": "tool", "tool_call_id": emitted.id, "content": "17°C"},
        ]
        result = sdk.chat.completions.create(
            model="chat", messages=follow_up, tools=tools, tool_choice="none"
        )
        assert result.choices[0].message.content == "東京 17°C"
        assert primary.hits[-1][2]["messages"] == follow_up
        for requested in (
            {},
            {"tools": tools, "tool_choice": "none"},
            {"tools": tools},
        ):
            expect_error(
                lambda: chat("unknown-output", **requested), 502, "upstream_error"
            )
        expect_error(
            lambda: chat("bad-first", stream=True, tools=tools), 502, "upstream_error"
        )

        with chat(
            "stream",
            tools=tools,
            tool_choice="required",
            stream=True,
            stream_options={"include_usage": True},
        ) as stream:
            try:
                frame = next(stream)
                delta = frame.choices[0].delta.tool_calls[0]
                assert (
                    frame.model == "chat"
                    and delta.id == "call_0"
                    and delta.function.name == "weather"
                )
                assert delta.function.arguments == ARGUMENTS[:10]
            finally:
                primary.release.set()
            fragments, finished, usage = list(stream)
            follow, second_call = fragments.choices[0].delta.tool_calls
            assert (
                follow.index == 0
                and delta.function.arguments + follow.function.arguments == ARGUMENTS
            )
            assert second_call.index == 1 and second_call.function.name == "time"
            assert (
                finished.choices[0].finish_reason == "tool_calls"
                and usage.usage.total_tokens == 5
            )

        with chat("bad-mid", stream=True, tools=tools) as stream:
            assert next(stream).choices[0].delta.tool_calls[0].id == "call_0"
            try:
                list(stream)
            except APIError as e:
                assert e.code == "upstream_error", e.code
            else:
                raise AssertionError("Accepted malformed continuation")
        assert len(primary.hits) == 8 and not backup.hits
        assert all(
            auth and path == "/v1/chat/completions" and p["model"] == "vendor-native"
            for auth, path, p in primary.hits
        )

        query = urlencode({"model_id": model_id})
        for _ in range(100):
            status, usage = api(first, "GET", root + "usage?" + query, bearer=admin)
            assert status == 200
            if (usage["requests"], usage["attempts"], usage["usage_states"]["pending"]) == (8, 8, 0):
                break
            time.sleep(0.05)
        assert (usage["requests"], usage["attempts"], usage["first_content_events"]) == (8, 8, 4), usage
        assert usage["usage_states"] == {
            "pending": 0,
            "provider_reported": 3,
            "estimated": 0,
            "incomplete": 5,
            "unavailable": 0,
        }, usage
        # The malformed continuation leaves one validated tool-call prefix available for estimation.
        assert usage["estimated_tokens"] == {"attempts": 1, "input": 71, "output": 7, "total": 78}, usage
        assert usage["tokens"] == {"input": 77, "output": 16, "cached": None, "total": 93}, usage
        with chat(
            "whole-calls", tools=tools, stream=True, stream_options={"include_usage": True}
        ) as stream:
            frames = list(stream)
            first_call, second_call = (
                frame.choices[0].delta.tool_calls[0] for frame in frames[:2]
            )
            assert (first_call.index, first_call.id, first_call.function.name, first_call.function.arguments) == (
                0, "call_0", "weather", ARGUMENTS
            )
            assert (second_call.index, second_call.id, second_call.function.name, second_call.function.arguments) == (
                1, "call_1", "time", "{}"
            )
            assert len(frames) == 4 and all(frame.model == "chat" for frame in frames)
            assert frames[2].choices[0].finish_reason == "tool_calls"
            assert frames[3].usage.total_tokens == 5
        assert len(primary.hits) == 9 and not backup.hits
        authorized, path, body = primary.hits[-1]
        assert authorized and path == "/v1/chat/completions" and body["model"] == "vendor-native"
        for _ in range(100):
            status, updated = api(first, "GET", root + "usage?" + query, bearer=admin)
            assert status == 200
            if updated["usage_states"]["provider_reported"] == 4:
                break
            time.sleep(0.05)
        assert (updated["requests"], updated["attempts"], updated["first_content_events"]) == (9, 9, 5), updated
        assert updated["usage_states"] == {**usage["usage_states"], "provider_reported": 4}, updated
        assert updated["estimated_tokens"] == usage["estimated_tokens"], updated
        assert updated["tokens"] == {"input": 79, "output": 19, "cached": None, "total": 98}, updated
        print(
            "PASS OpenAI SDK function tools on two replicas including indexed fragments and whole calls "
            "without indices, zero replay, 20 provider-reported tokens and 78 estimated tokens"
        )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    verify(parser.parse_args().jar.resolve())

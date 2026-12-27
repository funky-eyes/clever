#!/usr/bin/env python3
"""Test two JVM installations, one PostgreSQL database and real HTTP OpenAI Responses upstreams."""

import argparse
import base64
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
import secrets
from pathlib import Path
import socket
import threading
import time

from openai import APIError, OpenAI

from smoke_llm_openai_sdk import api, expect_error, gateway, wait_caller_revoked, wait_caller_snapshots, wait_model_update

TOOL = {
    "type": "function", "name": "lookup", "strict": True,
    "parameters": {"type": "object", "properties": {"key": {"type": "string"}},
                   "required": ["key"], "additionalProperties": False},
}
ARGUMENTS = '{"key":"東京"}'
TEXT = "你好，Responses"
USAGE = {"input_tokens": 5, "output_tokens": 2, "total_tokens": 7,
         "input_tokens_details": {"cached_tokens": 1}, "output_tokens_details": {"reasoning_tokens": 0}}


class Provider(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    disable_nagle_algorithm = True

    def log_message(self, *args):
        pass

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        mode = self.server.mode
        self.server.hits.append((self.path, body, self.headers["Authorization"], self.headers["Accept"]))
        status = 429 if mode == "fallback" and self.path == "/v1/responses" else 200
        if status == 200 and body.get("stream"):
            self.stream(body, mode)
            return
        _, item, _ = self.items(body)
        response = self.response(body, "completed", [item])
        if mode == "big":
            response["padding"] = "x" * 16384
        if mode == "invalid-json":
            response["output"][0]["id"] = {"private": "private diagnostic"}
        raw = json.dumps(response if status == 200 else {"error": "private diagnostic"}).encode()
        if mode == "duplicate-json":
            raw += b"{}"
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("X-Provider-Private", "private-header")
        self.end_headers()
        try:
            if mode == "stalled-json":
                self.wfile.write(raw[:1])
                self.wfile.flush()
                time.sleep(2)
                raw = raw[1:]
            self.wfile.write(raw)
        except (BrokenPipeError, ConnectionResetError):
            pass

    @staticmethod
    def items(body):
        if body.get("tools"):
            start = {"id": "fc_1", "type": "function_call", "status": "in_progress",
                     "call_id": "call_1", "name": "lookup", "arguments": ""}
            return start, dict(start, status="completed", arguments=ARGUMENTS), None
        part = {"type": "output_text", "text": TEXT, "annotations": []}
        start = {"id": "msg_1", "type": "message", "status": "in_progress", "role": "assistant", "content": []}
        return start, dict(start, status="completed", content=[part]), part

    @staticmethod
    def response(body, status, items):
        result = {"id": "resp_1", "object": "response", "model": body["model"], "created_at": 1,
                  "status": status, "output": items, "private": "private diagnostic"}
        if status == "completed":
            result["usage"] = USAGE
        if status == "failed":
            result["error"] = {"code": "server_error", "message": "private diagnostic"}
        return result

    def stream(self, body, mode):
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True
        sequence = 0

        def event(kind, **extra):
            nonlocal sequence
            data = dict(type=kind, sequence_number=sequence, **extra)
            sequence += 1
            frame = (f"event: {kind}\r\ndata: " + json.dumps(data, ensure_ascii=False) + "\r\n\r\n").encode()
            split = frame.find("你".encode())
            if split >= 0:
                self.wfile.write(frame[:split + 1])
                self.wfile.flush()
                frame = frame[split + 1:]
            self.wfile.write(frame)
            self.wfile.flush()

        try:
            if mode == "bad-first":
                event("response.completed", response=self.response(body, "completed", []))
                return
            event("response.created", response=self.response(body, "in_progress", []))
            event("response.in_progress", response=self.response(body, "in_progress", []))
            if mode == "failed":
                event("response.failed", response=self.response(body, "failed", []))
                return
            start, item, part = self.items(body)
            event("response.output_item.added", output_index=0, item=start)
            identity = {"item_id": start["id"], "output_index": 0}
            if part is None:
                event("response.function_call_arguments.delta", delta=ARGUMENTS[:7], **identity)
                event("response.function_call_arguments.delta", delta=ARGUMENTS[7:], **identity)
                event("response.function_call_arguments.done", arguments=ARGUMENTS, name="lookup", **identity)
            else:
                identity["content_index"] = 0
                event("response.content_part.added", part=dict(part, text=""), **identity)
                event("response.output_text.delta", delta=TEXT[:3], **identity)
                if mode == "gated":
                    if not self.server.release_tail.wait(3):
                        return
                elif mode == "abort":
                    self.connection.settimeout(5)
                    if self.connection.recv(1) == b"":
                        self.server.cancelled.set()
                    return
                elif mode == "bad-late":
                    event("response.output_text.delta", delta="private diagnostic", **dict(identity, item_id="wrong"))
                    return
                event("response.output_text.delta", delta=TEXT[3:], **identity)
                event("response.output_text.done", text=TEXT, **identity)
                event("response.content_part.done", part=part, **identity)
            event("response.output_item.done", output_index=0, item=item)
            event("response.completed", response=self.response(body, "completed", [item]))
        except socket.timeout:
            return
        except (BrokenPipeError, ConnectionResetError):
            if mode == "abort":
                self.server.cancelled.set()


def exercise(installations):
    prefix = "clever-responses-" + secrets.token_hex(5)
    settings = {
        "CLEVER_DB_DIALECT": "postgresql",
        "CLEVER_LLM_ACCOUNTING_MODE": "database",
        "CLEVER_DB_URL": os.environ["CLEVER_TEST_POSTGRES_URL"],
        "CLEVER_DB_USER": os.environ["CLEVER_TEST_POSTGRES_USER"],
        "CLEVER_DB_PASSWORD": os.environ["CLEVER_TEST_POSTGRES_PASSWORD"],
        "CLEVER_JWT_SECRET": secrets.token_urlsafe(48),
        "CLEVER_ENCRYPTION_KEY": base64.b64encode(os.urandom(32)).decode(),
        "CLEVER_BOOTSTRAP_ADMIN_PASSWORD": secrets.token_urlsafe(32),
        "CLEVER_UPSTREAM_REQUEST_TIMEOUT_MS": "1250",
        "CLEVER_UPSTREAM_MAX_RESPONSE_BYTES": "8192",
    }
    if java := os.getenv("CLEVER_TEST_JAVA_LAUNCHER"):
        settings["CLEVER_JAVA"] = java
    with ExitStack() as stack:
        origin = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Provider))
        origin.hits, origin.mode = [], "ok"
        origin.release_tail, origin.cancelled = threading.Event(), threading.Event()
        threading.Thread(target=origin.serve_forever, daemon=True).start()
        stack.callback(origin.shutdown)
        first, admin, _ = stack.enter_context(gateway(None, installations[0], settings, installed=True))
        second, _, _ = stack.enter_context(gateway(None, installations[1], settings, installed=True))

        def manage(method, path, data=None, status=200, replica=first):
            value, result = api(replica, method, path, data, admin)
            assert value == status, (method, path, value, status)
            return result

        team = manage("POST", "/teams", {"name": prefix}, 201)["id"]
        other = manage("POST", "/teams", {"name": prefix + "-other"}, 201)["id"]
        llm = f"/teams/{team}/llm/"
        keys = [secrets.token_urlsafe(20), secrets.token_urlsafe(20)]
        providers = [manage("POST", llm + "providers", {
            "name": f"target-{i}", "secret": key,
            "base_url": f"http://127.0.0.1:{origin.server_port}{path}",
        }, 201)["id"] for i, (path, key) in enumerate(zip(("/v1", "/backup/v1"), keys))]

        def model(name, capability):
            return manage("POST", llm + "models", {
                "name": name, "provider_id": providers[0], "provider_model": "primary-private", "capability": capability,
            }, 201)["id"]

        primary = model("public", "responses")
        model("hidden", "responses")
        chat = model("chat", "chat")

        def token(team_id, grants):
            return manage("POST", "/tokens", {
                "name": "caller-" + secrets.token_hex(5), "team_id": team_id,
                "permissions": ["llm.invoke"], "allowed_model_ids": grants,
            }, 201)

        issued = token(team, [primary, chat])
        access = issued["access_token"]
        wait_caller_snapshots((first, second), access, ("public", "chat"))

        def sdk(replica, bearer=access):
            return stack.enter_context(OpenAI(base_url=replica + "/v1", api_key=bearer, max_retries=0))

        a, b = sdk(first), sdk(second)
        payload = {"model": "public", "input": "你好"}
        expect_error(lambda: b.responses.create(model="hidden", input="hello"), 403, "model_access_denied")
        expect_error(lambda: b.responses.create(model="chat", input="hello"), 403, "model_access_denied")
        expect_error(lambda: b.chat.completions.create(model="public", messages=[
            {"role": "user", "content": "hello"},
        ]), 403, "model_access_denied")
        foreign = token(other, [])["access_token"]
        wait_caller_snapshots((first, second), foreign)
        expect_error(lambda: sdk(second, foreign).responses.create(**payload), 403, "model_access_denied")
        expect_error(lambda: sdk(second, "invalid").responses.create(**payload), 401, "invalid_api_key")
        for extra in ({"store": True}, {"previous_response_id": "resp_1"}, {"background": True},
                      {"conversation": "conv_1"}, {"input": [
                          {"type": "function_call_output", "call_id": "orphan", "output": "x"},
                      ]}):
            assert api(first, "POST", "/v1/responses", payload | extra, access)[0] == 400
        assert not origin.hits

        text = a.responses.create(**payload)
        assert text.model == "public" and text.output_text == TEXT and text.id == "resp_1"
        assert text.usage.total_tokens == 7 and text.store is False
        tool = b.responses.create(**payload, tools=[TOOL], tool_choice={"type": "function", "name": "lookup"})
        call = tool.output[0]
        assert call.call_id == "call_1" and call.arguments == ARGUMENTS and call.name == "lookup"
        followup = a.responses.create(model="public", input=[
            {"role": "user", "content": "lookup"},
            call.model_dump(exclude_none=True),
            {"type": "function_call_output", "call_id": call.call_id, "output": "result"},
        ])
        assert followup.output_text == TEXT
        assert origin.hits[-1][1]["input"][-1]["call_id"] == call.call_id

        origin.mode = "gated"
        with b.responses.stream(**payload) as stream:
            names, pieces = [], []
            for event in stream:
                names.append(event.type)
                if event.type == "response.output_text.delta":
                    pieces.append(event.delta)
                    origin.release_tail.set()
            final = stream.get_final_response()
        assert names == [
            "response.created", "response.in_progress", "response.output_item.added",
            "response.content_part.added", "response.output_text.delta", "response.output_text.delta",
            "response.output_text.done", "response.content_part.done", "response.output_item.done",
            "response.completed",
        ], names
        assert "".join(pieces) == TEXT == final.output_text
        assert final.id == "resp_1" and final.model == "public"
        origin.mode = "ok"
        with a.responses.create(**payload, stream=True, tools=[TOOL]) as stream:
            items = list(stream)
        assert "".join(e.delta for e in items if e.type == "response.function_call_arguments.delta") == ARGUMENTS
        assert items[-1].response.output[0].call_id == "call_1" and items[-1].response.usage.total_tokens == 7
        assert all(event.sequence_number == i for i, event in enumerate(items))
        assert "private" not in items[-1].response.model_dump_json()

        def await_usage(path, count, total, attempts=None):
            for _ in range(40):
                result = manage("GET", path, replica=second)
                if (result["requests"], result["attempts"], result["tokens"]["total"]) == (
                    count, attempts if attempts is not None else count, total):
                    return result
                time.sleep(0.05)
            raise AssertionError(f"Unexpected usage: {result}")

        totals = await_usage(llm + f"usage?caller_id={issued['token']['id']}&model_id={primary}", 5, 35)
        assert totals["tokens"] == {"input": 25, "output": 10, "total": 35, "cached": 5}
        for path, fields, authorization, accept in origin.hits:
            assert path == "/v1/responses" and fields["store"] is False and fields["model"] == "primary-private"
            assert authorization == "Bearer " + keys[0]
            assert accept == ("text/event-stream" if fields.get("stream") else "application/json")

        for mode, status, code in (
            ("invalid-json", 502, "upstream_error"), ("duplicate-json", 502, "upstream_error"),
            ("big", 502, "upstream_response_too_large"), ("stalled-json", 504, "upstream_timeout"),
        ):
            origin.mode = mode
            expect_error(lambda: a.responses.create(**payload), status, code)
        manage("PUT", llm + f"models/{primary}/fallbacks", {
            "version": 0, "targets": [{"provider_id": providers[1], "provider_model": "fallback-private"}],
        })
        wait_model_update(manage, (first, second), team, primary, "public")
        origin.mode = "fallback"
        with b.responses.create(**payload, stream=True) as stream:
            assert list(stream)[-1].response.model == "public"
        assert [hit[0] for hit in origin.hits[-2:]] == ["/v1/responses", "/backup/v1/responses"]
        assert origin.hits[-1][1]["model"] == "fallback-private" and origin.hits[-1][2] == "Bearer " + keys[1]
        await_usage(llm + f"usage?provider_id={providers[1]}", 1, 7)

        origin.mode = "bad-first"
        hits = len(origin.hits)
        expect_error(lambda: a.responses.create(**payload, stream=True), 502, "upstream_error")
        assert len(origin.hits) == hits + 1
        origin.mode = "bad-late"
        hits = len(origin.hits)
        try:
            with a.responses.create(**payload, stream=True) as stream:
                assert next(iter(stream)).type == "response.created"
                terminal = list(stream)[-1]
                assert terminal.type == "error" and terminal.code == "upstream_error"
                assert "private diagnostic" not in terminal.message
        except APIError as exc:
            assert "private diagnostic" not in str(exc)
        assert len(origin.hits) == hits + 1

        origin.mode = "failed"
        with b.responses.create(**payload, stream=True) as stream:
            failed = list(stream)[-1]
        assert failed.type == "response.failed" and failed.response.error.code == "server_error"
        assert failed.response.error.message != "private diagnostic"

        origin.mode = "abort"
        hits = len(origin.hits)
        started = time.monotonic()
        with b.responses.create(**payload, stream=True) as stream:
            for event in stream:
                if event.type == "response.output_text.delta":
                    break
        assert origin.cancelled.wait(max(0, 1.0 - (time.monotonic() - started)))
        assert len(origin.hits) == hits + 1
        origin.mode = "ok"
        manage("PUT", llm + f"quotas/models/{primary}", {"version": 0, "daily_tokens": 7})
        wait_model_update(manage, (first, second), team, primary, "public")
        assert a.responses.create(**payload).usage.total_tokens == 7
        hits = len(origin.hits)
        expect_error(lambda: b.responses.create(**payload), 429, "quota_exceeded")
        assert len(origin.hits) == hits
        manage("DELETE", "/tokens/" + issued["token"]["id"], status=204)
        wait_caller_revoked(second, access)
        expect_error(lambda: b.responses.create(**payload), 401, "invalid_api_key")
        assert len(origin.hits) == hits
        print("PASS dual-replica Responses SDK JSON/SSE, tool replay and arguments, cancellation, "
              "commitment-aware fallback, isolation, bounds, shared quota, revocation and durable usage")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("first", type=Path)
    parser.add_argument("second", type=Path)
    args = parser.parse_args()
    exercise([args.first.resolve(), args.second.resolve()])

"""Verify Chat Completions reasoning through the OpenAI SDK and real HTTP."""

import argparse
import json
from pathlib import Path
import secrets
import tempfile
import threading
import time
from urllib.request import Request, urlopen

from openai import OpenAI

from smoke_llm_openai_sdk import Provider, ThreadingHTTPServer, api, expect_error, gateway, wait_caller_snapshots


MARKER = "fixture-reasoning-a76e"
REASONING = MARKER + "-先 "
OPAQUE = "fixture-opaque-f53c"
TOOL = {"type": "function", "function": {"name": "lookup", "parameters": {"type": "object"}}}
CALL = {"id": "call-1", "type": "function", "function": {"name": "lookup", "arguments": '{"city":"東京"}'}}
USAGE = {
    "prompt_tokens": 5, "completion_tokens": 7, "total_tokens": 12,
    "completion_tokens_details": {"reasoning_tokens": 3, "audio_tokens": 1},
}


class ReasoningProvider(Provider):
    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.server.calls.append((self.path, body))
        if self.path.startswith("/limited/"):
            self.send_response(429)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return

        last = body["messages"][-1]
        only_reasoning = last.get("content") == "reason-only"
        calls = body.get("tools") and last["role"] != "tool"
        finish = "length" if only_reasoning else "tool_calls" if calls else "stop"
        reply = {"id": "reasoning-smoke", "created": 1, "model": "private-model"}
        first = {
            "role": "assistant", "reasoning_content": REASONING, "reasoning": "lower-priority",
            "reasoning_details": [{"encrypted_content": OPAQUE}],
        }
        if body.get("stream"):
            assert body["stream_options"]["include_usage"] is True
            reply["object"] = "chat.completion.chunk"
            deltas = [first, {"reasoning_content": "", "reasoning": "順 "}]
            if not only_reasoning:
                deltas.append({"reasoning": [OPAQUE], "reasoning_text": "序", "content": "答え"})
            if calls:
                deltas.append({"tool_calls": [dict(CALL, index=0)]})
            chunks = [
                dict(reply, choices=[{"index": 0, "finish_reason": None, "delta": delta}])
                for delta in deltas
            ]
            chunks.append(dict(reply, choices=[{"index": 0, "finish_reason": finish, "delta": {}}]))
            chunks.append(dict(reply, choices=[], usage=USAGE))
            raw = b"".join(b"data: " + json.dumps(chunk).encode() + b"\n\n" for chunk in chunks)
            raw += b"data: [DONE]\n\n"
            content_type = "text/event-stream"
        else:
            first["content"] = None if only_reasoning or calls else "答え"
            if calls:
                first["tool_calls"] = [CALL]
            reply["object"] = "chat.completion"
            reply["choices"] = [{"index": 0, "finish_reason": finish, "message": first}]
            reply["usage"] = USAGE
            raw = json.dumps(reply).encode()
            content_type = "application/json"

        self.send_response(200)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)


def verify(upstream, base, admin):
    def manage(method, path, body=None, status=200):
        actual, result = api(base, method, path, body, admin)
        assert actual == status, (method, path, actual, status)
        return result

    team = manage("POST", "/teams", {"name": "Reasoning smoke"}, 201)["id"]
    root = f"/teams/{team}/llm/"
    providers = {}
    for name, adapter in (("ready", "openai"), ("limited", "openai"), ("native", "anthropic")):
        providers[name] = manage("POST", root + "providers", {
            "name": name, "adapter": adapter, "secret": secrets.token_urlsafe(24),
            "base_url": f"http://127.0.0.1:{upstream.server_port}/{name}/v1",
        }, 201)["id"]

    def model(name, primary, *fallbacks):
        model_id = manage("POST", root + "models", {
            "name": name, "provider_id": providers[primary], "provider_model": name + "-upstream",
        }, 201)["id"]
        if fallbacks:
            manage("PUT", root + f"models/{model_id}/fallbacks", {
                "version": 0,
                "targets": [
                    {"provider_id": providers[target], "provider_model": target + "-upstream"}
                    for target in fallbacks
                ],
            })
        return model_id

    primary = model("plain", "ready")
    routed = model("routed", "limited", "native", "ready")
    native = model("native-only", "native")
    reason_only = model("reason-only", "ready")
    model("hidden", "ready")
    token = manage("POST", "/tokens", {
        "name": "reasoning-client", "team_id": team, "permissions": ["llm.invoke"],
        "allowed_model_ids": [primary, routed, native, reason_only],
    }, 201)["access_token"]
    wait_caller_snapshots((base,), token, ("plain", "routed", "native-only", "reason-only"))

    user = {"role": "user", "content": "Read the city name."}
    with OpenAI(base_url=base + "/v1", api_key=token, max_retries=0) as client:
        def chat(alias="plain", messages=None, **options):
            return client.chat.completions.create(model=alias, messages=messages or [user], **options)

        for extra, param in (
            ({"reasoning_effort": 2}, "reasoning_effort"),
            ({"reasoning_effort": "unbounded"}, "reasoning_effort"),
            ({"messages": [dict(user, reasoning_content=REASONING)]}, "messages"),
            ({"messages": [{"role": "assistant", "content": "x", "reasoning_content": [OPAQUE]}]}, "messages"),
        ):
            status, error = api(base, "POST", "/v1/chat/completions",
                                dict({"model": "plain", "messages": [user]}, **extra), token)
            assert status == 400 and error["error"]["param"] == param
        expect_error(lambda: chat("native-only", reasoning_effort="high"), 400, "invalid_request")
        expect_error(lambda: chat("hidden", reasoning_effort="high"), 403, "model_access_denied")
        assert not upstream.calls
        assert manage("GET", root + "usage")["attempts"] == 0

        reply = chat(reasoning_effort="high", tools=[TOOL])
        message = reply.choices[0].message.model_dump(exclude_none=True)
        assert reply.model == "plain" and reply.choices[0].finish_reason == "tool_calls"
        assert message["reasoning_content"] == REASONING and message["tool_calls"] == [CALL]
        assert "content" not in message and "reasoning_details" not in message and "reasoning" not in message
        assert reply.usage.total_tokens == 12 and reply.usage.completion_tokens_details.reasoning_tokens == 3
        assert upstream.calls[-1][1]["reasoning_effort"] == "high"

        history = [user, message, {"role": "tool", "tool_call_id": "call-1", "content": "東京"}]
        followup = chat(messages=history, tools=[TOOL], reasoning_effort=None)
        assert followup.choices[0].message.content == "答え"
        sent = upstream.calls[-1][1]
        assert sent["messages"] == history and "reasoning_effort" not in sent
        before = len(upstream.calls)
        expect_error(lambda: chat("native-only", messages=history, tools=[TOOL]), 400, "invalid_request")
        assert len(upstream.calls) == before

        with chat("routed", reasoning_effort="medium", tools=[TOOL], stream=True,
                  stream_options={"include_usage": True}) as stream:
            chunks = list(stream)
        assert all(chunk.model == "routed" for chunk in chunks)
        deltas = [chunk.choices[0].delta.model_dump(exclude_none=True) for chunk in chunks[:-1]]
        assert [delta.get("reasoning_content") for delta in deltas] == [REASONING, "順 ", "序", None, None]
        assert [delta.get("content") for delta in deltas] == [None, None, "答え", None, None]
        assert deltas[3]["tool_calls"] == [dict(CALL, index=0)]
        assert chunks[-2].choices[0].finish_reason == "tool_calls"
        assert chunks[-1].usage.completion_tokens_details.reasoning_tokens == 3
        assert OPAQUE not in "".join(chunk.model_dump_json() for chunk in chunks)
        assert [path for path, _ in upstream.calls[before:]] == [
            "/limited/v1/chat/completions", "/ready/v1/chat/completions",
        ]

        prompt = [{"role": "user", "content": "reason-only"}]
        reply = chat("reason-only", messages=prompt, reasoning_effort="low")
        assert reply.choices[0].finish_reason == "length"
        assert reply.choices[0].message.content is None
        assert reply.choices[0].message.model_extra["reasoning_content"] == REASONING
        with chat("reason-only", messages=prompt, stream=True) as stream:
            assert list(stream)[-1].choices[0].finish_reason == "length"
        until = time.monotonic() + 3
        while True:
            usage = manage("GET", root + f"usage?model_id={reason_only}")
            if usage["attempts"] == 2 and usage["usage_states"]["pending"] == 0:
                break
            assert time.monotonic() < until, usage
            time.sleep(0.05)
        assert usage["first_content_events"] == 0 and usage["tokens"]["total"] == 24

    scrape = Request(base + "/metrics", headers={"Authorization": "Bearer " + admin})
    with urlopen(scrape, timeout=5) as response:
        metrics = response.read().decode()
    assert "clever_llm" in metrics and MARKER not in metrics and OPAQUE not in metrics


def run(jar, settings=None):
    config = {"CLEVER_UPSTREAM_REQUEST_TIMEOUT_MS": "5000"}
    config.update(settings or {})
    with ThreadingHTTPServer(("127.0.0.1", 0), ReasoningProvider) as upstream, tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        upstream.calls = []
        worker = threading.Thread(target=upstream.serve_forever, daemon=True)
        worker.start()
        try:
            with gateway(jar, root, config) as (base, admin, _):
                verify(upstream, base, admin)
            logs = (root / "server.log").read_text()
            assert MARKER not in logs and OPAQUE not in logs
        finally:
            upstream.shutdown()
            worker.join()
    print("PASS OpenAI SDK reasoning JSON, SSE, tool replay, compatible failover and telemetry")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    run(parser.parse_args().jar.resolve(strict=True))

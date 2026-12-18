#!/usr/bin/env python3
"""OpenAI SDK hitting a local simulated Anthropic endpoint."""
import argparse
import json
import secrets
import tempfile
import threading
from contextlib import ExitStack
from http.server import ThreadingHTTPServer
from pathlib import Path
from openai import BadRequestError, OpenAI
from smoke_llm_anthropic import ARGUMENT, Provider, TOOL
from smoke_llm_openai_sdk import api, gateway, wait_caller_snapshots

HISTORY = {"city": "Paris"}


class FixtureProvider(Provider):
    protocol_version = "HTTP/1.0"


def check_legacy(tag, r):
    assert r.choices[0].finish_reason == "function_call", tag
    message = r.choices[0].message
    assert not message.tool_calls, tag
    assert message.function_call.name == "lookup", tag
    assert json.loads(message.function_call.arguments) == ARGUMENT, tag
    assert r.usage.total_tokens == 14, tag


def check_wire(tag, body):
    assert body["tool_choice"]["type"] == "auto", tag
    assert body["tool_choice"]["disable_parallel_tool_use"] is True, tag
    assert any(t["name"] == "lookup" for t in body["tools"]), tag
    assert "functions" not in body and "function_call" not in body, tag
    blocks = [b for m in body["messages"] if isinstance(m["content"], list) for b in m["content"]]
    uses = [b for b in blocks if b["type"] == "tool_use"]
    results = [b for b in blocks if b["type"] == "tool_result"]
    assert len(uses) == 1 and uses[0]["name"] == "lookup" and uses[0]["input"] == HISTORY and uses[0]["id"], tag
    assert len(results) == 1 and results[0]["tool_use_id"] == uses[0]["id"], tag


def check_dispatch(tag, server, before):
    assert len(server.hits) == before + 1, (tag, "hits", len(server.hits), before)
    path, body, headers = server.hits[-1]
    assert path == "/v1/messages", (tag, path)
    check_wire(tag, body)


def run(jar):
    assert jar.is_file(), jar
    with ExitStack() as stack:
        server = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), FixtureProvider))
        server.mode = "ok"
        server.hits = []
        threading.Thread(target=server.serve_forever, daemon=True).start()
        stack.callback(server.shutdown)
        tmp = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        base, admin, _ = stack.enter_context(gateway(jar.resolve(), tmp, {}))
        endpoint = f"http://127.0.0.1:{server.server_port}"

        def post(path, data, expect=200):
            status, res = api(base, "POST", path, data, admin)
            assert status == expect, (path, status)
            return res

        team = post("/teams", {"name": secrets.token_hex(8)}, 201)["id"]
        root = f"/teams/{team}/llm/"
        secret = secrets.token_urlsafe(24)
        pid = post(root + "providers", dict(name="native", adapter="anthropic",
                  base_url=endpoint + "/v1", secret=secret), 201)["id"]
        mid = post(root + "models", dict(name="chat", provider_id=pid,
                  provider_model="claude-3"), 201)["id"]
        tok = post("/tokens", dict(name=secrets.token_hex(8), team_id=team,
                  permissions=["llm.invoke"], allowed_model_ids=[mid]), 201)["access_token"]
        wait_caller_snapshots((base,), tok, ("chat",))
        client = stack.enter_context(OpenAI(base_url=base + "/v1", api_key=tok, max_retries=0))

        user = {"role": "user", "content": "東京の天気は？"}
        call = {"role": "assistant", "content": None,
                "function_call": {"name": "lookup",
                                  "arguments": json.dumps(HISTORY, ensure_ascii=False)}}
        func = {"role": "function", "name": "lookup", "content": '{"temp":22}'}
        legacy = dict(model="chat", messages=[user, call, func],
                      functions=[TOOL["function"]], function_call="auto")

        # 1) malformed legacy history (name mismatch) -> 400, zero dispatch
        bad = dict(legacy, messages=[user, call,
                   {"role": "function", "name": "other", "content": "{}"}])
        before = len(server.hits)
        try:
            client.chat.completions.create(**bad)
            raise AssertionError("malformed legacy history accepted")
        except BadRequestError as e:
            assert e.status_code == 400, e.status_code
        assert len(server.hits) == before, "malformed legacy dispatched upstream"
        print("ok: malformed legacy history -> 400, zero dispatch")

        # 2) valid modern control: tools=[TOOL], tool_calls, usage 14
        before = len(server.hits)
        r = client.chat.completions.create(model="chat", messages=[user], tools=[TOOL],
                                           tool_choice="auto")
        c = r.choices[0]
        assert c.finish_reason == "tool_calls", c.finish_reason
        assert c.message.tool_calls and c.message.tool_calls[0].function.name == "lookup", c
        assert json.loads(c.message.tool_calls[0].function.arguments) == ARGUMENT, c
        assert r.usage.total_tokens == 14, r.usage
        assert len(server.hits) == before + 1
        print("ok: modern tools control -> tool_calls lookup, usage=14")

        # 3) valid legacy buffered
        before = len(server.hits)
        r = client.chat.completions.create(**legacy)
        check_legacy("buffered", r)
        check_dispatch("buffered", server, before)
        print("ok: buffered legacy -> function_call, paired tool_use/tool_result")

        # 4) valid legacy streaming with include_usage
        before = len(server.hits)
        name = args = finish = usage = None
        saw_tool_calls = False
        with client.chat.completions.create(
                **legacy, stream=True,
                stream_options={"include_usage": True}) as stream:
            for chunk in stream:
                if chunk.usage:
                    usage = chunk.usage
                if not chunk.choices:
                    continue
                choice = chunk.choices[0]
                if choice.finish_reason:
                    finish = choice.finish_reason
                delta = choice.delta
                if getattr(delta, "function_call", None):
                    if delta.function_call.name:
                        name = delta.function_call.name
                    if delta.function_call.arguments:
                        args = (args or "") + delta.function_call.arguments
                if getattr(delta, "tool_calls", None):
                    saw_tool_calls = True
        assert finish == "function_call", finish
        assert not saw_tool_calls, "stream leaked tool_calls for legacy call"
        assert name == "lookup", name
        assert json.loads(args) == ARGUMENT, args
        assert usage and (usage.prompt_tokens, usage.completion_tokens,
                          usage.total_tokens) == (11, 3, 14), usage
        check_dispatch("stream", server, before)
        print("ok: streamed legacy -> function_call, paired, usage=14")

        print("SUCCESS: legacy functions/function_call translated to Anthropic /v1/messages")
        return 0


def main():
    parser = argparse.ArgumentParser(description="Clever #455 legacy function_call acceptance")
    parser.add_argument("jar", type=Path, help="Path to the Clever JVM shaded jar")
    args = parser.parse_args()
    raise SystemExit(run(args.jar.resolve()))


if __name__ == "__main__":
    main()

"""Exercise Chat response formats with the OpenAI SDK and loopback HTTP targets."""

import argparse
from decimal import Decimal
import json
from pathlib import Path
import secrets
import tempfile
import threading

from openai import OpenAI
from pydantic import BaseModel

from smoke_llm_openai_sdk import Provider, ThreadingHTTPServer, api, expect_error, gateway, wait_caller_snapshots


class CityAnswer(BaseModel):
    city: str


class StructuredProvider(Provider):
    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])), parse_float=Decimal)
        self.server.calls.append((self.path, body))
        if self.path.startswith("/limited/"):
            self.send_response(429)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return

        structured = body.get("response_format", {}).get("type") in {"json_object", "json_schema"}
        content = '{"city":"東京"}' if structured else "東京"
        reply = {"id": "structured", "created": 1, "model": "private-model"}
        choice = {"index": 0, "finish_reason": "stop"}
        usage = {"prompt_tokens": 2, "completion_tokens": 3, "total_tokens": 5}
        if body.get("stream"):
            assert body["stream_options"]["include_usage"] is True
            reply["object"] = "chat.completion.chunk"
            events = [
                [{"index": 0, "delta": {"role": "assistant", "content": content[:5]}, "finish_reason": None}],
                [{"index": 0, "delta": {"content": content[5:]}, "finish_reason": None}],
                [dict(choice, delta={})],
            ]
            raw = b"".join(
                b"data: " + json.dumps(dict(reply, choices=choices)).encode() + b"\n\n"
                for choices in events
            )
            raw += b"data: " + json.dumps(dict(reply, choices=[], usage=usage)).encode() + b"\n\ndata: [DONE]\n\n"
            content_type = "text/event-stream"
        else:
            reply.update(
                object="chat.completion",
                choices=[dict(choice, message={"role": "assistant", "content": content})],
                usage=usage,
            )
            raw = json.dumps(reply).encode()
            content_type = "application/json"
        self.send_response(200)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)


def verify(upstream, base, admin):
    def manage(method, path, body=None, status=200):
        observed, result = api(base, method, path, body, admin)
        assert observed == status, (method, path, observed, status)
        return result

    providers = {
        name: manage("POST", "/llm/providers", {
            "name": name, "adapter": adapter, "secret": secrets.token_urlsafe(24),
            "base_url": f"http://127.0.0.1:{upstream.server_port}/{name}/v1",
        }, 201)["id"]
        for name, adapter in [("ready", "openai"), ("limited", "openai"), ("native", "anthropic")]
    }
    team = manage("POST", "/teams", {"name": "Structured output smoke"}, 201)["id"]

    def model(name, primary, *fallbacks, grant=True):
        model_id = manage("POST", "/llm/models", {
            "name": name, "provider_id": providers[primary], "provider_model": primary + "-model",
        }, 201)["id"]
        if fallbacks:
            manage("PUT", f"/llm/models/{model_id}/fallbacks", {
                "version": 0,
                "targets": [
                    {"provider_id": providers[target], "provider_model": target + "-model"}
                    for target in fallbacks
                ],
            })
        if grant:
            manage("PUT", f"/llm/models/{model_id}/teams/{team}", {}, 204)

    model("plain", "ready")
    model("routed", "limited", "native", "ready")
    model("native-first", "native", "ready")
    model("limited-only", "limited", "native")
    model("native-only", "native")
    model("hidden", "native", grant=False)
    aliases = manage("GET", f"/teams/{team}/llm/models")["items"]
    token = manage("POST", "/tokens", {
        "name": "structured-client", "team_id": team, "permissions": ["llm.invoke"],
        "allowed_model_ids": [alias["id"] for alias in aliases],
    }, 201)["access_token"]
    wait_caller_snapshots((base,), token, ("plain", "routed", "native-first", "limited-only", "native-only"))

    schema = {
        "type": "json_schema",
        "json_schema": {
            "name": "city-answer_1", "description": "Find the capital city.", "strict": True,
            "schema": {
                "type": "object", "properties": {"city": {"$ref": "#/$defs/city"}},
                "$defs": {"city": {"type": "string"}},
                "required": ["city"], "additionalProperties": False,
            },
        },
    }
    json_mode = {"type": "json_object"}
    with OpenAI(base_url=base + "/v1", api_key=token, max_retries=0) as client:
        def chat(alias, **options):
            return client.chat.completions.create(
                model=alias, messages=[{"role": "user", "content": "Return the city in JSON."}], **options
            )

        raw_calls = len(upstream.calls)
        for invalid in (None, "json_object", {"type": "unknown"}, {"type": "text", "json_schema": {}},
                        {"type": "json_object", "strict": True}, {"type": "json_schema"},
                        {"type": "json_schema", "json_schema": {"name": "a b", "schema": {}}},
                        {"type": "json_schema", "json_schema": {"name": "x", "schema": []}},
                        {"type": "json_schema", "json_schema": {"name": "x", "schema": {}, "strict": "true"}},
                        {"type": "json_schema", "json_schema": {"name": "x", "schema": {}, "description": "界" * 23000}}):
            status, error = api(base, "POST", "/v1/chat/completions", {
                "model": "plain", "messages": [{"role": "user", "content": "JSON"}], "response_format": invalid,
            }, token)
            assert status == 400 and error["error"]["param"] == "response_format", (status, error)
        expect_error(lambda: chat("native-only", response_format=json_mode), 400, "invalid_request")
        expect_error(lambda: chat("hidden", response_format=json_mode), 403, "model_access_denied")
        for top_p in ("1.0000000000000000000000001", "-1e-400"):
            payload = '{"model":"plain","messages":[{"role":"user","content":"JSON"}],"top_p":' + top_p + '}'
            status, error = api(base, "POST", "/v1/chat/completions", payload.encode(), token)
            assert status == 400 and error["error"]["param"] == "top_p"
        assert len(upstream.calls) == raw_calls
        assert manage("GET", f"/teams/{team}/llm/usage")["attempts"] == 0

        for fmt in ({"type": "text"}, json_mode, schema):
            reply = chat("plain", response_format=fmt)
            assert reply.model == "plain" and reply.usage.total_tokens == 5
            content = reply.choices[0].message.content
            if fmt["type"] == "text":
                assert content == "東京"
            else:
                assert json.loads(content) == {"city": "東京"}
            path, body = upstream.calls[-1]
            assert path == "/ready/v1/chat/completions" and body["response_format"] == fmt

        minimum = "0.123456789123456789123456789"
        payload = {
            "model": "plain", "messages": [{"role": "user", "content": "JSON"}], "response_format": schema,
        }
        payload = json.dumps(payload).replace(
            '"additionalProperties": false', f'"additionalProperties": false, "minimum": {minimum}'
        )
        status, _ = api(base, "POST", "/v1/chat/completions", payload.encode(), token)
        assert status == 200
        assert upstream.calls[-1][1]["response_format"]["json_schema"]["schema"]["minimum"] == Decimal(minimum)

        reply = client.chat.completions.parse(
            model="plain", messages=[{"role": "user", "content": "Return the city in JSON."}],
            response_format=CityAnswer,
        )
        assert reply.choices[0].message.parsed == CityAnswer(city="東京")
        assert upstream.calls[-1][1]["response_format"]["json_schema"]["name"] == "CityAnswer"

        for fmt in (json_mode, schema):
            before = len(upstream.calls)
            with chat("routed", response_format=fmt, stream=True, stream_options={"include_usage": True}) as result:
                chunks = list(result)
            assert all(chunk.model == "routed" for chunk in chunks)
            assert chunks[-2].choices[0].finish_reason == "stop" and chunks[-1].usage.total_tokens == 5
            content = "".join(choice.delta.content or "" for chunk in chunks for choice in chunk.choices)
            assert json.loads(content) == {"city": "東京"}
            calls = upstream.calls[before:]
            assert [path for path, _ in calls] == ["/limited/v1/chat/completions", "/ready/v1/chat/completions"]
            assert all(body["response_format"] == fmt for _, body in calls)

        before = len(upstream.calls)
        reply = chat("native-first", response_format=schema)
        assert reply.model == "native-first"
        expect_error(lambda: chat("limited-only", response_format=schema), 429, "upstream_rate_limit")
        assert [path for path, _ in upstream.calls[before:]] == [
            "/ready/v1/chat/completions", "/limited/v1/chat/completions",
        ]


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    jar = parser.parse_args().jar.resolve(strict=True)
    with ThreadingHTTPServer(("127.0.0.1", 0), StructuredProvider) as upstream, tempfile.TemporaryDirectory() as root:
        upstream.calls = []
        worker = threading.Thread(target=upstream.serve_forever, daemon=True)
        worker.start()
        try:
            with gateway(jar, Path(root), {"CLEVER_UPSTREAM_REQUEST_TIMEOUT_MS": "5000"}) as (base, admin, _):
                verify(upstream, base, admin)
        finally:
            upstream.shutdown()
            worker.join()
    print("OpenAI SDK structured output passed for JSON, SSE, validation, grants and compatible failover.")

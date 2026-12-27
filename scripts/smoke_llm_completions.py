"""Exercise legacy text completions with the OpenAI SDK and a loopback provider."""

import argparse
import json
from pathlib import Path
import tempfile
import threading
import time
from urllib.request import Request, urlopen

from openai import OpenAI

from smoke_llm_openai_sdk import Provider, ThreadingHTTPServer, api, expect_error, gateway, wait_caller_snapshots


USAGE = {"prompt_tokens": 3, "completion_tokens": 4, "total_tokens": 7}


def choice(position, text, finish=None):
    return {"index": position, "text": text, "finish_reason": finish, "logprobs": None}


class CompletionProvider(Provider):
    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.server.calls.append((self.path, self.headers.get("Authorization"), body))
        if self.path == "/limited/v1/completions":
            self.reply(429, "application/json", b"{}")
            return
        count = body.get("n", 1)
        mode = body["prompt"]
        envelope = {
            "id": "cmpl-legacy", "object": "text_completion", "model": "private-model", "created": 1,
            "provider_internal": "private diagnostic",
        }

        def event(choices, **extra):
            data = dict(envelope, choices=choices, **extra)
            return b"data: " + json.dumps(data, ensure_ascii=False).encode() + b"\r\n\r\n"

        if body.get("stream"):
            self.close_connection = True
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Connection", "close")
            self.end_headers()
            first = event([choice(count if mode == "bad-first" else count - 1, "東京")])
            split = first.index("東".encode()) + 1
            self.wfile.write(first[:split])
            self.wfile.flush()
            self.wfile.write(first[split:])
            self.wfile.flush()
            if mode == "bad-first":
                return
            if mode == "gated" and not self.server.release_tail.wait(6):
                return
            if mode == "early-done":
                self.wfile.write(b"data: [DONE]\n\n")
                return
            self.wfile.write(event([choice(i, str(i), "stop") for i in range(count)]))
            self.wfile.write(event([], usage=USAGE))
            self.wfile.write(b"data: [DONE]\n\n")
            return

        indices = [0, 0] if mode == "duplicate" else reversed(range(count))
        reply = dict(envelope, choices=[choice(i, f"答案 {i}", "stop") for i in indices], usage=USAGE)
        self.reply(200, "application/json", json.dumps(reply).encode())

    def reply(self, status, content_type, raw):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)


def verify(upstream, base, admin):
    def manage(method, path, body=None, expected=200):
        status, result = api(base, method, path, body, admin)
        assert status == expected, (path, status, expected, result)
        return result

    team = manage("POST", "/teams", {"name": "Text completion smoke"}, 201)["id"]
    root = f"/teams/{team}/llm/"
    providers = {}
    keys = {"ready": "ready-provider-key", "limited": "limited-provider-key", "anthropic": "native-provider-key"}
    for name, key in keys.items():
        providers[name] = manage("POST", root + "providers", {
            "name": name, "adapter": "anthropic" if name == "anthropic" else "openai", "secret": key,
            "base_url": f"http://127.0.0.1:{upstream.server_port}/{name}/v1",
        }, 201)["id"]

    def model(name, provider, capability="completions", status=201):
        return manage("POST", root + "models", {
            "name": name, "provider_id": providers[provider], "provider_model": "private-model",
            "capability": capability,
        }, status)

    plain = model("text", "ready")
    routed = model("routed", "limited")
    stream_routed = model("stream-routed", "ready")
    chat = model("chat", "ready", "chat")
    model("hidden", "ready")
    model("incompatible", "anthropic", status=400)
    fallback_path = root + f"models/{routed['id']}/fallbacks"
    manage("PUT", fallback_path, {"version": 0, "targets": [
        {"provider_id": providers["anthropic"], "provider_model": "private-model"},
    ]}, 400)
    manage("PUT", fallback_path, {"version": 0, "targets": [
        {"provider_id": providers["ready"], "provider_model": "private-model"},
    ]})
    manage("PUT", root + f"models/{stream_routed['id']}/fallbacks", {"version": 0, "targets": [
        {"provider_id": providers["limited"], "provider_model": "private-model"},
    ]})
    token = manage("POST", "/tokens", {
        "name": "completions", "team_id": team, "permissions": ["llm.invoke"],
        "allowed_model_ids": [plain["id"], routed["id"], stream_routed["id"], chat["id"]],
    }, 201)["access_token"]
    wait_caller_snapshots((base,), token, ("text", "routed", "stream-routed", "chat"))

    with OpenAI(base_url=base + "/v1", api_key=token, max_retries=0) as client:
        def complete(prompt="write a sentence", model="text", **options):
            return client.completions.create(model=model, prompt=prompt, **options)

        expect_error(lambda: complete(model="hidden"), 403, "model_access_denied")
        expect_error(lambda: complete(model="chat"), 403, "model_access_denied")
        expect_error(lambda: complete(n=5), 400, "invalid_request")
        expect_error(lambda: complete(prompt=["first", "second"]), 400, "invalid_request")
        expect_error(lambda: complete(prompt="x" * (1024 * 1024)), 413, "request_too_large")
        status, error = api(base, "POST", "/v1/completions",
                            b'{"model":"text","prompt":"one","top_p":1.000000000000000000000001}', token)
        assert status == 400 and error["error"]["param"] == "top_p"
        assert not upstream.calls

        reply = complete(n=2, temperature=0, stop=["\n"])
        assert reply.model == "text" and reply.object == "text_completion"
        assert [(item.index, item.text) for item in reply.choices] == [(0, "答案 0"), (1, "答案 1")]
        assert reply.usage.total_tokens == 7
        assert "provider_internal" not in reply.model_extra
        assert upstream.calls[-1] == ("/ready/v1/completions", "Bearer " + keys["ready"], {
            "model": "private-model", "prompt": "write a sentence", "n": 2, "temperature": 0, "stop": ["\n"],
        })

        reply = complete(prompt=[1, 2, 3], model="routed", max_tokens=4)
        assert reply.model == "routed" and reply.choices[0].finish_reason == "stop"
        assert [entry[0] for entry in upstream.calls[-2:]] == ["/limited/v1/completions", "/ready/v1/completions"]
        assert upstream.calls[-1][2]["prompt"] == [1, 2, 3]

        with complete(prompt="gated", n=2, stream=True, stream_options={"include_usage": True}) as stream:
            try:
                first = next(stream)
                assert first.model == "text" and first.choices[0].index == 1 and first.choices[0].text == "東京"
            finally:
                upstream.release_tail.set()
            finish, usage = list(stream)
            assert [item.index for item in finish.choices] == [0, 1]
            assert all(item.finish_reason == "stop" for item in finish.choices)
            assert not usage.choices and usage.usage.total_tokens == 7

        with complete(stream=True) as stream:
            assert all(event.usage is None for event in stream)
        assert "stream_options" not in upstream.calls[-1][2]

        expect_error(lambda: complete(prompt="duplicate", n=2), 502, "upstream_error")
        expect_error(lambda: complete(prompt="bad-first", stream=True), 502, "upstream_error")

    partial = Request(base + "/v1/completions", json.dumps({
        "model": "stream-routed", "prompt": "early-done", "stream": True,
    }).encode(), headers={"Content-Type": "application/json", "Authorization": "Bearer " + token})
    calls = len(upstream.calls)
    with urlopen(partial, timeout=5) as response:
        data = response.read()
        assert response.status == 200 and response.headers.get_content_type() == "text/event-stream"
        assert b'"object":"text_completion"' in data and b'"code":"upstream_error"' in data
        assert b"[DONE]" not in data
        assert [entry[0] for entry in upstream.calls[calls:]] == ["/ready/v1/completions"]

    for _ in range(40):
        usage = manage("GET", root + "usage")
        if usage["attempts"] == 8 and usage["usage_states"]["pending"] == 0:
            break
        time.sleep(0.05)
    assert usage["attempts"] == 8 and usage["tokens"]["total"] == 28, usage


def run(jar, settings=None):
    settings = {"CLEVER_UPSTREAM_REQUEST_TIMEOUT_MS": "5000", **(settings or {})}
    with ThreadingHTTPServer(("127.0.0.1", 0), CompletionProvider) as upstream, tempfile.TemporaryDirectory() as tmp:
        upstream.calls = []
        upstream.release_tail = threading.Event()
        worker = threading.Thread(target=upstream.serve_forever, daemon=True)
        worker.start()
        try:
            with gateway(jar, Path(tmp), settings) as (base, admin, _):
                verify(upstream, base, admin)
        finally:
            upstream.release_tail.set()
            upstream.shutdown()
            worker.join()
    print("PASS OpenAI SDK text completions, alias grants, usage, fallback and SSE commitment")


if __name__ == "__main__":
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument("jar", type=Path)
    run(args.parse_args().jar.resolve())

"""Exercise Azure OpenAI deployment paths, managed keys and caller fences."""

import argparse
import json
from pathlib import Path
import secrets
import tempfile
import threading

from openai import OpenAI

from smoke_llm_openai_sdk import ThreadingHTTPServer, api, expect_error, gateway, wait_caller_snapshots
from smoke_llm_responses import ARGUMENTS, TEXT, TOOL, Provider as ResponsesProvider


class AzureProvider(ResponsesProvider):
    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        if self.path == "/openai/v1/responses":
            self.server.calls.append((self.path, self.headers, body))
            if body.get("stream"):
                self.stream(body, "ok")
            else:
                _, item, _ = self.items(body)
                self.write_json(200, self.response(body, "completed", [item]))
            return
        if "/embeddings" not in self.path:
            self.reply_chat(body)
            return
        self.server.calls.append((self.path, self.headers, body))
        reply = {
            "object": "list", "model": "provider-model",
            "data": [{"object": "embedding", "index": 0, "embedding": [0.1, 0.2]}],
            "usage": {"prompt_tokens": 3, "total_tokens": 3},
        }
        self.write_json(200, reply)

    def reply_chat(self, body):
        self.server.calls.append((self.path, self.headers, body))
        if self.path.startswith("/limited/"):
            self.write_json(429, {})
        elif body.get("stream"):
            self.azure_stream(body)
        else:
            self.write_json(200, {
                "id": "azure-chat", "object": "chat.completion", "created": 1, "model": body["model"],
                "choices": [{"index": 0, "finish_reason": "stop",
                             "message": {"role": "assistant", "content": "Azure answer"}}],
                "usage": {"prompt_tokens": 2, "completion_tokens": 3, "total_tokens": 5},
            })

    def azure_stream(self, body):
        prompt = body["messages"][-1]["content"]
        image = isinstance(prompt, list)
        if image:
            assert "stream_options" not in body
        else:
            assert body["stream_options"]["include_usage"] is True
        async_filter = prompt in ("async", "filtered")
        prompt_key = "prompt_annotations" if async_filter else "prompt_filter_results"
        prompt_filter = {
            "id": "", "object": "", "created": 0, "model": "", "choices": [], "usage": None,
            prompt_key: [{"prompt_index": 0, "content_filter_results": {}}],
        }
        chunk = {"id": "azure-stream", "object": "chat.completion.chunk", "created": 1, "model": body["model"]}
        annotations = dict(prompt_filter)
        annotations.pop(prompt_key)
        annotations["choices"] = [{
            "index": 0, "finish_reason": "content_filter" if prompt == "filtered" else None,
            "content_filter_offsets": {"check_offset": 1, "start_offset": 0, "end_offset": 1},
            "content_filter_results": {"hate": {"filtered": prompt == "filtered"}},
        }]
        events = [
            prompt_filter,
            dict(chunk, choices=[{"index": 0, "delta": {"role": "assistant", "content": "Azure"}, "finish_reason": None}]),
        ]
        if prompt == "filtered":
            events.append(annotations)
        else:
            if async_filter:
                events.append(annotations)
            events.append(dict(chunk, choices=[{"index": 0, "delta": {}, "finish_reason": "stop"}]))
            if async_filter:
                events.append(annotations)  # Azure can annotate earlier tokens after the finish chunk.
        if not image:
            events.append(dict(chunk, choices=[], usage={"prompt_tokens": 2, "completion_tokens": 3, "total_tokens": 5}))
        raw = b"".join(b"data: " + json.dumps(event).encode() + b"\n\n" for event in events)
        raw += b"data: [DONE]\n\n"
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def write_json(self, status, reply):
        raw = json.dumps(reply).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        if self.path == "/openai/v1/responses":
            # The final inference uses this route. Finish its socket before the disposable gateway exits.
            self.send_header("Connection", "close")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)


def verify(upstream, base, admin):
    def manage(method, path, body=None, status=200):
        actual, data = api(base, method, path, body, admin)
        assert actual == status, (method, path, actual, status)
        return data

    endpoint = f"http://127.0.0.1:{upstream.server_port}"
    key = secrets.token_urlsafe(24)

    def provider(name, adapter, url, secret=key, status=201):
        return manage("POST", "/llm/providers", {
            "name": name, "adapter": adapter, "base_url": url, "secret": secret,
        }, status)

    legacy = provider("azure-dated", "azure-openai", endpoint + "?api-version=2025-01-01-preview")["id"]
    v1 = provider("azure-v1", "azure-openai", endpoint + "?api-version=v1")["id"]
    limited = provider("limited", "openai", endpoint + "/limited/v1")["id"]
    anthropic = provider("anthropic", "anthropic", endpoint + "/anthropic")["id"]
    provider("bad-version", "azure-openai", endpoint + "?api-version=v1&api-version=2024-10-21", status=400)
    provider("bad-entra", "azure-openai", endpoint,
             '{"tenant_id":"../invalid","client_id":"invalid","client_secret":"test"}', status=400)
    provider("bad-entra-type", "azure-openai", endpoint,
             '{"tenant_id":42,"client_id":"invalid","client_secret":"test"}', status=400)
    provider("bad-prefix", "azure-openai", endpoint + "/relative", status=400)

    team = manage("POST", "/teams", {"name": "Azure adapter smoke"}, 201)["id"]

    def model(name, provider_id, deployment, capability="chat", status=201):
        return manage("POST", "/llm/models", {
            "name": name, "provider_id": provider_id, "provider_model": deployment, "capability": capability,
        }, status)

    model("invalid-deployment", legacy, "path/other", status=400)
    model("invalid-capability", v1, "deploy-0", "responses_state", status=400)
    native = model("native", legacy, "deploy-native", "responses")
    chat = model("chat", legacy, "deploy-chat")
    embed = model("embed", v1, "deploy-embed", "embeddings")
    mixed = model("mixed", limited, "limited-model")
    manage("PUT", f"/llm/models/{mixed['id']}/fallbacks", {"version": 0, "targets": [
        {"provider_id": anthropic, "provider_model": "anthropic-model"},
        {"provider_id": legacy, "provider_model": "deploy-backup"},
    ]})
    for alias in (chat, embed, mixed, native):
        manage("PUT", f"/llm/models/{alias['id']}/teams/{team}", {}, 204)
    allowed = manage("GET", f"/teams/{team}/llm/models")["items"]
    token = manage("POST", "/tokens", {
        "name": "azure-caller", "team_id": team, "permissions": ["llm.invoke"],
        "allowed_model_ids": [alias["id"] for alias in allowed],
    }, 201)["access_token"]

    wait_caller_snapshots((base,), token, ("chat", "embed", "mixed", "native"))

    def wait_for_update():
        # A caller created after the write proves the replica has published a later snapshot.
        # Probe only model discovery so no inference or side effect is retried.
        before = len(upstream.calls)
        probe = manage("POST", "/tokens", {
            "name": "azure-probe-" + secrets.token_hex(6), "team_id": team, "permissions": ["llm.invoke"],
            "allowed_model_ids": [alias["id"] for alias in allowed if alias["name"] == "embed"],
        }, 201)["access_token"]
        wait_caller_snapshots((base,), probe, ("embed",))
        assert len(upstream.calls) == before

    with OpenAI(base_url=base + "/v1", api_key=token, max_retries=0) as client:
        def complete(alias, content="Return an answer.", **options):
            return client.chat.completions.create(
                model=alias, messages=[{"role": "user", "content": content}], **options
            )

        def last(expected_path, deployment, expected_key):
            path, headers, body = upstream.calls[-1]
            assert (path, body["model"]) == (expected_path, deployment)
            assert headers.get_all("api-key") == [expected_key] and "Authorization" not in headers

        dated = "/openai/deployments/deploy-chat/chat/completions?api-version=2025-01-01-preview"
        assert complete("chat", extra_headers={"api-key": "caller-supplied"}).model == "chat"
        last(dated, "deploy-chat", key)
        with complete("chat", stream=True, stream_options={"include_usage": True}) as stream:
            assert list(stream)[-1].usage.total_tokens == 5
        last(dated, "deploy-chat", key)
        for prompt, finish in (("async", "stop"), ("filtered", "content_filter")):
            with complete("chat", content=prompt, stream=True) as stream:
                chunks = list(stream)
            assert len(chunks) == 2 and chunks[-1].choices[0].finish_reason == finish
        with complete("chat", content=[{
            "type": "image_url", "image_url": {"url": "https://example.com/sample.png"},
        }], stream=True, stream_options={"include_usage": True}) as stream:
            assert list(stream)[-1].choices[0].finish_reason == "stop"
        embeddings = client.embeddings.create(model="embed", input="sample", encoding_format="float")
        assert embeddings.model == "embed" and embeddings.data[0].embedding == [0.1, 0.2]
        last("/openai/v1/embeddings", "deploy-embed", key)
        before = len(upstream.calls)
        reply = client.responses.create(model="native", input="Compute.", store=False, tools=[TOOL],
                                        extra_headers={"api-key": "caller-supplied"})
        assert reply.model == "native" and reply.output[0].arguments == ARGUMENTS
        assert reply.usage.total_tokens == 7 and len(upstream.calls) == before + 1
        last("/openai/v1/responses", "deploy-native", key)
        with client.responses.create(model="native", input="Stream.", store=False, stream=True) as stream:
            events = list(stream)
        assert events[-1].type == "response.completed" and events[-1].response.model == "native"
        assert "".join(event.delta for event in events if event.type == "response.output_text.delta") == TEXT
        assert events[-1].response.usage.total_tokens == 7 and len(upstream.calls) == before + 2
        last("/openai/v1/responses", "deploy-native", key)
        before = len(upstream.calls)
        assert complete("mixed", response_format={"type": "json_object"}).model == "mixed"
        assert len(upstream.calls) == before + 2 and upstream.calls[before][0] == "/limited/v1/chat/completions"
        last("/openai/deployments/deploy-backup/chat/completions?api-version=2025-01-01-preview", "deploy-backup", key)

        rotated = secrets.token_urlsafe(24)
        visible = manage("PUT", f"/llm/providers/{legacy}", {"version": 0, "secret": rotated})
        assert visible["has_secret"] and rotated not in json.dumps(visible)
        wait_for_update()
        before = len(upstream.calls)
        assert complete("chat").model == "chat"
        last(dated, "deploy-chat", rotated)
        assert client.responses.create(model="native", input="After rotation.").output_text == TEXT
        last("/openai/v1/responses", "deploy-native", rotated)
        assert len(upstream.calls) == before + 2
        before = len(upstream.calls)
        manage("DELETE", f"/llm/models/{native['id']}/teams/{team}", status=204)
        wait_for_update()
        expect_error(lambda: client.responses.create(model="native", input="After revocation."),
                     403, "model_access_denied")
        manage("DELETE", f"/llm/models/{chat['id']}/teams/{team}", status=204)
        wait_for_update()
        expect_error(lambda: complete("chat"), 403, "model_access_denied")
        assert len(upstream.calls) == before


def run(jar, settings=None):
    config = {"CLEVER_UPSTREAM_REQUEST_TIMEOUT_MS": "5000"}
    config.update(settings or {})
    with ThreadingHTTPServer(("127.0.0.1", 0), AzureProvider) as upstream, tempfile.TemporaryDirectory() as temp:
        upstream.calls = []
        worker = threading.Thread(target=upstream.serve_forever, daemon=True)
        worker.start()
        try:
            with gateway(jar, Path(temp), config) as (base, admin, _):
                verify(upstream, base, admin)
        finally:
            upstream.shutdown()
            worker.join()
    print("PASS Azure SDK Chat and native Responses JSON/SSE, embeddings, mixed fallback, key rotation and grant revocation")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    run(parser.parse_args().jar.resolve(strict=True))

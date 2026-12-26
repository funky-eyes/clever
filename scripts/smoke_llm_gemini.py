#!/usr/bin/env python3
"""Exercise Gemini SDK JSON and SSE through an isolated packaged gateway and provider fixture."""

import argparse
import base64
import json
import secrets
from pathlib import Path
from urllib.parse import parse_qs

import httpx
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding, rsa
from google import genai
from google.genai import errors, types
from google.oauth2.credentials import Credentials
from openai import OpenAI

from smoke_llm_batch_jobs import job_gateways
from smoke_llm_files import Provider as FileProvider
from smoke_llm_openai_sdk import api, wait_attempt_diagnostics, wait_caller_snapshots


PUBLIC_ALIAS = "gemini-parity"
NATIVE_MODEL = "provider-chat"
VERTEX_ALIAS = "gemini-vertex"
VERTEX_CHAT = "structured-vertex"
VERTEX_MODEL = "gemini-2.5-flash"
VERTEX_PROJECT = "/v1/projects/fixture-project/locations/us-central1"
VERTEX_MODEL_PATH = VERTEX_PROJECT + "/publishers/google/models/" + VERTEX_MODEL
TOOL_ID = "call-gemini-weather"
USAGE = dict(prompt_tokens=7, completion_tokens=3, total_tokens=10)


def message(role, text):
    return types.Content(role=role, parts=[types.Part.from_text(text=text)])


FUNCTION = types.FunctionDeclaration(name="weather", description="Look up the temperature", parameters={
    "type": "object", "properties": {"city": {"type": "string"}}, "required": ["city"]})
TOOLS = types.GenerateContentConfig(tools=[types.Tool(function_declarations=[FUNCTION])])


class Provider(FileProvider):
    def do_POST(self):
        if self.path == "/token" or self.path.startswith(VERTEX_MODEL_PATH):
            self.vertex()
            return
        if not self.authorized() or self.path != "/v1/chat/completions":
            self.reply(403, {"error": "provider fixture denied the request"})
            return
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.server.requests.append(body)
        if self.headers.get_all("X-Goog-Api-Key") or body["model"] not in (NATIVE_MODEL, "plain-chat"):
            self.reply(400, {"error": "private provider diagnostic"})
            return
        last = body["messages"][-1]
        text = last["content"]
        if isinstance(text, list):
            text = "".join(part["text"] for part in text)
        if text == "rate limit":
            self.reply(429, {"error": "private provider diagnostic"})
            return
        if last["role"] == "tool":
            assert last["tool_call_id"] == TOOL_ID and json.loads(text) == {"temp": 23}
        output = {"role": "assistant", "content": "東京 你好"}
        reason = "stop"
        if text in ("weather", "bad arguments"):
            output["tool_calls"] = [{
                "id": TOOL_ID, "type": "function",
                "function": {"name": "weather", "arguments": '{"city":"東京"}' if text == "weather" else "[]"},
            }]
            reason = "tool_calls"
        if body["stream"]:
            self.stream_reply(output, reason, text)
        else:
            self.reply(200, dict(id="chatcmpl-gemini", object="chat.completion", created=1, model=NATIVE_MODEL,
                                 usage=USAGE, choices=[dict(index=0, finish_reason=reason, message=output)]))

    def vertex(self):
        self.server.calls.append((self.command, self.path))
        raw = self.rfile.read(int(self.headers["Content-Length"]))
        if self.path == "/token":
            assert self.headers.get_all("Authorization") is None and self.headers.get_all("X-Goog-Api-Key") is None
            form = parse_qs(raw.decode())
            assert form["grant_type"] == ["urn:ietf:params:oauth:grant-type:jwt-bearer"]
            header, claims, signature = form["assertion"][0].split(".")
            decode = lambda value: base64.urlsafe_b64decode(value + "=" * (-len(value) % 4))
            assert json.loads(decode(header))["alg"] == "RS256"
            assert json.loads(decode(claims))["aud"] == f"http://127.0.0.1:{self.server.server_port}/token"
            self.server.vertex_public_key.verify(
                decode(signature), f"{header}.{claims}".encode(), padding.PKCS1v15(), hashes.SHA256())
            self.reply(200, {"access_token": "vertex-fixture-token", "token_type": "Bearer", "expires_in": 120})
            return
        assert self.headers.get_all("Authorization") == ["Bearer vertex-fixture-token"]
        assert self.headers.get_all("X-Goog-Api-Key") is None
        payload = json.loads(raw)
        self.server.vertex_requests.append((self.path, payload))
        parts = payload["contents"][-1]["parts"]
        if any("functionResponse" in part for part in parts):
            assert parts[0]["functionResponse"]["response"] == {"temp": 23}
        config = payload.get("generationConfig", {})
        text = '{"city":"東京"}' if config.get("responseMimeType") == "application/json" else "来自 Vertex"
        answer = [{"text": text}]
        if any(part.get("text") == "weather" for part in parts):
            answer.append({"functionCall": {"name": "weather", "args": {"city": "東京"}}})
        reply = {
            "candidates": [{"content": {"role": "model", "parts": answer}, "finishReason": "STOP"}],
            "usageMetadata": {"promptTokenCount": 4, "candidatesTokenCount": 2, "totalTokenCount": 6},
        }
        if self.path == VERTEX_MODEL_PATH + ":streamGenerateContent?alt=sse":
            self.reply(200, b"data: " + json.dumps(reply, ensure_ascii=False).encode() + b"\n\n", "text/event-stream")
        else:
            assert self.path == VERTEX_MODEL_PATH + ":generateContent"
            self.reply(200, reply)

    def stream_reply(self, output, reason, mode):
        self.close_connection = True
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Connection", "close")
        self.end_headers()

        def chunk(delta=None, finish=None, usage=None):
            choices = [] if delta is None else [dict(index=0, delta=delta, finish_reason=finish)]
            value = dict(id="chatcmpl-gemini-stream", object="chat.completion.chunk", created=1,
                         model=NATIVE_MODEL, usage=usage, choices=choices)
            frame = b"data: " + json.dumps(value, ensure_ascii=False).encode() + b"\r\n\r\n"
            self.wfile.write(frame)
            self.wfile.flush()

        chunk(dict(role="assistant", content=output["content"]))
        if mode == "partial":
            return
        if "tool_calls" in output:
            for i, fragment in enumerate(('{"city":', '"東京"}')):
                function = dict(arguments=fragment)
                call = {"index": 0, "function": function}
                if i == 0:
                    call.update(id=TOOL_ID, type="function")
                    function["name"] = "weather"
                chunk(dict(tool_calls=[call]))
        chunk({}, reason)
        chunk(usage=USAGE)
        self.wfile.write(b"data: [DONE]\n\n")


def verify(jar, engine):
    with job_gateways(jar, engine, Provider) as (stack, first, second, admin, provider):
        provider.requests = []

        def manage(path, data):
            status, response = api(first, "POST", path, data=data, bearer=admin)
            assert status == 201, (path, status, response)
            return response

        def setup(make_public):
            team = manage("/teams", {"name": "gemini-" + secrets.token_hex(8)})["id"]
            root = f"/teams/{team}/llm/"
            upstream = manage(root + "providers", {
                "name": "fixture", "adapter": "openai", "secret": provider.key,
                "base_url": f"http://127.0.0.1:{provider.server_port}/v1"})
            ids = []
            for alias, capability, native in (("plain", "chat", "plain-chat"),
                                               (PUBLIC_ALIAS, "gemini_generate", NATIVE_MODEL)):
                if capability != "chat" and not make_public:
                    continue
                ids.append(manage(root + "models", {
                    "provider_id": upstream["id"], "name": alias,
                    "capability": capability, "provider_model": native})["id"])
            token = manage("/tokens", {"name": "gemini-" + secrets.token_hex(5), "team_id": team,
                           "permissions": ["llm.invoke"], "allowed_model_ids": ids})["access_token"]
            return team, token

        team, token = setup(True)
        _, foreign_token = setup(False)

        private_key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        provider.vertex_public_key = private_key.public_key()
        provider.vertex_requests = []
        vertex_pem = private_key.private_bytes(
            serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption())
        vertex_base = f"http://127.0.0.1:{provider.server_port}"
        vertex_route = f"/teams/{team}/llm/"
        vertex = manage(vertex_route + "providers", {
            "name": "native-vertex", "adapter": "vertex", "base_url": vertex_base + VERTEX_PROJECT,
            "secret": json.dumps({"type": "service_account", "private_key": vertex_pem.decode(),
                                  "client_email": "fixture@fixture-project.iam.gserviceaccount.com",
                                  "token_uri": vertex_base + "/token"})})
        vertex_id = manage(vertex_route + "models", {
            "provider_id": vertex["id"], "name": VERTEX_ALIAS,
            "capability": "gemini_generate", "provider_model": VERTEX_MODEL})["id"]
        chat_id = manage(vertex_route + "models", {
            "provider_id": vertex["id"], "name": VERTEX_CHAT,
            "capability": "chat", "provider_model": VERTEX_MODEL})["id"]
        vertex_token = manage("/tokens", {"name": "gemini-vertex-" + secrets.token_hex(5), "team_id": team,
                             "permissions": ["llm.invoke"], "allowed_model_ids": [vertex_id, chat_id]})["access_token"]

        for caller, aliases in ((token, ("plain", PUBLIC_ALIAS)), (foreign_token, ("plain",)),
                                (vertex_token, (VERTEX_ALIAS, VERTEX_CHAT))):
            wait_caller_snapshots((first, second), caller, aliases)

        def client(base, key, version):
            return stack.enter_context(genai.Client(
                api_key=key, http_options=types.HttpOptions(base_url=base, api_version=version)))

        origin = client(first, token, "v1beta")
        peer = client(second, token, "v1")
        foreign = client(second, foreign_token, "v1beta")

        result = origin.models.generate_content(model=PUBLIC_ALIAS, contents="hello", config={
            "system_instruction": "Answer clearly", "temperature": 0.3, "max_output_tokens": 32})
        assert result.text == "東京 你好" and result.model_version == PUBLIC_ALIAS
        assert result.usage_metadata.total_token_count == 10
        assert result.usage_metadata.candidates_token_count == 3
        assert len(provider.requests) == 1
        dispatched = provider.requests[0]
        assert dispatched["model"] == NATIVE_MODEL and dispatched["max_completion_tokens"] == 32
        assert dispatched["messages"][0]["role"] == "system"

        receipt = result.sdk_http_response.headers["x-clever-request-id"]
        attempt, = wait_attempt_diagnostics(second, admin, f"/teams/{team}/llm/", receipt, 1)
        assert attempt["attempt"] == 1 and attempt["outcome"] == "success"
        assert attempt["usage_state"] == "provider_reported"
        assert attempt["alias"] == PUBLIC_ALIAS and attempt["tokens"]["total"] == 10

        query = message("user", "weather")
        result = peer.models.generate_content(model=PUBLIC_ALIAS, contents=[query], config=TOOLS)
        assert result.text == "東京 你好"
        call, = result.function_calls
        assert (call.id, call.name, call.args) == (TOOL_ID, "weather", {"city": "東京"})
        reply = types.Content(role="tool", parts=[types.Part(function_response=types.FunctionResponse(
            id=call.id, name=call.name, response={"temp": 23}))])
        followup = origin.models.generate_content(model=PUBLIC_ALIAS,
                                                 contents=[query, result.candidates[0].content, reply], config=TOOLS)
        assert followup.text == "東京 你好"
        assert provider.requests[-1]["messages"][-2]["tool_calls"][0]["id"] == TOOL_ID
        assert provider.requests[-1]["tools"][0]["function"]["parameters"]["properties"]["city"]["type"] == "string"

        stream = list(peer.models.generate_content_stream(model=PUBLIC_ALIAS, contents=[query], config=TOOLS))
        assert stream[0].text == "東京 你好"
        call, = [call for chunk in stream for call in chunk.function_calls or []]
        assert (call.id, call.name, call.args) == (TOOL_ID, "weather", {"city": "東京"})
        assert stream[-1].usage_metadata.prompt_token_count == 7
        assert any(chunk.candidates and chunk.candidates[0].finish_reason == "STOP" for chunk in stream)
        assert provider.requests[-1]["stream_options"]["include_usage"] is True

        vertex_origin = client(first, vertex_token, "v1")
        vertex_peer = client(second, vertex_token, "v1beta")
        vertex_result = vertex_origin.models.generate_content(model=VERTEX_ALIAS, contents=[query], config=TOOLS)
        vertex_call, = vertex_result.function_calls
        assert vertex_call.id.startswith("call_vertex_") and vertex_call.args == {"city": "東京"}
        vertex_reply = types.Content(role="user", parts=[types.Part(function_response=types.FunctionResponse(
            id=vertex_call.id, name=vertex_call.name, response={"temp": 23}))])
        resolved = vertex_peer.models.generate_content(
            model=VERTEX_ALIAS, contents=[query, vertex_result.candidates[0].content, vertex_reply], config=TOOLS)
        assert resolved.text == "来自 Vertex" and resolved.usage_metadata.total_token_count == 6
        native_events = list(vertex_peer.models.generate_content_stream(model=VERTEX_ALIAS, contents=[query], config=TOOLS))
        native_call, = [call for item in native_events for call in item.function_calls or []]
        assert native_call.name == "weather" and native_call.args == {"city": "東京"}
        assert native_events[-1].usage_metadata.total_token_count == 6
        assert [path for path, _ in provider.vertex_requests] == [
            VERTEX_MODEL_PATH + ":generateContent", VERTEX_MODEL_PATH + ":generateContent",
            VERTEX_MODEL_PATH + ":streamGenerateContent?alt=sse"]

        def denied(operation, code, google_status):
            try:
                operation()
            except errors.APIError as error:
                assert error.code == code and error.status == google_status, (error.code, error.status)
                assert "private provider diagnostic" not in str(error)
            else:
                raise AssertionError(f"Expected {code} {google_status}")

        # Force local gateway credentials and a fixed local HTTP destination for the SDK's Vertex mode.
        publisher_requests = []

        def publisher(base, project):
            prefix = f"/v1beta1/projects/{project}/locations/us-central1/publishers/google/models/{VERTEX_ALIAS}"

            def check_target(request):
                if (request.method != "POST" or str(request.url) not in {
                        base + prefix + ":generateContent", base + prefix + ":streamGenerateContent?alt=sse"}):
                    raise AssertionError("Unexpected Vertex publisher destination")
                if request.headers.get_list("authorization") != ["Bearer " + vertex_token] or "x-goog-api-key" in request.headers:
                    raise AssertionError("Expected exactly one gateway credential")
                publisher_requests.append((base, request.url.path))

            transport = stack.enter_context(httpx.Client(
                trust_env=False, follow_redirects=False, timeout=8, event_hooks={"request": [check_target]}))
            return stack.enter_context(genai.Client(
                vertexai=True, project=project, location="us-central1", credentials=Credentials(token=vertex_token),
                http_options=types.HttpOptions(base_url=base, api_version="v1beta1", httpx_client=transport)))

        publisher_first = publisher(first, "fixture-project")
        publisher_peer = publisher(second, "fixture-project")
        published = publisher_first.models.generate_content(model=VERTEX_ALIAS, contents="hello")
        assert published.text == "来自 Vertex" and published.usage_metadata.total_token_count == 6
        published_events = list(publisher_peer.models.generate_content_stream(model=VERTEX_ALIAS, contents="hello"))
        assert "".join(event.text or "" for event in published_events) == "来自 Vertex"
        assert published_events[-1].usage_metadata.total_token_count == 6
        assert [path for path, _ in provider.vertex_requests[3:]] == [
            VERTEX_MODEL_PATH + ":generateContent", VERTEX_MODEL_PATH + ":streamGenerateContent?alt=sse"]
        schema = {"type": "object", "properties": {"city": {"type": "string"}}, "required": ["city"]}
        for stream, gateway in ((False, first), (True, second)):
            with OpenAI(base_url=gateway + "/v1", api_key=vertex_token, max_retries=0, timeout=8,
                        http_client=httpx.Client(trust_env=False, follow_redirects=False)) as client:
                completion = client.chat.completions.create(
                    model=VERTEX_CHAT, messages=[{"role": "user", "content": "Return a city in JSON"}],
                    response_format={"type": "json_schema", "json_schema": {
                        "name": "city", "schema": schema, "strict": True}},
                    stream=stream, **({"stream_options": {"include_usage": True}} if stream else {}))
                if stream:
                    events = list(completion)
                    answer = "".join(c.delta.content or "" for event in events for c in event.choices)
                    assert events[-1].usage.total_tokens == 6
                else:
                    answer = completion.choices[0].message.content
                    assert completion.usage.total_tokens == 6
                assert json.loads(answer) == {"city": "東京"}
            path, sent = provider.vertex_requests[-1]
            assert path == VERTEX_MODEL_PATH + (":streamGenerateContent?alt=sse" if stream else ":generateContent")
            assert "response_format" not in sent
            generation = sent["generationConfig"]
            assert generation["responseMimeType"] == "application/json"
            assert generation["responseJsonSchema"] == schema and "responseSchema" not in generation
        assert len(provider.vertex_requests) == 7
        baseline = len(provider.calls)
        wrong_project = publisher(second, "other-project")
        denied(lambda: wrong_project.models.generate_content(model=VERTEX_ALIAS, contents="denied"),
               403, "PERMISSION_DENIED")
        assert len(provider.calls) == baseline
        assert [base for base, _ in publisher_requests] == [first, second, second]
        denied(lambda: foreign.models.generate_content(model=PUBLIC_ALIAS, contents="denied"), 403, "PERMISSION_DENIED")
        denied(lambda: peer.models.generate_content(model="plain", contents="denied"), 403, "PERMISSION_DENIED")
        denied(lambda: origin.models.generate_content(model=PUBLIC_ALIAS, contents="invalid", config={"candidate_count": 2}),
               400, "INVALID_ARGUMENT")
        denied(lambda: origin.models.generate_content(model=PUBLIC_ALIAS, contents=[types.Part.from_bytes(
            data=b"image fixture", mime_type="image/png")]), 400, "INVALID_ARGUMENT")
        openai_status, _ = api(first, "POST", "/v1/chat/completions", {"model": PUBLIC_ALIAS,
                               "messages": [{"role": "user", "content": "wrong endpoint"}]}, bearer=token)
        assert openai_status == 403
        with httpx.Client(timeout=8) as raw:
            path = f"/v1beta/models/{PUBLIC_ALIAS}:generateContent"
            request = {"contents": [{"parts": [{"text": "raw"}]}]}
            assert raw.post(first + path, json=request).json()["error"]["status"] == "UNAUTHENTICATED"
            out = raw.post(first + path, headers={"Authorization": "Bearer " + token, "X-Goog-Api-Key": token}, json=request)
            assert out.status_code == 401 and out.json()["error"]["status"] == "UNAUTHENTICATED"
            out = raw.post(first + path, params={"key": token}, json=request)
            assert out.status_code == 400 and out.json()["error"]["status"] == "INVALID_ARGUMENT"
            assert len(provider.calls) == baseline
            out = raw.post(first + path, headers={"Authorization": "Bearer " + token}, json=request)
            assert out.status_code == 200
            with raw.stream("POST", first + path.replace(":generateContent", ":streamGenerateContent") + "?alt=sse",
                            headers={"X-Goog-Api-Key": token},
                            json={"contents": [{"parts": [{"text": "partial"}]}]}) as interrupted:
                frames = [json.loads(line.removeprefix("data: ")) for line in interrupted.iter_lines() if line.startswith("data: ")]
                assert frames[0]["candidates"][0]["content"]["parts"][0]["text"] == "東京 你好"
                assert frames[-1]["error"]["status"] == "UNAVAILABLE"
        denied(lambda: list(origin.models.generate_content_stream(model=PUBLIC_ALIAS, contents="partial")),
               502, "UNAVAILABLE")
        denied(lambda: peer.models.generate_content(model=PUBLIC_ALIAS, contents="rate limit"),
               429, "RESOURCE_EXHAUSTED")
        denied(lambda: origin.models.generate_content(model=PUBLIC_ALIAS, contents="bad arguments", config=TOOLS),
               502, "UNAVAILABLE")
        print(f"PASS {engine}: Gemini SDK v1/v1beta and Vertex v1beta1 publisher JSON and SSE, function ID round trip, usage, "
              "OpenAI structured Chat, native Vertex OAuth, scope and credential isolation, unsupported inputs and errors", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    parser.add_argument("engines", nargs="*", metavar="ENGINE", help="h2 (default), postgres or mysql")
    args = parser.parse_args()
    for engine in args.engines or ["h2"]:
        if engine not in {"h2", "postgres", "mysql"}:
            parser.error(f"Unsupported database: {engine}")
        verify(args.jar.resolve(strict=True), engine)

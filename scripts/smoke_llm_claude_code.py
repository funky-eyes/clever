#!/usr/bin/env python3
"""Run the installed Claude Code against Clever and a controlled Anthropic provider."""

import argparse
from contextlib import nullcontext
from functools import partial
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import subprocess
import tempfile
import threading
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from llm_tool_output_fixture import (
    TASKS, VARIANTS, fixture_text, observe_inference, observe_tool_text, settled_usage,
)

ALIAS = "team-claude"
TEXT = "Clever Claude fixture complete"
MISSING_EVIDENCE_TEXT = "Clever Claude fixture evidence missing"
CONTENTS = "Clever local tool result: 你好"
FIXTURE_TOOL_ID = "toolu_clever_cli"


def correlated_tool_text(results):
    if len(results) != 1:
        return None
    result = results[0]
    if result.get("tool_use_id") != FIXTURE_TOOL_ID or result.get("is_error", False) is not False:
        return None
    content = result.get("content")
    if isinstance(content, str):
        return content or None
    if isinstance(content, list) and content and all(
        isinstance(part, dict) and part.get("type") == "text" and isinstance(part.get("text"), str)
        for part in content
    ):
        return "\n".join(part["text"] for part in content) or None
    return None


class Provider(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *_):
        pass

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        values = self.headers.get_all("anthropic-beta")
        self.server.calls.append((self.path, body, values, self.headers.get("anthropic-version"),
                                  self.headers.get("x-api-key") == self.server.key,
                                  self.headers.get("Authorization") is not None))
        if self.path.startswith("/v1/messages/count_tokens"):
            limited = body["messages"][0]["content"] == "fixture 429"
            data = b'{"error":"fixture quota"}' if limited else b'{"input_tokens":39}'
            self.send_response(429 if limited else 200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Connection", "close")
            self.end_headers()
            self.close_connection = True
            self.wfile.write(data)
            return

        results = [
            part for msg in body["messages"] if isinstance(msg["content"], list)
            for part in msg["content"] if part.get("type") == "tool_result"
        ]
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True

        def event(kind, **fields):
            data = json.dumps(dict(type=kind, **fields), ensure_ascii=False)
            self.wfile.write(f"event: {kind}\ndata: {data}\n\n".encode())
            self.wfile.flush()

        event("message_start", message=dict(
            type="message", id=f"msg_{len(self.server.calls)}", role="assistant",
            model="private-claude-model", content=[], stop_reason=None, stop_sequence=None,
            usage=dict(input_tokens=7, output_tokens=0)))
        if results:
            final_text = TEXT
            if self.server.observe_tool_result is not None:
                text = correlated_tool_text(results)
                self.server.observation = self.server.observe_tool_result(text) if text is not None else None
                if self.server.observation is None or not self.server.observation["evidence_preserved"]:
                    final_text = MISSING_EVIDENCE_TEXT
            event("content_block_start", index=0, content_block=dict(type="text", text=""))
            event("content_block_delta", index=0, delta=dict(type="text_delta", text=final_text))
            event("content_block_stop", index=0)
            stop = "end_turn"
        else:
            event("content_block_start", index=0, content_block=dict(type="thinking", thinking="", signature=""))
            event("content_block_delta", index=0, delta=dict(type="thinking_delta", thinking="fixture"))
            event("content_block_delta", index=0, delta=dict(type="signature_delta", signature="c2lnbmF0dXJl"))
            event("content_block_stop", index=0)
            event("content_block_start", index=1, content_block=dict(
                type="tool_use", id=FIXTURE_TOOL_ID, name="Read", input={}))
            event("content_block_delta", index=1, delta=dict(type="input_json_delta",
                  partial_json=json.dumps(dict(file_path=str(self.server.fixture)))))
            event("content_block_stop", index=1)
            stop = "tool_use"
        event("message_delta", delta=dict(stop_reason=stop, stop_sequence=None), usage=dict(output_tokens=4))
        event("message_stop")


def run_claude(executable, root, gateway_url, alias, token, prompt, *, isolated=False):
    if isolated:
        env = {key: os.environ[key] for key in ("PATH", "LANG", "LC_ALL", "TERM", "SHELL", "USER", "LOGNAME")
               if key in os.environ}
        env["HOME"] = str(root)
    else:
        env = {name: value for name, value in os.environ.items()
               if not name.startswith(("ANTHROPIC_", "CLAUDE_CODE_")) and name != "CLAUDE_CONFIG_DIR"}
    env.update(
        CLAUDE_CONFIG_DIR=str(root / "claude"), ANTHROPIC_BASE_URL=gateway_url,
        ANTHROPIC_AUTH_TOKEN=token, ANTHROPIC_MODEL=alias, ANTHROPIC_CUSTOM_MODEL_OPTION=alias,
        ANTHROPIC_DEFAULT_HAIKU_MODEL=alias, ANTHROPIC_DEFAULT_OPUS_MODEL=alias,
        ANTHROPIC_DEFAULT_SONNET_MODEL=alias, CLAUDE_CODE_SUBAGENT_MODEL=alias,
        CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC="1", DISABLE_NONESSENTIAL_MODEL_CALLS="1",
    )
    return subprocess.run(
        [executable, "-p", "--setting-sources", "", "--strict-mcp-config", "--mcp-config", '{"mcpServers":{}}',
         "--allowedTools", "Read", "--tools", "Read", "--max-turns", "3", "--verbose",
         "--output-format", "stream-json", "--include-partial-messages", prompt],
        cwd=root, env=env, stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=45, check=False,
    )


def run(jar, executable, tool_output_variant=None, task="build-log"):
    from smoke_llm_openai_sdk import api, gateway, wait_caller_snapshots

    with tempfile.TemporaryDirectory(prefix="clever-claude-code-") as temp, \
            ThreadingHTTPServer(("127.0.0.1", 0), Provider) as provider:
        root = Path(temp)
        provider.observe_tool_result = None
        provider.observation = None
        if tool_output_variant is None:
            fixture = root / "fixture.txt"
            fixture.write_text(CONTENTS, encoding="utf-8")
        else:
            fixture = root / "fixture.log"
            fixture.write_text(fixture_text(tool_output_variant, task), encoding="utf-8")
            provider.observe_tool_result = partial(observe_tool_text, task=task)
        provider.fixture = fixture
        provider.key = secrets.token_urlsafe(24)
        provider.calls = []
        threading.Thread(target=provider.serve_forever, daemon=True).start()
        with gateway(jar, root, {"CLEVER_UPSTREAM_REQUEST_TIMEOUT_MS": "6000"}) as (base, admin, _):
            def manage(method, path, payload=None, expected=201):
                status, result = api(base, method, path, payload, admin)
                assert status == expected, (method, path, status)
                return result

            team = manage("POST", "/teams", {"name": "Claude CLI smoke"})["id"]
            upstream = manage("POST", "/llm/providers", dict(
                name="claude-fixture", adapter="anthropic", secret=provider.key,
                base_url=f"http://127.0.0.1:{provider.server_port}/v1"))["id"]
            model = manage("POST", "/llm/models", dict(
                name=ALIAS, provider_id=upstream, provider_model="private-claude-model", capability="chat"))["id"]
            manage("PUT", f"/llm/models/{model}/teams/{team}", {}, 204)
            models = manage("GET", f"/teams/{team}/llm/models", expected=200)["items"]
            team_model = next(row["id"] for row in models if row["name"] == ALIAS)
            caller = manage("POST", "/tokens", dict(
                name="Claude Code smoke", team_id=team, permissions=["llm.invoke"],
                allowed_model_ids=[team_model]))
            token = caller["access_token"]
            if tool_output_variant:
                wait_caller_snapshots((base,), token, (ALIAS,))

            observer = observe_inference(base, token) if tool_output_variant else nullcontext((base, ()))
            with observer as (inference_base, requests):
                started = time.monotonic()
                result = run_claude(executable, root, inference_base, ALIAS, token,
                                    f"Use the Read tool on {fixture}.")
                wall_ms = round((time.monotonic() - started) * 1000)
            events = [json.loads(line) for line in result.stdout.splitlines() if line.startswith("{")]
            final = next((event for event in reversed(events) if event["type"] == "result"), {})
            expected_evidence = tool_output_variant != "missing-fact"
            expected_text = TEXT if expected_evidence else MISSING_EVIDENCE_TEXT
            assert result.returncode == 0 and final.get("result") == expected_text, (
                result.returncode, final.get("subtype"), provider.calls and provider.calls[-1][0])
            assert any(event["type"] == "stream_event" for event in events)
            assert any(event["type"] == "stream_event" and event["event"]["type"] == "message_stop"
                       for event in events)
            calls = [call for call in provider.calls if "/count_tokens" not in call[0]]
            assert len(calls) == 2, len(calls)
            for path, payload, betas, version, correct_key, caller_auth in calls:
                assert path == "/v1/messages?beta=true" and payload["stream"] is True
                assert payload["model"] == "private-claude-model" and correct_key and not caller_auth
                assert betas and "claude-code-" in betas[0] and version == "2023-06-01"
            if tool_output_variant is not None:
                assert provider.observation is not None, "Missing correlated plain-text Read result"
                assert provider.observation["evidence_preserved"] is expected_evidence
                usage = settled_usage(api, base, admin, team, caller["token"]["id"], requests)
                print(json.dumps(dict(client="claude-code", task=task, variant=tool_output_variant,
                                      wall_ms=wall_ms, tool_calls=1, task_success=final.get("result") == TEXT,
                                      usage=usage, **provider.observation)))
                return
            history = calls[-1][1]["messages"]
            returned = [block for message in history if isinstance(message["content"], list)
                        for block in message["content"] if block.get("tool_use_id") == FIXTURE_TOOL_ID]
            assert len(returned) == 1 and CONTENTS in json.dumps(returned[0], ensure_ascii=False)

            def count(beta, bearer, code, content="hi"):
                headers = {"Content-Type": "application/json", "anthropic-version": "2023-06-01",
                           "anthropic-beta": beta}
                if bearer:
                    headers["Authorization"] = "Bearer " + bearer
                request = Request(base + "/v1/messages/count_tokens?beta=true", headers=headers,
                                  data=json.dumps(dict(model=ALIAS, messages=[dict(role="user", content=content)])).encode())
                try:
                    response = urlopen(request, timeout=6)
                except HTTPError as error:
                    response = error
                with response:
                    assert response.status == code, response.status
                    request_id = response.headers["x-clever-request-id"]
                    assert request_id and request_id == response.headers["request-id"]
                    if code == 200:
                        assert json.load(response) == {"input_tokens": 39}
                    return request_id

            count("claude-code-20250219, interleaved-thinking-2025-05-14", token, 200)
            assert provider.calls[-1][0] == "/v1/messages/count_tokens?beta=true"
            assert provider.calls[-1][2] == ["claude-code-20250219, interleaved-thinking-2025-05-14"]
            admitted = len(provider.calls)
            count("claude-code-20250219,,invalid", token, 400)
            count("claude-code-20250219", None, 401)
            assert len(provider.calls) == admitted
            request_id = count("claude-code-20250219", token, 429, "fixture 429")
            query = f"?request_id={request_id}"
            detail = manage("GET", f"/teams/{team}/llm/usage/explain" + query,
                            expected=200)["explanation"]
            assert (detail["status"], detail["reason"], detail["selected_provider_id"]) == (
                429, "upstream_rate_limited", upstream)
            assert detail["attempts"][0]["reason"] == "upstream_rate_limited"
            status, self_view = api(base, "GET", "/v1/request-explanations" + query, bearer=token)
            assert status == 200 and self_view["explanation"]["reason"] == detail["reason"]
            assert "attempts" not in self_view["explanation"] and "selected_provider_id" not in self_view["explanation"]
    version = subprocess.run([executable, "--version"], capture_output=True, text=True, check=True).stdout.strip()
    print(f"{version}: two streamed requests, a real local Read tool round trip, beta token-count forwarding and scoped 429 explanations passed")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    parser.add_argument("--claude", default="claude")
    parser.add_argument("--tool-output-variant", choices=VARIANTS,
                        help="observe synthetic Read output through the loopback fixture")
    parser.add_argument("--task", choices=TASKS, help="task for --tool-output-variant (default: build-log)")
    args = parser.parse_args()
    if args.task and not args.tool_output_variant:
        parser.error("--task requires --tool-output-variant")
    run(args.jar.resolve(), args.claude, args.tool_output_variant, args.task or "build-log")

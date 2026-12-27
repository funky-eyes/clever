#!/usr/bin/env python3
"""Run the real Codex CLI's HTTP Responses tool loop against a Clever JVM package."""

import argparse
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile
import threading
import time

from llm_tool_output_fixture import (
    TASKS, VARIANTS, fixture_text, observe_inference, observe_tool_text, settled_usage,
)


FINAL_TEXT = "CLEVER_CODEX_TOOL_LOOP_COMPLETE"
TOOL_NAME = "get_goal"
READ_TOOL_NAME = "exec_command"
READ_ARGUMENTS = json.dumps({"cmd": "/bin/cat fixture.log", "login": False})
EVIDENCE_OK = "CLEVER_CODEX_TOOL_EVIDENCE_PRESERVED"
EVIDENCE_MISSING = "CLEVER_CODEX_TOOL_EVIDENCE_MISSING"
CAPABILITIES = ("responses", "responses_state", "responses_bridge")
CLIENT_HINTS = {"client_metadata", "prompt_cache_key", "include", "reasoning"}


def tool_item(step, name, arguments):
    return {"id": f"fc_{step}", "type": "function_call", "status": "completed",
            "call_id": f"call_{step}", "name": name, "arguments": arguments}


class Provider(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        capability = body["model"]
        bridge = capability == "responses_bridge"
        assert self.path == ("/v1/chat/completions" if bridge else "/v1/responses")
        assert self.headers["Authorization"] == "Bearer " + self.server.key
        assert self.headers["Accept"] == "text/event-stream" and body["stream"] is True
        assert not CLIENT_HINTS.intersection(body), "Codex envelope reached the provider"
        if bridge:
            tools = [tool["function"]["name"] for tool in body["tools"]]
            replay = [(item["tool_call_id"], item["content"]) for item in body["messages"] if item["role"] == "tool"]
        else:
            assert body["store"] is False and "previous_response_id" not in body
            tools = [tool["name"] for tool in body["tools"]]
            replay = [(item["call_id"], item["output"]) for item in body["input"]
                      if item.get("type") == "function_call_output"]
        step = self.server.calls.get(capability, 0) + 1
        if self.server.output_variant:
            assert capability == "responses"
            frames = self.tool_output_frames(step, tools, replay)
        else:
            # Newer clients group their local goal reader under the goals namespace.
            # Only the Chat bridge flattens that name. Never pick an arbitrary suffix match.
            readers = [name for name in tools if name == TOOL_NAME or (bridge and name == "goals__get_goal")]
            assert len(readers) == 1, "expected exactly one declared goal reader"
            assert step <= 3
            assert [call for call, _ in replay] == [f"call_{i}" for i in range(1, step)]
            for _, output in replay:
                assert json.loads(output)["goal"] is None, "the actual CLI tool must return its local thread state"
            frames = self.chat_frames(step, readers[0]) if bridge else self.responses_frames(step, capability)
        self.server.calls[capability] = step

        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Connection", "close")
        self.end_headers()
        for frame in frames:
            self.wfile.write(frame.encode())
            self.wfile.flush()

    def tool_output_frames(self, step, tools, replay):
        assert READ_TOOL_NAME in tools
        if step == 1:
            assert not replay
            return self.responses_frames(step, "responses", tool_name=READ_TOOL_NAME,
                                         arguments=READ_ARGUMENTS, final_step=2)

        assert step == 2 and len(replay) == 1 and replay[0][0] == "call_1"
        output = replay[0][1]
        assert isinstance(output, str)
        header, separator, stdout = output.partition("\nOutput:\n")
        assert separator and "\nProcess exited with code 0\n" in header, "Codex fixture read failed"
        expected = fixture_text(self.server.output_variant, self.server.task)
        assert stdout == expected, "Codex fixture output differs from the local file"
        observation = observe_tool_text(stdout, self.server.task)
        self.server.observation = observation
        final_text = EVIDENCE_OK if observation["evidence_preserved"] else EVIDENCE_MISSING
        return self.responses_frames(step, "responses", final_step=2, final_text=final_text)

    @staticmethod
    def chat_frames(step, reader):
        envelope = {"id": f"chatcmpl_{step}", "object": "chat.completion.chunk", "created": step,
                    "model": "responses_bridge"}

        def chunk(delta, finish=None):
            value = dict(envelope, choices=[{"index": 0, "delta": delta, "finish_reason": finish}])
            return "data: " + json.dumps(value) + "\n\n"

        yield chunk({"role": "assistant"})
        if step < 3:
            yield chunk({"tool_calls": [{"index": 0, "id": f"call_{step}", "type": "function",
                                         "function": {"name": reader, "arguments": "{"}}]})
            yield chunk({"tool_calls": [{"index": 0, "function": {"arguments": "}"}}]})
            yield chunk({}, "tool_calls")
        else:
            yield chunk({"content": FINAL_TEXT[:11]})
            yield chunk({"content": FINAL_TEXT[11:]})
            yield chunk({}, "stop")
        yield "data: " + json.dumps(dict(envelope, choices=[], usage={
            "prompt_tokens": 5, "completion_tokens": 2, "total_tokens": 7})) + "\n\n"
        yield "data: [DONE]\n\n"

    @staticmethod
    def responses_frames(step, model, *, tool_name=TOOL_NAME, arguments="{}", final_step=3, final_text=FINAL_TEXT):
        sequence = 0

        def frame(event, **fields):
            nonlocal sequence
            value = dict(type=event, sequence_number=sequence, **fields)
            sequence += 1
            return f"event: {event}\ndata: {json.dumps(value)}\n\n"

        response = {"id": f"resp_{step}", "object": "response", "created_at": step,
                    "model": model, "status": "in_progress", "output": []}
        yield frame("response.created", response=response)
        if step < final_step:
            item = tool_item(step, tool_name, arguments)
            yield frame("response.output_item.added", output_index=0,
                        item=dict(item, status="in_progress", arguments=""))
            address = {"output_index": 0, "item_id": item["id"]}
            yield frame("response.function_call_arguments.delta", delta=arguments[:1], **address)
            yield frame("response.function_call_arguments.delta", delta=arguments[1:], **address)
            yield frame("response.function_call_arguments.done", arguments=arguments, name=tool_name, **address)
        else:
            part = {"type": "output_text", "text": final_text}
            item = {"id": "msg_final", "type": "message", "role": "assistant", "status": "completed",
                    "content": [part]}
            yield frame("response.output_item.added", output_index=0, item=dict(item, status="in_progress", content=[]))
            address = {"output_index": 0, "item_id": item["id"], "content_index": 0}
            yield frame("response.content_part.added", part=dict(part, text=""), **address)
            yield frame("response.output_text.delta", delta=final_text[:11], **address)
            yield frame("response.output_text.delta", delta=final_text[11:], **address)
            yield frame("response.output_text.done", text=final_text, **address)
            yield frame("response.content_part.done", part=part, **address)
        yield frame("response.output_item.done", output_index=0, item=item)
        yield frame("response.completed", response=dict(response, status="completed", output=[item], usage={
            "input_tokens": 5, "output_tokens": 2, "total_tokens": 7}))


def run_codex(binary, root, gateway_url, alias, token, *,
              prompt="Call the local goal reader twice, then output " + FINAL_TEXT, expected_output=FINAL_TEXT):
    # Isolate client state and supply only the fresh team token for the custom provider.
    codex_state = root / (alias + "-state")
    codex_state.mkdir()
    env = {key: os.environ[key] for key in ("PATH", "LANG", "LC_ALL", "TERM", "SHELL", "USER", "LOGNAME")
           if key in os.environ}
    env.update(CODEX_HOME=str(codex_state), CLEVER_LLM_TOKEN=token)
    command = [binary, "exec", "--ignore-user-config", "--ignore-rules", "--skip-git-repo-check",
               "--cd", str(root), "--sandbox", "read-only", "--model", alias]
    options = (
        'model_provider="clever"',
        'model_providers.clever.name="Clever"',
        f'model_providers.clever.base_url="{gateway_url}/v1"',
        'model_providers.clever.env_key="CLEVER_LLM_TOKEN"',
        'model_providers.clever.wire_api="responses"',
        'model_providers.clever.requires_openai_auth=false',
        'model_providers.clever.supports_websockets=false',
        'model_providers.clever.request_max_retries=0',
        'web_search="disabled"',
        'model_reasoning_summary="none"',
        'model_reasoning_effort="none"',
        'features.multi_agent=false',
        'features.apps=false',
        'features.skill_search=false',
        'features.goals=true',
        'analytics.enabled=false',
    )
    for option in options:
        command.extend(("-c", option))
    command.append(prompt)
    result = subprocess.run(command, env=env, stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=30)
    if expected_output is None:
        return result
    error = result.stderr.replace(token, "[token]").splitlines()[-8:]
    assert result.returncode == 0 and result.stdout.strip() == expected_output, (alias, result.returncode, error)


def verify(jar, codex, capabilities, output_variant=None, task="build-log"):
    from smoke_llm_openai_sdk import api, gateway, wait_caller_snapshots

    with ExitStack() as stack:
        root = Path(stack.enter_context(tempfile.TemporaryDirectory(prefix="clever-codex-cli-")))
        if output_variant:
            (root / "fixture.log").write_text(fixture_text(output_variant, task), encoding="utf-8")
        origin = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Provider))
        origin.key, origin.calls = secrets.token_urlsafe(20), {}
        origin.task = task
        origin.output_variant, origin.observation = output_variant, None
        threading.Thread(target=origin.serve_forever, daemon=True).start()
        stack.callback(origin.shutdown)
        base, admin, _ = stack.enter_context(gateway(jar, root, {}))

        def manage(method, path, status, body=None):
            result_status, value = api(base, method, path, body, admin)
            assert result_status == status, (method, path, result_status, status)
            return value

        team = manage("POST", "/teams", 201, {"name": "Codex CLI smoke"})["id"]
        provider = manage("POST", "/llm/providers", 201, {
            "name": "Codex CLI fixture", "secret": origin.key,
            "base_url": f"http://127.0.0.1:{origin.server_port}/v1",
        })["id"]
        for capability in capabilities:
            alias = "codex-" + capability.replace("_", "-")
            platform_model = manage("POST", "/llm/models", 201, {
                "name": alias, "provider_id": provider, "provider_model": capability, "capability": capability,
            })["id"]
            manage("PUT", f"/llm/models/{platform_model}/teams/{team}", 204, {})
            model = next(item for item in manage("GET", f"/teams/{team}/llm/models", 200)["items"]
                         if item["name"] == alias)
            caller = manage("POST", "/tokens", 201, {"name": alias, "team_id": team, "permissions": ["llm.invoke"],
                                                     "allowed_model_ids": [model["id"]]})
            token = caller["access_token"]
            if output_variant:
                wait_caller_snapshots((base,), token, (alias,))
                expected_success = output_variant != "missing-fact"
                with observe_inference(base, token) as (inference_base, requests):
                    started = time.monotonic()
                    run_codex(codex, root, inference_base, alias, token,
                              prompt="Read fixture.log with the local command tool and verify its task evidence.",
                              expected_output=EVIDENCE_OK if expected_success else EVIDENCE_MISSING)
                    wall_ms = round((time.monotonic() - started) * 1000)
                assert origin.calls.get(capability) == 2 and origin.observation is not None
                assert origin.observation["evidence_preserved"] == expected_success
                usage = settled_usage(api, base, admin, team, caller["token"]["id"], requests)
                print(json.dumps({"client": "codex", "task": task, "variant": output_variant, **origin.observation,
                                  "wall_ms": wall_ms, "tool_calls": 1, "task_success": expected_success,
                                  "usage": usage}))
            else:
                run_codex(codex, root, base, alias, token)
                assert origin.calls.get(capability) == 3, capability
                print(f"PASS {capability}: real Codex CLI streamed two executed tool calls and final text")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--codex", default="codex")
    parser.add_argument("--capability", choices=CAPABILITIES, action="append")
    parser.add_argument("--tool-output-variant", choices=VARIANTS)
    parser.add_argument("--task", choices=TASKS, help="task for --tool-output-variant (default: build-log)")
    args = parser.parse_args()
    if args.task and not args.tool_output_variant:
        parser.error("--task requires --tool-output-variant")
    if args.tool_output_variant and args.capability not in (None, ["responses"]):
        parser.error("--tool-output-variant requires the native stateless responses capability")
    capabilities = ("responses",) if args.tool_output_variant else args.capability or CAPABILITIES
    print(subprocess.check_output([args.codex, "--version"], text=True).strip(),
          file=sys.stderr if args.tool_output_variant else sys.stdout)
    verify(args.jar.resolve(), args.codex, capabilities, args.tool_output_variant, args.task or "build-log")

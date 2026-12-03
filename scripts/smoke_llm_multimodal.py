#!/usr/bin/env python3
"""Exercise typed chat content through the packaged JVM and real OpenAI SDK."""

import argparse
import base64
from contextlib import ExitStack
import json
import os
from pathlib import Path
import secrets
import socket
import tempfile
import threading
import time

from openai import OpenAI
from smoke_llm_openai_sdk import (
    Provider,
    ThreadingHTTPServer,
    api,
    expect_error,
    gateway,
    setup,
    wait_caller_snapshots,
)

PIXEL = (
    "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCA"
    "AAAC0lEQVR42mP8/x8AAwMCAO+aYl8AAAAASUVORK5CYII="
)


class VisionProvider(Provider):
    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.server.calls.append(
            (
                self.path,
                self.headers.get_all("Authorization") == ["Bearer " + self.server.key],
                body,
            )
        )
        if body.get("stream"):
            self.stream_reply("vision", body)
            return
        result = {
            "object": "chat.completion",
            "id": "vision-json",
            "created": 1,
            "model": "vendor-native",
            "choices": [
                {
                    "index": 0,
                    "finish_reason": "stop",
                    "message": {"role": "assistant", "content": "画像を受け取りました"},
                }
            ],
            "usage": {"prompt_tokens": 2, "completion_tokens": 3, "total_tokens": 5},
        }
        response = json.dumps(result, ensure_ascii=False).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(response)))
        self.end_headers()
        self.wfile.write(response)


def image(url, detail="auto"):
    return {"type": "image_url", "image_url": {"url": url, "detail": detail}}


def text(value):
    return {"type": "text", "text": value}


def verify(jar):
    settings = {
        "CLEVER_DB_DIALECT": "postgresql",
        "CLEVER_DB_URL": os.environ["CLEVER_TEST_POSTGRES_URL"],
        "CLEVER_DB_USER": os.environ["CLEVER_TEST_POSTGRES_USER"],
        "CLEVER_DB_PASSWORD": os.environ["CLEVER_TEST_POSTGRES_PASSWORD"],
        "CLEVER_JWT_SECRET": secrets.token_urlsafe(48),
        "CLEVER_ENCRYPTION_KEY": base64.b64encode(os.urandom(32)).decode(),
        "CLEVER_BOOTSTRAP_ADMIN_PASSWORD": secrets.token_urlsafe(32),
        "CLEVER_UPSTREAM_REQUEST_TIMEOUT_MS": "5000",
        "CLEVER_SNAPSHOT_REFRESH_INTERVAL_MS": "250",
    }
    with ExitStack() as stack:
        source = stack.enter_context(socket.socket())
        source.bind(("127.0.0.1", 0))
        source.listen()
        source.setblocking(False)
        url = f"https://127.0.0.1:{source.getsockname()[1]}/vision.png?sig=a%2Fb"
        upstream = stack.enter_context(
            ThreadingHTTPServer(("127.0.0.1", 0), VisionProvider)
        )
        upstream.key, upstream.calls = secrets.token_urlsafe(32), []
        threading.Thread(target=upstream.serve_forever, daemon=True).start()
        stack.callback(upstream.shutdown)

        def replica():
            root = Path(stack.enter_context(tempfile.TemporaryDirectory()))
            return stack.enter_context(gateway(jar, root, settings))[:2]

        first, admin = replica()
        second, _ = replica()
        token = setup(
            first, admin, f"http://127.0.0.1:{upstream.server_port}/v1", upstream.key
        )
        wait_caller_snapshots((first, second), token["access_token"], ("chat",))
        client = stack.enter_context(
            OpenAI(
                base_url=second + "/v1", api_key=token["access_token"], max_retries=0
            )
        )
        team = token["token"]["teams"][0]
        usage_path = f"/teams/{team}/llm/usage"

        def chat(messages, **kwargs):
            return client.chat.completions.create(
                model="chat", messages=messages, **kwargs
            )

        invalid = [
            ("user", [image("file:///tmp/a.png")]),
            ("user", [image("http://example.test/a.png")]),
            ("user", [image("data:image/png;base64,A===")]),
            ("user", [image(url, "invalid")]),
            ("user", [{"type": "image_url", "image_url": {"url": False}}]),
            ("user", [{"type": "input_audio", "input_audio": {}}]),
            ("assistant", [image(url)]),
            ("system", [image(url)]),
        ]
        for role, content in invalid:
            status, result = api(
                second,
                "POST",
                "/v1/chat/completions",
                {
                    "model": "chat",
                    "messages": [{"role": role, "content": content}],
                },
                token["access_token"],
            )
            assert status == 400 and result["error"]["param"] == "messages", status

        huge = [
            {
                "role": "user",
                "content": [image("data:image/png;base64," + "A" * 1_048_576)],
            }
        ]
        expect_error(lambda: chat(huge), 413, "request_too_large")
        expect_error(
            lambda: client.chat.completions.create(model="hidden", messages=[{"role": "user", "content": [image(url)]}]),
            403,
            "model_access_denied",
        )
        assert not upstream.calls
        status, usage = api(first, "GET", usage_path, bearer=admin)
        assert status == 200 and usage["attempts"] == 0

        messages = [
            {"role": "developer", "content": [text("画像を説明して")]},
            {
                "role": "user",
                "content": [text("看看图片"), image(url), image(PIXEL, "low")],
            },
        ]
        result = chat(messages)
        assert (
            result.model == "chat"
            and result.choices[0].message.content == "画像を受け取りました"
        )
        assert result.usage.total_tokens == 5

        with chat(
            messages, stream=True, stream_options={"include_usage": True}
        ) as stream:
            parts = list(stream)
        assert parts[0].model == "chat" and parts[0].choices[0].delta.content == "你好"
        assert parts[-1].usage.total_tokens == 5

        follow_up = [
            *messages,
            {
                "role": "assistant",
                "content": None,
                "tool_calls": [
                    {
                        "id": "call_0",
                        "type": "function",
                        "function": {"name": "lookup", "arguments": "{}"},
                    }
                ],
            },
            {"role": "tool", "tool_call_id": "call_0", "content": [text("東京")]},
        ]
        assert chat(follow_up).choices[0].message.content == "画像を受け取りました"
        assert len(upstream.calls) == 3
        observed = [body["messages"] for _, _, body in upstream.calls]
        assert observed == [messages, messages, follow_up]
        assert all(
            url_path == "/v1/chat/completions"
            and auth
            and body["model"] == "vendor-native"
            for url_path, auth, body in upstream.calls
        )
        try:
            connection, _ = source.accept()
        except BlockingIOError:
            pass
        else:
            connection.close()
            raise AssertionError("Gateway connected to the supplied image URL")

        for _ in range(100):
            status, usage = api(first, "GET", usage_path, bearer=admin)
            assert status == 200
            if usage["usage_states"]["pending"] == 0 and usage["tokens"]["total"] == 15:
                break
            time.sleep(0.05)
        assert (usage["requests"], usage["attempts"], usage["tokens"]["total"]) == (
            3,
            3,
            15,
        )
        print(
            "PASS two PostgreSQL-backed JVMs, ordered typed text/image content, JSON/SSE, tool history, "
            "zero invalid upstream calls or image-source connections, 3 attempts / 15 tokens"
        )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    verify(parser.parse_args().jar.resolve(strict=True))

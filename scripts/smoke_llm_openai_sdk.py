#!/usr/bin/env python3
"""Exercise a packaged Clever JVM server against a loopback provider using the OpenAI Python SDK."""

import argparse
import base64
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
import threading
import time
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen
from uuid import UUID

from openai import APIError, APIStatusError, OpenAI


class Provider(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    disable_nagle_algorithm = True

    def log_message(self, *args):
        pass

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.server.calls.append((self.path, self.headers, body))
        mode = body["messages"][-1]["content"]
        if body.get("stream"):
            self.stream_reply(mode, body)
            return
        reply = {
            "id": "chatcmpl-smoke", "object": "chat.completion", "created": 1,
            "model": "vendor-native", "choices": [{
                "index": 0, "finish_reason": "stop",
                "message": {"role": "assistant", "content": "你好, SDK"},
            }],
            "usage": {"prompt_tokens": 2, "completion_tokens": 3, "total_tokens": 5},
            "provider_internal": "private-metadata",
        }
        if mode == "missing-usage":
            reply.pop("usage")
        elif mode == "cached":
            reply["usage"]["prompt_tokens_details"] = {"cached_tokens": 1}
        status = {"rate-limit": 429, "invalid-key": 401, "redirect": 307}.get(mode, 200)
        raw = json.dumps(reply).encode() if status == 200 else b'{"error":"private diagnostic"}'
        if mode == "big":
            raw = b"x" * 8192
        if mode == "bad-json":
            raw = b'{"model":'
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("X-Provider-Private", "private-header")
        if mode == "redirect":
            self.send_header("Location", "/redirect-destination")
        self.end_headers()
        if mode == "slow":
            self.wfile.write(raw[:1])
            self.wfile.flush()
            time.sleep(2)
            raw = raw[1:]
        try:
            self.wfile.write(raw)
        except (BrokenPipeError, ConnectionResetError):
            pass


    def stream_reply(self, mode, body):
        assert self.headers.get("Accept") == "text/event-stream"
        assert body["stream_options"]["include_usage"] is True
        self.close_connection = True
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Connection", "close")
        self.end_headers()

        def chunk(choices, **extra):
            value = {"id": "chatcmpl-stream", "object": "chat.completion.chunk", "created": 1,
                     "model": "vendor-native", "choices": choices, **extra}
            return b"data: " + json.dumps(value, ensure_ascii=False).encode() + b"\r\n\r\n"

        first = chunk([{"index": 0, "delta": {"role": "assistant", "content": "你好"}, "finish_reason": None}])
        if mode == "role-only":
            first = chunk([{"index": 0, "delta": {"role": "assistant", "content": ""}, "finish_reason": None}])
            split = len(first) // 2
        else:
            split = first.index("你".encode()) + 1
        self.wfile.write(first[:split])
        self.wfile.flush()
        self.wfile.write(first[split:])
        self.wfile.flush()
        if mode == "gated":
            if not self.server.release_tail.wait(5):
                return
        if mode == "partial":
            return
        if mode == "abort":
            self.connection.settimeout(8)
            try:
                if self.connection.recv(1) == b"":
                    self.server.cancelled.set()
            except ConnectionResetError:
                self.server.cancelled.set()
            return
        self.wfile.write(chunk([{"index": 0, "delta": {}, "finish_reason": "stop"}]))
        if mode != "missing-usage":
            usage = {"prompt_tokens": 2, "completion_tokens": 3, "total_tokens": 5}
            if mode == "cached":
                usage["prompt_tokens_details"] = {"cached_tokens": 1}
            self.wfile.write(chunk([], usage=usage))
        if mode == "usage-before-eof":
            return
        self.wfile.write(b"data: [DONE]\n\n")


def api(base, method, path, data=None, bearer=None, *, include_headers=False, timeout_seconds=5):
    headers = {"Content-Type": "application/json"}
    if bearer:
        headers["Authorization"] = "Bearer " + bearer
    if data is not None and not isinstance(data, bytes):
        data = json.dumps(data).encode()
    request = Request(base + path, method=method, headers=headers, data=data)
    try:
        response = urlopen(request, timeout=timeout_seconds)
    except HTTPError as error:
        response = error
    with response:
        raw = response.read()
        result = json.loads(raw) if raw else None
        if include_headers:
            return response.status, result, {key.lower(): value for key, value in response.headers.items()}
        return response.status, result


@contextmanager
def gateway(jar, root, settings, *, installed=False, startup_timeout=40):
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        port = listener.getsockname()[1]
    base = f"http://127.0.0.1:{port}"
    password = secrets.token_urlsafe(32)
    env = {k: v for k, v in os.environ.items() if not k.startswith("CLEVER_")}
    env.update(
        CLEVER_HOST="127.0.0.1", CLEVER_PORT=str(port), CLEVER_HTTP3_ENABLED="false",
        CLEVER_DB_DIALECT="h2", CLEVER_DB_URL="jdbc:h2:mem:llm;MODE=MySQL;DATABASE_TO_LOWER=TRUE",
        CLEVER_DB_USER="sa", CLEVER_DB_PASSWORD="", CLEVER_JWT_SECRET=secrets.token_urlsafe(48),
        CLEVER_BOOTSTRAP_ADMIN_USERNAME="smoke", CLEVER_BOOTSTRAP_ADMIN_PASSWORD=password,
        CLEVER_ENCRYPTION_KEY=base64.b64encode(os.urandom(32)).decode(),
        CLEVER_UPSTREAM_ALLOWED_PRIVATE_HOSTS="127.0.0.1",
    )
    env.update(settings)
    password = env["CLEVER_BOOTSTRAP_ADMIN_PASSWORD"]
    java = str(Path(env["JAVA_HOME"]) / "bin/java") if env.get("JAVA_HOME") else "java"
    if installed:
        env.update(CLEVER_LOG_HOME=str(root / "logs" / "application"), CLEVER_JVM_XMS="128m", CLEVER_JVM_XMX="256m")
        command = [str(root / "bin" / "clever"), "run"]
    elif env["CLEVER_DB_DIALECT"] == "mysql" and env.get("CLEVER_MYSQL_DRIVER_JAR"):
        classpath = os.pathsep.join((str(jar), env["CLEVER_MYSQL_DRIVER_JAR"]))
        command = [java, "-Xmx256m", "-cp", classpath, "icu.funkye.clever.CleverApplication"]
    else:
        command = [java, "-Xmx256m", "-jar", str(jar)]
    with (root / "server.log").open("wb") as log:
        proc = subprocess.Popen(command, cwd=root, env=env, stdout=log, stderr=subprocess.STDOUT)
        try:
            deadline = time.monotonic() + startup_timeout
            while time.monotonic() < deadline:
                if proc.poll() is not None:
                    raise RuntimeError(f"Clever exited with status {proc.returncode}")
                try:
                    status, login = api(base, "POST", "/auth/login", {"username": "smoke", "password": password})
                except URLError:
                    time.sleep(0.15)
                    continue
                if status == 200:
                    break
                raise RuntimeError(f"Bootstrap login returned HTTP {status}")
            else:
                raise TimeoutError("Clever startup timed out")
            yield base, login["access_token"], proc
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=15)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()


def setup(base, session, endpoint, key, team_name="SDK smoke", *, before_token=None, token_name="sdk"):
    def create(path, payload):
        status, result = api(base, "POST", path, payload, session)
        assert status == 201, (path, status)
        return result

    team = create("/teams", {"name": team_name})["id"]
    llm = f"/teams/{team}/llm/"
    provider = create(llm + "providers", {"name": "loopback", "base_url": endpoint, "secret": key})
    def model(name):
        return create(llm + "models", {"name": name, "provider_id": provider["id"], "provider_model": "vendor-native"})["id"]

    allowed = model("chat")
    model("hidden")
    if before_token is not None:
        before_token(team, allowed)
    return create("/tokens", {"name": token_name, "team_id": team, "permissions": ["llm.invoke"],
                              "allowed_model_ids": [allowed]})


def wait_caller_snapshots(bases, bearer, expected_models=()):
    """Wait for the caller and its expected grants on every tested replica."""
    for base in dict.fromkeys(bases):
        deadline = time.monotonic() + 15
        while True:
            remaining = deadline - time.monotonic()
            assert remaining > 0, "caller snapshot probe deadline exceeded"
            status, result, headers = api(base, "GET", "/v1/models", bearer=bearer,
                                          include_headers=True, timeout_seconds=min(5, remaining))
            if status == 200 and set(expected_models) <= {item["id"] for item in result["data"]}:
                break
            assert (status in (200, 401, 503) or policy_changed_probe(status, result, headers)) \
                and time.monotonic() < deadline, (status, result, headers)
            time.sleep(0.1)


def wait_model_update(manage, bases, team, model_id, alias):
    """A newly issued grant can only be discovered in a snapshot taken after the model write."""
    probe = manage("POST", "/tokens", {
        "name": "probe-" + secrets.token_hex(6), "team_id": team, "permissions": ["llm.invoke"],
        "allowed_model_ids": [model_id],
    }, 201)
    wait_caller_snapshots(bases, probe["access_token"], (alias,))


def wait_caller_revoked(base, bearer):
    """Require two consecutive denials before the one-shot SDK rejection check."""
    deadline = time.monotonic() + 15
    observed = previous_denial = False
    while True:
        remaining = deadline - time.monotonic()
        assert remaining > 0, "caller revocation probe deadline exceeded"
        status, result, headers = api(base, "GET", "/v1/models", bearer=bearer,
                                      include_headers=True, timeout_seconds=min(5, remaining))
        remaining = deadline - time.monotonic()
        assert remaining > 0, "caller revocation probe deadline exceeded"
        if status == 401:
            if previous_denial:
                return
            observed = True
        else:
            # A successful discovery after a denial is a regression, even across a publication.
            conflict = policy_changed_probe(status, result, headers) and set(result) == {"error"}
            assert (status == 200 and not observed) or status == 503 or conflict, status
        previous_denial = status == 401
        # Sample across the 250 ms refresh interval used by the two-replica fixtures.
        # Only model discovery is repeated. Never replay an upgrade or write.
        time.sleep(min(remaining, 0.25 if previous_denial else 0.1))


def policy_changed_probe(status, result, headers):
    """A later read-only model discovery probe is safe; never replay a write on this response."""
    error = result.get("error") if isinstance(result, dict) else None
    return (status == 409 and isinstance(result, dict)
            and isinstance(error, dict) and set(error) == {"code", "outcome", "retryable"}
            and error.get("code") == "policy_changed" and error.get("outcome") == "unknown"
            and error.get("retryable") is False
            and headers.get("x-should-retry") == "false")


def expect_error(action, status, code):
    try:
        action()
    except APIStatusError as exc:
        assert exc.status_code == status, (exc.status_code, code)
        detail = exc.response.json()["error"]
        assert detail["code"] == code and set(detail) == {"type", "code", "param", "message"}
        assert "private diagnostic" not in exc.response.text
        assert "x-provider-private" not in exc.response.headers
    else:
        raise AssertionError(f"Expected {status} {code}")


def wait_attempt_diagnostics(base, session, root, request_id, expected_attempts):
    """Wait for durable attempt settlement using only read-only management requests."""
    assert str(UUID(request_id)) == request_id
    path = root + "usage/attempts?request_id=" + request_id
    deadline = time.monotonic() + 20
    while True:
        status, diagnostics = api(base, "GET", path, bearer=session)
        assert status == 200 and diagnostics["request_id"] == request_id
        attempts = diagnostics["attempts"]
        assert len(attempts) <= expected_attempts, attempts
        if len(attempts) == expected_attempts and all(row["outcome"] != "pending" for row in attempts):
            return attempts
        if time.monotonic() >= deadline:
            raise TimeoutError(f"Attempt diagnostics did not settle: {diagnostics}")
        time.sleep(0.05)


def attempt_diagnostics(base, session, team, request_id):
    first, = wait_attempt_diagnostics(base, session, f"/teams/{team}/llm/", request_id, 1)
    assert first["outcome"] == "success"
    assert first["attempt"] == 1 and first["operation"] == "chat"
    assert first["alias"] == "chat" and first["provider_model"] == "vendor-native"
    assert first["first_content_ns"] > 0 and first["fallback"] is False
    return first


def exercise(jar):
    with ThreadingHTTPServer(("127.0.0.1", 0), Provider) as upstream, tempfile.TemporaryDirectory() as root:
        upstream.calls = []
        upstream.release_tail = threading.Event()
        upstream.cancelled = threading.Event()
        thread = threading.Thread(target=upstream.serve_forever, daemon=True)
        thread.start()
        try:
            settings = {"CLEVER_UPSTREAM_REQUEST_TIMEOUT_MS": "700", "CLEVER_UPSTREAM_MAX_RESPONSE_BYTES": "4096"}
            with gateway(jar, Path(root), settings) as (base, session, _):
                key = secrets.token_urlsafe(32)
                token = setup(base, session, f"http://127.0.0.1:{upstream.server_port}/tenant/v1/", key)
                wait_caller_snapshots((base,), token["access_token"], ("chat",))
                status, error = api(base, "POST", "/v1/chat/completions", {"unsupported": True})
                assert status == 401 and error["error"]["code"] == "invalid_api_key"
                with OpenAI(base_url=base + "/v1", api_key=token["access_token"], max_retries=0) as client:
                    def chat(content, model="chat", *, raw=False, **kwargs):
                        completion = client.chat.completions
                        response = completion.with_raw_response if raw else completion
                        return response.create(model=model, messages=[{"role": "user", "content": content}], **kwargs)
                    models = client.models.list()
                    assert [entry.id for entry in models.data] == ["chat"]
                    reply_raw = chat("hello", raw=True, temperature=0.25, max_completion_tokens=8, stop=["END"], stream=False,
                                     extra_headers={"X-Caller-Private": "private", "Cookie": "private"})
                    reply = reply_raw.parse()
                    team, = token["token"]["teams"]
                    request_id = reply_raw.headers["x-clever-request-id"]
                    diagnostic = attempt_diagnostics(base, session, team, request_id)
                    assert diagnostic["streaming"] is False and diagnostic["tokens"]["total"] == 5
                    assert reply.model == "chat" and reply.choices[0].message.content == "你好, SDK"
                    assert reply.usage.total_tokens == 5 and reply.choices[0].finish_reason == "stop"
                    assert "provider_internal" not in reply.model_dump() and len(upstream.calls) == 1
                    path, headers, payload = upstream.calls[0]
                    assert path == "/tenant/v1/chat/completions" and headers.get_all("Authorization") == ["Bearer " + key]
                    assert "Cookie" not in headers and "X-Caller-Private" not in headers
                    assert payload["model"] == "vendor-native" and payload["temperature"] == 0.25
                    assert payload["max_completion_tokens"] == 8 and payload["stop"] == ["END"]
                    expect_error(lambda: chat("denied", model="hidden"), 403, "model_access_denied")
                    expect_error(lambda: chat("stream", stream=False, stream_options={"include_usage": True}), 400, "invalid_request")
                    expect_error(lambda: chat("tools", extra_body={"unsupported": True}), 400, "invalid_request")
                    expect_error(lambda: chat("x" * (1024 * 1024)), 413, "request_too_large")
                    for invalid in (b'{"model":"chat","model":"hidden"}', b'{}{}',
                                    b'{"model":"chat","messages":[{"role":"user","content":"\xff"}]}'):
                        status, error = api(base, "POST", "/v1/chat/completions", invalid, token["access_token"])
                        assert status == 400 and error["error"]["code"] == "invalid_request"
                    assert len(upstream.calls) == 1
                    for mode, status, code in [
                        ("invalid-key", 502, "upstream_error"), ("redirect", 502, "upstream_error"),
                        ("rate-limit", 429, "upstream_rate_limit"), ("bad-json", 502, "upstream_error"),
                        ("big", 502, "upstream_response_too_large"), ("slow", 504, "upstream_timeout"),
                    ]:
                        expect_error(lambda: chat(mode), status, code)
                    assert len(upstream.calls) == 7
                    with client.chat.completions.with_streaming_response.create(
                        model="chat", messages=[{"role": "user", "content": "gated"}],
                        stream=True, stream_options={"include_usage": True},
                    ) as raw:
                        streaming_id = raw.headers["x-clever-request-id"]
                        assert streaming_id != request_id
                        with raw.parse() as stream:
                            try:
                                first = next(stream)
                                assert first.model == "chat" and first.choices[0].delta.content == "你好"
                            finally:
                                upstream.release_tail.set()
                            finish, usage = list(stream)
                            assert finish.choices[0].finish_reason == "stop"
                            assert usage.choices == [] and usage.usage.total_tokens == 5
                    diagnostic = attempt_diagnostics(base, session, team, streaming_id)
                    assert diagnostic["streaming"] is True and diagnostic["tokens"]["total"] == 5
                    with chat("hidden-usage", stream=True, stream_options={"include_usage": False}) as stream:
                        chunks = list(stream)
                        assert len(chunks) == 2 and all(chunk.usage is None for chunk in chunks)
                    with chat("partial", stream=True) as stream:
                        assert next(stream).choices[0].delta.content == "你好"
                        try:
                            list(stream)
                        except APIError as exc:
                            assert exc.code == "upstream_error"
                        else:
                            raise AssertionError("Missing terminal marker accepted")
                    with chat("abort", stream=True) as stream:
                        assert next(stream).choices[0].delta.content == "你好"
                    assert upstream.cancelled.wait(1), "provider did not observe client disconnect"
                    status, _ = api(base, "DELETE", "/tokens/" + token["token"]["id"], bearer=session)
                    assert status == 204
                    wait_caller_revoked(base, token["access_token"])
                    expect_error(client.models.list, 401, "invalid_api_key")
                    expect_error(lambda: chat("revoked"), 401, "invalid_api_key")
                    assert len(upstream.calls) == 11
        finally:
            upstream.shutdown()
            thread.join()
    print("OpenAI SDK smoke passed: discovery, completion, authorization, header isolation, size limits, timeout, provider errors, incremental SSE, final usage, request-to-attempt diagnostics and disconnect.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    exercise(parser.parse_args().jar.resolve(strict=True))

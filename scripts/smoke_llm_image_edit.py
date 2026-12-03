"""Verify multipart image editing against a packaged JVM with the OpenAI Python SDK."""

import argparse
from base64 import b64decode, b64encode
from email import policy
from email.parser import BytesParser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
from queue import Queue
from struct import pack
from tempfile import TemporaryDirectory
from threading import Thread
from zlib import compress, crc32

import httpx
from openai import APIStatusError, OpenAI

from smoke_llm_openai_sdk import api, expect_error, gateway, wait_caller_snapshots


PATH = "/v1/images/edits"


def png(pixel):
    def chunk(kind, data):
        block = kind + data
        return pack(">I", len(data)) + block + pack(">I", crc32(block))

    return (
        b"\x89PNG\r\n\x1a\n"
        + chunk(b"IHDR", pack(">2I5B", 1, 1, 8, 6, 0, 0, 0))
        + chunk(b"IDAT", compress(b"\x00" + bytes(pixel)))
        + chunk(b"IEND", b"")
    )


FRONT = ("front.png", png((32, 150, 250, 255)), "image/png")
SIDE = ("side.png", png((190, 113, 28, 255)), "image/png")
MASK = ("mask.png", png((0, 0, 0, 0)), "image/png")
EDITED = png((60, 215, 110, 255))


class Provider(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def do_POST(self):
        content_type, = self.headers.get_all("Content-Type")
        content = self.rfile.read(int(self.headers["Content-Length"]))
        message = BytesParser(policy=policy.default).parsebytes(
            b"Content-Type: " + content_type.encode("ascii") + b"\r\n\r\n" + content
        )
        parts = list(message.iter_parts())
        fields = {
            part.get_param("name", header="content-disposition"): part.get_payload(decode=True).decode("utf-8")
            for part in parts if part.get_filename() is None
        }
        files = [
            (part.get_param("name", header="content-disposition"), part.get_filename(),
             part.get_payload(decode=True), part.get_content_type())
            for part in parts if part.get_filename() is not None
        ]
        self.server.calls.put((self.path, self.headers, content, fields, files))
        if fields["prompt"] == "retry" and self.path.startswith("/primary/"):
            self.reply(429, {"error": "private diagnostic"})
            return
        encoded = b64encode(EDITED).decode("ascii")
        if fields["prompt"] == "bad-provider-image":
            encoded = "private diagnostic"
        elif fields["prompt"] == "oversized-provider-image":
            encoded += "A" * 16384
        reply = {"created": 17, "data": [{"b64_json": encoded}], "provider_private": "private diagnostic"}
        if fields["prompt"] != "omit-usage":
            reply["usage"] = {"input_tokens": 30, "output_tokens": 12, "total_tokens": 42,
                              "input_tokens_details": {"image_tokens": 23, "text_tokens": 7}}
        self.reply(200, reply)

    def reply(self, status, payload):
        body = json.dumps(payload).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("X-Provider-Private", "private diagnostic")
        oversized = len(body) > 16384
        if oversized:
            self.send_header("Connection", "close")
        self.end_headers()
        try:
            self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError):
            if not oversized:
                raise


def setup(base, session, endpoint):
    def manage(method, path, body, expected):
        status, payload = api(base, method, path, body, session)
        assert status == expected, (path, status, payload)
        return payload

    team = manage("POST", "/teams", {"name": "image edit smoke"}, 201)["id"]
    root = f"/teams/{team}/llm/"
    providers = {
        name: manage("POST", root + "providers", {
            "name": name, "base_url": f"{endpoint}/{name}/v1", "secret": f"{name}-private-key"
        }, 201)["id"]
        for name in ("primary", "backup")
    }
    models = {
        name: manage("POST", root + "models", {
            "name": name, "provider_id": providers["primary"], "provider_model": "primary-" + name,
            "capability": capability,
        }, 201)["id"]
        for name, capability in (("editor", "image_editing"), ("hidden", "image_editing"),
                                 ("generator", "image_generation"))
    }
    manage("PUT", root + f"models/{models['editor']}/fallbacks", {
        "version": 0, "targets": [{"provider_id": providers["backup"], "provider_model": "backup-editor"}],
    }, 200)
    token = manage("POST", "/tokens", {
        "name": "image-sdk", "team_id": team, "permissions": ["llm.invoke"],
        "allowed_model_ids": [models["editor"], models["generator"]],
    }, 201)["access_token"]
    return root, token


def check_call(server, inbound, provider, expected_files):
    path, headers, body, fields, files = server.calls.get(timeout=3)
    assert path == f"/{provider}{PATH}"
    assert headers.get_all("Authorization") == [f"Bearer {provider}-private-key"]
    assert headers.get_all("Content-Type") == [inbound[0]]
    assert not headers.get_all("X-Caller-Private")
    assert fields["model"] == f"{provider}-editor"
    assert files == expected_files
    part = b'name="model"\r\n\r\neditor\r\n'
    assert inbound[1].count(part) == 1
    assert body == inbound[1].replace(part, f'name="model"\r\n\r\n{provider}-editor\r\n'.encode(), 1)


def run(jar):
    with ThreadingHTTPServer(("127.0.0.1", 0), Provider) as server, TemporaryDirectory() as tmp:
        server.calls = Queue()
        worker = Thread(target=server.serve_forever, daemon=True)
        worker.start()
        try:
            settings = {
        "CLEVER_SNAPSHOT_REFRESH_INTERVAL_MS": "250",
                "CLEVER_MAX_REQUEST_BYTES": "2097152",
                "CLEVER_UPSTREAM_REQUEST_TIMEOUT_MS": "5000",
                "CLEVER_UPSTREAM_MAX_RESPONSE_BYTES": "16384",
            }
            with gateway(jar, Path(tmp), settings) as (base, session, _):
                root, token = setup(base, session, f"http://127.0.0.1:{server.server_port}")
                wait_caller_snapshots((base,), token, ("editor", "generator"))
                captured = []

                def capture(request):
                    captured.append((request.headers["content-type"], request.read()))

                hooks = {"request": [capture]}
                with OpenAI(base_url=base + "/v1", api_key=token, max_retries=0,
                            http_client=httpx.Client(event_hooks=hooks)) as client:
                    edit = client.images.edit
                    expect_error(lambda: edit(model="hidden", prompt="draw", image=FRONT), 403, "model_access_denied")
                    expect_error(lambda: edit(model="generator", prompt="draw", image=FRONT), 403, "model_access_denied")
                    expect_error(lambda: edit(model="editor", prompt="draw", image=FRONT, stream=True),
                                 400, "invalid_request")
                    expect_error(lambda: edit(model="editor", prompt="draw", image=("bad.png", b"bad", "image/png")),
                                 400, "invalid_request")
                    expect_error(lambda: edit(model="editor", prompt="draw", image=[FRONT] * 5),
                                 400, "invalid_request")
                    oversized = ("large.png", FRONT[1] + bytes(2 * 1024 * 1024), "image/png")
                    try:
                        edit(model="editor", prompt="draw", image=oversized)
                    except APIStatusError as failure:
                        assert failure.status_code == 413
                    else:
                        raise AssertionError("The gateway accepted a form over its aggregate limit")
                    assert server.calls.empty()

                    raw = client.images.with_raw_response.edit(
                        model="editor", prompt="青い自転車", image=[FRONT, SIDE], mask=MASK,
                        output_format="png", size="1024x1024", extra_headers={"X-Caller-Private": "private"}
                    )
                    result = raw.parse()
                    assert raw.headers["content-type"].startswith("application/json")
                    assert "x-provider-private" not in raw.headers
                    assert b64decode(result.data[0].b64_json, validate=True) == EDITED
                    assert result.usage.total_tokens == 42 and result.usage.input_tokens_details.image_tokens == 23
                    check_call(server, captured[-1], "primary", [("image[]", *FRONT), ("image[]", *SIDE), ("mask", *MASK)])

                    raw = client.images.with_raw_response.edit(model="editor", prompt="retry", image=FRONT)
                    assert b64decode(raw.parse().data[0].b64_json, validate=True) == EDITED
                    for provider in ("primary", "backup"):
                        check_call(server, captured[-1], provider, [("image", *FRONT)])
                    request_id = raw.headers["x-clever-request-id"]
                    status, diagnostics = api(base, "GET", root + "usage/attempts?request_id=" + request_id, bearer=session)
                    assert status == 200
                    first, fallback = diagnostics["attempts"]
                    assert first["outcome"] == "upstream_error" and first["fallback"] is False
                    assert fallback["outcome"] == "success" and fallback["fallback"] is True
                    assert fallback["tokens"]["total"] == 42

                    assert edit(model="editor", prompt="omit-usage", image=FRONT).usage is None
                    check_call(server, captured[-1], "primary", [("image", *FRONT)])
                    expect_error(lambda: edit(model="editor", prompt="bad-provider-image", image=FRONT),
                                 502, "upstream_error")
                    check_call(server, captured[-1], "primary", [("image", *FRONT)])
                    expect_error(lambda: edit(model="editor", prompt="oversized-provider-image", image=FRONT),
                                 502, "upstream_response_too_large")
                    check_call(server, captured[-1], "primary", [("image", *FRONT)])
                    assert server.calls.empty()
        finally:
            server.shutdown()
            worker.join()
    print("PASS OpenAI SDK image edits preserve ordered source files, mask, provider credentials and exact wire bytes")
    print("PASS image edits enforce grants and multipart shape, sanitize provider errors and account for fallback")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    run(parser.parse_args().jar.resolve())

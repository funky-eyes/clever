#!/usr/bin/env python3
"""Exercise audio transcription and translation through the packaged JVM and OpenAI Python SDK."""

import argparse
from contextlib import contextmanager
from email import policy
from email.parser import BytesParser
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from io import BytesIO
import json
from pathlib import Path
from queue import Queue
import socket
import tempfile
import threading
import time
from urllib.parse import urlsplit
import wave

from openai import APIStatusError, OpenAI

from smoke_llm_openai_sdk import api, gateway, wait_attempt_diagnostics, wait_caller_snapshots

TRANSCRIPTION = "/v1/audio/transcriptions"
TRANSLATION = "/v1/audio/translations"
WAV = "Voix échantillon.wav"
MP3 = "dialogue.mp3"
UPSTREAM_TIMEOUT_SECONDS = 5


def wav_bytes():
    buffer = BytesIO()
    with wave.open(buffer, "wb") as output:
        output.setparams((1, 2, 8000, 0, "NONE", "not compressed"))
        output.writeframes(b"\x00\x00" * 160)
    return buffer.getvalue()


class Provider(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def do_POST(self):
        content_type, = self.headers.get_all("Content-Type")
        content = self.rfile.read(int(self.headers["Content-Length"]))
        message = BytesParser(policy=policy.default).parsebytes(
            b"Content-Type: " + content_type.encode("ascii") + b"\r\n\r\n" + content)
        parts = list(message.iter_parts())
        fields = {
            part.get_param("name", header="content-disposition"): part.get_payload(decode=True).decode("utf-8")
            for part in parts if part.get_filename() is None
        }
        self.server.calls.put((self.path, self.headers, content, fields, self.connection))
        if fields.get("prompt") == "abort":
            self.server.started.set()
            self.connection.settimeout(UPSTREAM_TIMEOUT_SECONDS + 1)
            try:
                if not self.connection.recv(1):
                    self.server.aborted.set()
            except ConnectionResetError:
                self.server.aborted.set()
            except TimeoutError:
                pass
            self.close_connection = True
            return
        if fields.get("prompt") == "retry" and self.path.startswith("/primary/"):
            self.reply(429, "application/json", b'{"internal":"private-provider-error"}')
        elif self.path.endswith("translations"):
            self.reply(200, "text/plain; charset=utf-8", b"WEBVTT\n\n00:00.000 --> 00:01.000\nEnglish\n")
        elif fields.get("stream") == "true":
            assert self.headers.get_all("Accept") == ["text/event-stream"]
            delta = b'data: {"type":"transcript.text.delta","delta":"bon"}\n\n'
            done = (b'data: {"type":"transcript.text.done","text":"bonjour","usage":{"type":"tokens",'
                    b'"input_tokens":7,"output_tokens":3,"total_tokens":10}}\n\n')
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Content-Length", str(len(delta) + len(done)))
            self.end_headers()
            self.wfile.write(delta)
            self.wfile.flush()
            # A buffering gateway cannot deliver the first SDK event before this deadline.
            if not self.server.release_transcript.wait(UPSTREAM_TIMEOUT_SECONDS):
                self.close_connection = True
                return
            self.wfile.write(done)
        elif fields.get("response_format") == "verbose_json":
            self.reply(200, "application/json", b'{"text":"bonjour","language":"french","duration":0.02,'
                       b'"words":[],"segments":[],"usage":{"type":"duration","seconds":1}}')
        else:
            self.reply(200, "application/json", b'{"text":"bonjour","usage":{"type":"tokens","input_tokens":7,'
                       b'"output_tokens":3,"total_tokens":10}}')

    def reply(self, status, media, body):
        self.send_response(status)
        self.send_header("Content-Type", media)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


@contextmanager
def provider():
    with ThreadingHTTPServer(("127.0.0.1", 0), Provider) as server:
        server.calls = Queue()
        server.release_transcript = threading.Event()
        server.started = threading.Event()
        server.aborted = threading.Event()
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server
        finally:
            server.shutdown()
            thread.join()


def configure(base, session, endpoint):
    def manage(method, path, body, expected):
        status, result = api(base, method, path, body, session)
        assert status == expected, (path, status, result)
        return result

    team = manage("POST", "/teams", {"name": "audio upload smoke"}, 201)["id"]
    root = f"/teams/{team}/llm/"
    providers = {}
    for name in ("primary", "backup"):
        providers[name] = manage("POST", root + "providers", {
            "name": name, "base_url": f"{endpoint}/{name}/v1", "secret": f"{name}-test-private"
        }, 201)["id"]
    models = {}
    for name, capability, wire in (
        ("transcribe", "transcription", "vendor-transcribe"),
        ("translate", "translation", "vendor-translate"),
        ("restricted", "transcription", "vendor-hidden"),
    ):
        models[name] = manage("POST", root + "models", {
            "name": name, "provider_id": providers["primary"], "provider_model": wire, "capability": capability
        }, 201)["id"]
    manage("PUT", root + "models/" + models["transcribe"] + "/fallbacks", {
        "version": 0, "targets": [{"provider_id": providers["backup"], "provider_model": "backup-transcribe"}],
    }, 200)
    token = manage("POST", "/tokens", {
        "name": "audio sdk", "team_id": team, "permissions": ["llm.invoke"],
        "allowed_model_ids": [models["transcribe"], models["translate"]],
    }, 201)["access_token"]
    return root, token, models


def check_call(server, path, wire, filename, media, encoded):
    actual, headers, body, fields, connection = server.calls.get(timeout=3)
    assert actual == path and fields["model"] == wire, (actual, wire)
    name = path.split("/")[1]
    assert headers.get_all("Authorization") == [f"Bearer {name}-test-private"]
    assert not headers.get_all("X-Caller-Private")
    assert b'filename="' + filename.encode() + b'"\r\nContent-Type: ' + media.encode() + b"\r\n\r\n" + encoded in body
    return fields, body, connection


def expect_status(status, action):
    try:
        action()
    except APIStatusError as failure:
        assert failure.status_code == status, (failure.status_code, status)
        assert "private-provider-error" not in failure.response.text
    else:
        raise AssertionError(f"Expected HTTP {status}")


def raw_post(base, path, token, filename, mime, fields, data):
    boundary = "CleverAudioSmoke"
    body = b"".join(
        f'--{boundary}\r\nContent-Disposition: form-data; name="{name}"\r\n\r\n{value}\r\n'.encode()
        for name, value in fields.items())
    body += (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{filename}"\r\n'
             f'Content-Type: {mime}\r\n\r\n').encode() + data + f"\r\n--{boundary}--\r\n".encode()
    destination = urlsplit(base)
    connection = HTTPConnection(destination.hostname, destination.port, timeout=5)
    connection.request("POST", path, body, {
        "Authorization": f"Bearer {token}", "Content-Type": f"multipart/form-data; boundary={boundary}"
    })
    return connection


def exercise(jar):
    wav = wav_bytes()
    mp3 = (b"\xff\xfb\x90\x64" + bytes(413)) * 3
    settings = {
        "CLEVER_SNAPSHOT_REFRESH_INTERVAL_MS": "250",
        "CLEVER_MAX_REQUEST_BYTES": "2097152",
        "CLEVER_UPSTREAM_REQUEST_TIMEOUT_MS": str(UPSTREAM_TIMEOUT_SECONDS * 1000),
    }
    with provider() as upstream, tempfile.TemporaryDirectory() as root:
        with gateway(jar, Path(root), settings) as (base, session, _):
            root_path, token, models = configure(base, session, f"http://127.0.0.1:{upstream.server_port}")
            wait_caller_snapshots((base,), token, ("transcribe", "translate"))
            with OpenAI(base_url=base + "/v1", api_key=token, max_retries=0) as client:
                audio = client.audio.transcriptions
                result = audio.create(
                    model="transcribe", file=(WAV, wav, "audio/wav"), language="fr",
                    response_format="verbose_json", timestamp_granularities=["word", "segment"],
                    extra_headers={"X-Caller-Private": "private"},
                )
                assert result.text == "bonjour" and result.duration == 0.02
                fields, body, _ = check_call(upstream, "/primary" + TRANSCRIPTION, "vendor-transcribe", WAV, "audio/wav", wav)
                assert fields["language"] == "fr"
                assert body.count(b'name="timestamp_granularities[]"') == 2

                result = client.audio.translations.with_raw_response.create(
                    model="translate", file=(MP3, mp3, "audio/mpeg"), response_format="vtt"
                )
                assert result.headers["content-type"].startswith("text/vtt")
                assert "WEBVTT" in result.text and "English" in result.text
                check_call(upstream, "/primary" + TRANSLATION, "vendor-translate", MP3, "audio/mpeg", mp3)

                forbidden_upload = (WAV, wav, "audio/wav")
                expect_status(403, lambda: audio.create(model="restricted", file=forbidden_upload))
                expect_status(403, lambda: audio.create(model="translate", file=forbidden_upload))
                expect_status(415, lambda: audio.create(model="transcribe", file=(WAV, b"fake", "audio/wav")))
                expect_status(400, lambda: audio.create(
                    model="transcribe", file=forbidden_upload, stream=True, response_format="verbose_json"
                ))
                expect_status(413, lambda: audio.create(model="transcribe", file=(WAV, wav + bytes(2_097_152), "audio/wav")))
                assert upstream.calls.empty()

                with audio.with_streaming_response.create(
                    model="transcribe", file=(WAV, wav, "audio/wav"), stream=True
                ) as raw:
                    streaming_id = raw.headers["x-clever-request-id"]
                    assert raw.headers["content-type"].startswith("text/event-stream")
                    with raw.parse() as stream:
                        try:
                            first = next(stream)
                            assert first.type == "transcript.text.delta" and first.delta == "bon"
                        finally:
                            upstream.release_transcript.set()
                        final, = list(stream)
                        assert final.type == "transcript.text.done" and final.text == "bonjour"
                        assert final.usage.total_tokens == 10
                fields, _, _ = check_call(
                    upstream, "/primary" + TRANSCRIPTION, "vendor-transcribe", WAV, "audio/wav", wav
                )
                assert fields["stream"] == "true"
                attempt, = wait_attempt_diagnostics(base, session, root_path, streaming_id, 1)
                assert attempt["outcome"] == "success" and attempt["streaming"] is True
                assert attempt["tokens"]["total"] == 10 and attempt["fallback"] is False

                raw = audio.with_raw_response.create(model="transcribe", file=forbidden_upload, prompt="retry")
                assert raw.parse().text == "bonjour"
                check_call(upstream, "/primary" + TRANSCRIPTION, "vendor-transcribe", WAV, "audio/wav", wav)
                _, _, warm_connection = check_call(
                    upstream, "/backup" + TRANSCRIPTION, "backup-transcribe", WAV, "audio/wav", wav)
                request_id = raw.headers["x-clever-request-id"]
                primary, fallback = wait_attempt_diagnostics(base, session, root_path, request_id, 2)
                assert primary["outcome"] == "upstream_error" and primary["fallback"] is False
                assert fallback["outcome"] == "success" and fallback["fallback"] is True
                assert fallback["tokens"]["total"] == 10

            connection = raw_post(base, TRANSCRIPTION, token, WAV, "audio/wav",
                                  {"model": "transcribe", "prompt": "abort"}, wav)
            try:
                assert upstream.started.wait(2), "upstream never received cancellable attempt"
                _, _, cancelled_connection = check_call(
                    upstream, "/primary" + TRANSCRIPTION, "vendor-transcribe", WAV, "audio/wav", wav)
                assert cancelled_connection is warm_connection, "cancellation must exercise a reused upstream connection"
                connection.sock.shutdown(socket.SHUT_RDWR)
            finally:
                connection.close()
            assert upstream.aborted.wait(2), "provider connection stayed open after client cancellation"
            assert upstream.calls.empty()
            deadline = time.monotonic() + 3
            while time.monotonic() < deadline:
                status, report = api(base, "GET", root_path + "usage?model_id=" + models["transcribe"], bearer=session)
                if status == 200 and report["outcomes"]["client_closed"] == 1:
                    break
                time.sleep(0.025)
            else:
                raise AssertionError("Cancelled upload attempt did not settle as client_closed")

    print("PASS OpenAI SDK audio transcription/translation, incremental SSE, exact multipart metadata, media and scope errors, "
          "fallback, usage and cancellation of a reused provider connection before its deadline")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    exercise(parser.parse_args().jar.resolve(strict=True))

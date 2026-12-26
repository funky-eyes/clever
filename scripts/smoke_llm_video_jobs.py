#!/usr/bin/env python3
"""Verify the OpenAI video SDK against a disposable video provider and separate TLS asset server."""

import argparse
import base64
from contextlib import ExitStack
from pathlib import Path
import json
import os
import secrets
import shutil
import ssl
import subprocess
import tempfile
import time

import httpx
from openai import APIConnectionError, APIStatusError, OpenAI

from smoke_llm_batch_jobs import start_provider
from smoke_llm_files import Provider as HttpFixture
from smoke_llm_openai_sdk import api, gateway, policy_changed_probe, wait_caller_snapshots


MP4 = bytes.fromhex("00000018667479706d703432000000006d70343269736f6d")
LIMIT = 65536
MODEL = "cogvideox-3"
API = "/api/paas/v4"
AUTH_HEADERS = ("Authorization", "Cookie", "X-Caller-Private", "X-Runway-Version")


class Provider(HttpFixture):
    def do_POST(self):
        if not self.authorized() or self.path != API + "/videos/generations":
            self.reply(403, {})
            return
        payload = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        assert set(payload) == {"model", "prompt", "duration", "size", "request_id"}
        assert payload["model"] == MODEL
        key = "native-" + secrets.token_hex(12)
        self.server.jobs[key] = dict(model=MODEL, task_status="PROCESSING",
                                     request_id=payload["request_id"], id=key)
        self.server.submissions.append(payload)
        self.reply(200, self.server.jobs[key])

    def do_GET(self):
        if not self.authorized() or not self.path.startswith(API + "/async-result/"):
            self.reply(403, {})
            return
        response = self.server.jobs.get(self.path.rsplit("/", 1)[1])
        if response is None:
            self.reply(404, {})
        else:
            # The documented Z.AI status shape can omit the native ID.
            self.reply(200, {key: value for key, value in response.items() if key != "id"})


class RunwayProvider(HttpFixture):
    def versioned(self):
        return self.authorized() and self.headers.get_all("X-Runway-Version") == ["2024-11-06"]

    def do_POST(self):
        if not self.versioned() or self.path != "/v1/text_to_video":
            self.reply(403, {})
            return
        payload = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        assert set(payload) == {"model", "promptText", "duration", "ratio"}
        assert payload["model"] == "gen4.5" and payload["ratio"] == "1280:720"
        key = "native-" + secrets.token_hex(12)
        self.server.jobs[key] = {"id": key, "status": "RUNNING", "progress": 0.5}
        self.server.submissions.append(payload)
        self.reply(200, {"id": key})

    def do_GET(self):
        if not self.versioned() or not self.path.startswith("/v1/tasks/"):
            self.reply(403, {})
            return
        task = self.server.jobs.get(self.path.rsplit("/", 1)[1])
        if task is None:
            self.reply(404, {})
        else:
            self.reply(200, task)


class Asset(HttpFixture):
    def do_GET(self):
        self.server.calls.append((self.command, self.path))
        if any(self.headers.get_all(name) for name in AUTH_HEADERS):
            self.server.credentials_forwarded = True
            self.reply(403, {})
            return
        mode = self.path.split("/", 2)[1]
        if mode == "large":
            self.send_response(200)
            self.send_header("Content-Type", "video/mp4")
            self.send_header("Content-Length", str(LIMIT + 1))
            self.end_headers()
        elif mode == "redirect":
            self.send_response(302)
            self.send_header("Location", "/ok/asset.mp4")
            self.send_header("Content-Length", "0")
            self.end_headers()
        elif mode in ("slow", "unbounded", "chunked"):
            self.send_response(200)
            self.send_header("Content-Type", "video/mp4")
            self.send_header("Transfer-Encoding", "chunked")
            self.end_headers()
            if mode == "unbounded":
                chunks = [MP4] + [bytes(8192)] * 9
            else:
                chunks = [MP4]
            try:
                for chunk in chunks:
                    self.wfile.write(f"{len(chunk):x}\r\n".encode() + chunk + b"\r\n")
                self.wfile.flush()
                if mode == "slow":
                    self.connection.settimeout(8)
                    if self.connection.recv(1) == b"":
                        self.server.cancelled.set()
                    self.close_connection = True
                else:
                    self.wfile.write(b"0\r\n\r\n")
            except (BrokenPipeError, ConnectionResetError, ssl.SSLEOFError):
                if mode == "slow":
                    self.server.cancelled.set()
                self.close_connection = True
        elif mode == "invalid_type":
            self.reply(200, MP4, "application/octet-stream")
        else:
            self.reply(200, MP4, "video/mp4")


def cert_files(directory):
    cert, key, trust = (directory / name for name in ("cert.pem", "key.pem", "fixture.p12"))
    java_home = Path(os.environ["JAVA_HOME"])
    commands = (
        ["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
         "-subj", "/CN=127.0.0.1", "-addext", "subjectAltName=IP:127.0.0.1", "-keyout", key, "-out", cert],
        [java_home / "bin/keytool", "-importcert", "-noprompt", "-alias", "video-fixture", "-file", cert,
         "-storetype", "PKCS12", "-keystore", trust, "-storepass", "fixture-only"],
    )
    for command in commands:
        subprocess.run(command, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    return cert, key, trust


def expect_error(action, status, code=None):
    try:
        action()
    except APIStatusError as error:
        assert error.status_code == status and (code is None or error.code == code), (
            status, code, error.status_code, error.code)
        return
    raise AssertionError(f"Expected HTTP {status}")


def await_terminal_video(client, job_id, upstream):
    calls = len(upstream.calls)
    deadline = time.monotonic() + 15
    while True:
        remaining = deadline - time.monotonic()
        assert remaining > 0, "Terminal video snapshot did not become ready within 15 seconds"
        try:
            restored = client.videos.retrieve(job_id, timeout=remaining)
            break
        except APIStatusError as error:
            # Probe the terminal record again only after a fenced read with no provider call.
            body = error.response.json()
            snapshot_unavailable = error.status_code == 503 and body == {"detail": "Data-plane snapshot unavailable"}
            assert snapshot_unavailable or policy_changed_probe(
                error.status_code, body, error.response.headers), error
            assert len(upstream.calls) == calls
            assert time.monotonic() < deadline, error
            time.sleep(0.1)
    assert time.monotonic() <= deadline, "Terminal video read completed after its deadline"
    assert restored.status == "completed" and len(upstream.calls) == calls
    return restored


def verify(jar, engine, adapter="zhipuai", installer=None):
    runway = adapter == "runwayml"
    with ExitStack() as stack:
        directory = Path(stack.enter_context(tempfile.TemporaryDirectory(prefix="clever-video-")))
        cert, key, trust = cert_files(directory)
        asset = start_provider(stack, Asset)
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(cert, key)
        asset.socket = context.wrap_socket(asset.socket, server_side=True)
        asset.credentials_forwarded = False
        origin = f"https://127.0.0.1:{asset.server_port}"
        upstream = start_provider(stack, RunwayProvider if runway else Provider)
        upstream.submissions = []
        settings = {
            "CLEVER_SNAPSHOT_REFRESH_INTERVAL_MS": "250",
            "CLEVER_JWT_SECRET": secrets.token_urlsafe(48),
            "CLEVER_ENCRYPTION_KEY": base64.b64encode(os.urandom(32)).decode(),
            "CLEVER_BOOTSTRAP_ADMIN_PASSWORD": "A1!" + secrets.token_urlsafe(24),
            "CLEVER_LLM_VIDEO_ASSET_ORIGINS": origin,
            "CLEVER_LLM_VIDEO_MAX_DOWNLOAD_BYTES": str(LIMIT),
            "JAVA_TOOL_OPTIONS": f"-Djavax.net.ssl.trustStore={trust} -Djavax.net.ssl.trustStorePassword=fixture-only",
        }
        if engine != "h2":
            env = "CLEVER_TEST_" + engine.upper() + "_"
            settings.update(CLEVER_DB_DIALECT="postgresql" if engine == "postgres" else "mysql",
                            CLEVER_DB_URL=os.environ[env + "URL"], CLEVER_DB_USER=os.environ[env + "USER"],
                            CLEVER_DB_PASSWORD=os.environ[env + "PASSWORD"])
        if engine == "mysql":
            settings["CLEVER_MYSQL_DRIVER_JAR"] = os.environ["CLEVER_MYSQL_DRIVER_JAR"]

        def replica(lifetime=86400, stack=stack):
            root = Path(stack.enter_context(tempfile.TemporaryDirectory(dir=directory)))
            if installer:
                shutil.copytree(installer, root, dirs_exist_ok=True)
            return stack.enter_context(gateway(jar, root, dict(settings, CLEVER_LLM_VIDEO_JOB_TTL_SECONDS=str(lifetime)),
                                               startup_timeout=150, installed=bool(installer)))

        with ExitStack() as peer:
            first, admin, _ = replica(60 if engine == "h2" else 86400)
            if engine == "h2":
                second = first
            else:
                second, _, _ = replica(4, stack=peer)

            def manage(method, path, data, expected=201):
                status, value = api(first, method, path, data, admin)
                assert status == expected, (method, path, status)
                return value

            def tenant(label):
                team = manage("POST", "/teams", {"name": "video-" + label + "-" + secrets.token_hex(5)})["id"]
                root = "/teams/" + team + "/llm/"
                provider = manage("POST", root + "providers", {
                    "name": adapter, "adapter": adapter, "secret": upstream.key,
                    "base_url": f"http://127.0.0.1:{upstream.server_port}" + ("/v1" if runway else API)})
                invalid_model = {"provider_id": provider["id"], "name": "invalid", "capability": "video",
                                 "provider_model": MODEL if runway else "gen4.5"}
                manage("POST", root + "models", invalid_model, expected=400)
                invalid_model.update(capability="chat", provider_model="gen4.5" if runway else MODEL)
                manage("POST", root + "models", invalid_model, expected=400)
                aliases = {}
                for name in ("clip", "limited", "limited-peer"):
                    aliases[name] = manage("POST", root + "models", {
                        "provider_id": provider["id"], "name": name, "capability": "video",
                        "provider_model": "gen4.5" if runway else MODEL})["id"]

                def issue(*names):
                    bearer = manage("POST", "/tokens", {"name": "video-" + secrets.token_hex(5), "team_id": team,
                                  "permissions": ["llm.invoke"],
                                  "allowed_model_ids": [aliases[name] for name in names]})["access_token"]
                    wait_caller_snapshots((first, second), bearer)
                    return bearer
                return root, provider, aliases, issue

            def sdk(base, token):
                return stack.enter_context(OpenAI(api_key=token, base_url=base + "/v1", max_retries=0, timeout=15))

            def create(client, model="clip", **fields):
                return client.videos.create(model=model, prompt="一朵花在阳光下绽放。", **fields)

            root, provider, aliases, own = tenant("own")
            _, _, _, stranger = tenant("stranger")
            a = sdk(first, own("clip", "limited", "limited-peer"))
            b = sdk(second, own("clip", "limited", "limited-peer"))
            foreign = sdk(second, stranger("clip"))
            no_grant = sdk(second, own("limited"))
            assert {model.id for model in b.models.list()} == {"clip", "limited", "limited-peer"}
            assert {model.id for model in no_grant.models.list()} == {"limited"}

            expect_error(lambda: create(a, seconds="11" if runway else "4"), 400)
            if runway:
                expect_error(lambda: create(a, size="1920x1080", seconds="6"), 400)
            expect_error(lambda: create(a, input_reference=("image.png", b"x", "image/png")), 400)
            assert upstream.calls == []
            seconds = "6" if runway else "5"
            queued = create(a, seconds=seconds)
            # Runway returns an ID only. Zhipu immediately reports PROCESSING on submission.
            assert queued.id.startswith("video_") and queued.status == ("queued" if runway else "in_progress")
            assert queued.size == "1280x720" and queued.model == "clip" and queued.seconds == seconds
            sent = upstream.submissions[-1]
            assert sent["duration"] == int(seconds) and sent["promptText" if runway else "prompt"] == "一朵花在阳光下绽放。"
            assert queued.id not in upstream.jobs and sent.get("request_id") != queued.id
            calls = len(upstream.calls)
            deadline = time.monotonic() + 15
            while True:
                try:
                    observed = b.videos.retrieve(queued.id)
                    break
                except APIStatusError as error:
                    # A pre-dispatch miss can be retried; never replay a dispatched call.
                    assert error.status_code == 404 and len(upstream.calls) == calls
                    assert time.monotonic() < deadline, error
                    time.sleep(0.1)
            assert observed.status == "in_progress" and len(upstream.calls) == calls + 1
            calls = len(upstream.calls)
            expect_error(lambda: foreign.videos.retrieve(queued.id), 404, "video_not_found")
            expect_error(lambda: foreign.videos.download_content(queued.id), 404, "video_not_found")
            expect_error(lambda: no_grant.videos.download_content(queued.id), 403)
            assert len(upstream.calls) == calls and asset.calls == []
            expect_error(lambda: b.videos.download_content(queued.id, variant="thumbnail"), 400)
            assert len(upstream.calls) == calls

            native = next(iter(upstream.jobs.values()))
            expect_error(lambda: b.videos.download_content(queued.id), 409, "video_not_ready")
            if runway:
                native["status"] = "SUCCEEDED"
            else:
                native["task_status"] = "SUCCESS"

            def rendition(mode, prefix=origin):
                url = prefix + f"/{mode}/asset.mp4?sig=fixture-private"
                if runway:
                    native["output"] = [url]
                else:
                    native["video_result"] = [{"url": url, "cover_image_url": origin + "/private-cover.png"}]

            rendition("ok")
            correlation = "id" if runway else "request_id"
            original = native[correlation]
            native[correlation] = "wrong"
            expect_error(lambda: b.videos.retrieve(queued.id), 502)
            native[correlation] = original
            state = b.videos.retrieve(queued.id)
            assert state.status == "completed" and state.progress == 100
            assert "fixture-private" not in state.model_dump_json() and native["id"] not in state.model_dump_json()

            assert b.videos.download_content(queued.id, variant="video",
                extra_headers={"X-Caller-Private": "never forward"}).content == MP4
            rendition("chunked")
            assert b.videos.download_content(queued.id).content == MP4
            for mode in ("large", "redirect", "invalid_type"):
                rendition(mode)
                baseline = len(asset.calls)
                expect_error(lambda: b.videos.download_content(queued.id), 502)
                assert len(asset.calls) == baseline + 1
            rendition("unbounded")
            try:
                b.videos.download_content(queued.id)
            except APIConnectionError as error:
                assert isinstance(error.__cause__, (httpx.RemoteProtocolError, httpx.ReadError)), error
            else:
                raise AssertionError("Oversized streamed video was delivered")

            rendition("ok", f"http://127.0.0.1:{asset.server_port}")
            baseline = len(asset.calls)
            expect_error(lambda: b.videos.download_content(queued.id), 502)
            assert len(asset.calls) == baseline
            rendition("slow")
            with b.videos.with_streaming_response.download_content(queued.id) as download:
                assert next(download.iter_bytes()) == MP4
            assert asset.cancelled.wait(8), "Upstream video transfer did not close after the SDK disconnected"
            assert not asset.credentials_forwarded

            for name in ("limited", "limited-peer"):
                manage("PUT", root + "quotas/models/" + aliases[name], {"version": 0, "rpm": 1}, expected=200)
            time.sleep(0.8)  # Three 250 ms fixture refresh intervals.
            for client, name in ((a, "limited"), (b, "limited-peer")):
                create(client, model=name)
                calls = len(upstream.calls)
                expect_error(lambda: create(client, model=name), 429, "quota_exceeded")
                assert len(upstream.calls) == calls
            issued = own("clip")
            if engine != "h2":
                expiring = create(b)
                time.sleep(max(0, expiring.expires_at - time.time()) + 1)
                calls = len(upstream.calls)
                expect_error(lambda: a.videos.retrieve(expiring.id), 404, "video_not_found")
                expect_error(lambda: a.videos.download_content(expiring.id), 404, "video_not_found")
                assert len(upstream.calls) == calls

        if engine != "h2":
            restart, _, _ = replica()
            wait_caller_snapshots((restart,), issued)
            restarted = sdk(restart, issued)
            await_terminal_video(restarted, queued.id, upstream)
        manage("PUT", root + "providers/" + provider["id"], {"version": provider["version"], "secret": "rotated"},
               expected=200)
        calls = len(upstream.calls)
        deadline = time.monotonic() + 15
        while True:
            try:
                previous = a.videos.retrieve(queued.id)
            except APIStatusError as error:
                assert error.status_code == 409
                if error.code == "policy_changed":
                    # A snapshot change can fence even this terminal, locally served GET.
                    # Do not replay an inference; verify zero dispatch before a new read
                    # observes the rotated provider binding.
                    body = error.response.json()["error"]
                    assert body["outcome"] == "unknown" and body["retryable"] is False
                    assert error.response.headers.get("x-should-retry") == "false"
                    assert len(upstream.calls) == calls
                else:
                    assert error.code == "video_provider_changed"
                    break
            else:
                assert previous.status == "completed" and len(upstream.calls) == calls
            assert time.monotonic() < deadline, "Provider rotation was not observed"
            time.sleep(0.1)
        assert len(upstream.calls) == calls
        print(f"PASS {engine} {adapter}: SDK video submit/status/content, quotas, foreign isolation, TLS, download cap/abort, "
              f"terminal binding and provider rotation" + (", expiry and replica restart" if engine != "h2" else ""))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    parser.add_argument("engines", nargs="*")
    parser.add_argument("--provider", choices=("zhipuai", "runwayml"), default="zhipuai")
    parser.add_argument("--installer", type=Path)
    args = parser.parse_args()
    for engine in args.engines or ["h2"]:
        if engine not in {"h2", "postgres", "mysql"}:
            parser.error("Expected h2, postgres, or mysql")
        verify(args.jar.resolve(strict=True), engine, args.provider, args.installer)

#!/usr/bin/env python3
"""Verify the OpenAI Realtime SDK across Clever and a disposable TLS WebSocket provider."""

import argparse
import base64
from contextlib import ExitStack
import json
import os
from pathlib import Path
from queue import Queue
import secrets
import shutil
import socket
import ssl
import tempfile
from threading import Thread
import time

from openai import OpenAI
from websockets.exceptions import ConnectionClosed, InvalidStatus
from websockets.sync.server import serve

from smoke_llm_openai_sdk import api, gateway, wait_caller_snapshots, wait_caller_revoked
from smoke_llm_video_jobs import cert_files


ALIAS = "realtime-smoke"
MODEL = "gpt-realtime-fixture"
AUDIO = base64.b64encode(bytes([1, 0, 255, 127])).decode()


def verify(jar, engine, installer=None):
    with ExitStack() as stack:
        root = Path(stack.enter_context(tempfile.TemporaryDirectory(prefix="clever-realtime-")))
        cert, key, trust = cert_files(root)
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain(cert, key)
        secret = secrets.token_urlsafe(24)
        opened, messages, closed, failures = (Queue() for _ in range(4))

        def upstream(connection):
            request = connection.request
            try:
                assert request.path == f"/v1/realtime?model={MODEL}", request.path
                assert request.headers.get_all("Authorization") == ["Bearer " + secret]
                assert not request.headers.get_all("X-Caller-Private")
                assert not request.headers.get_all("Cookie")
                assert not request.headers.get_all("Origin")
                opened.put(True)
                connection.send(json.dumps({"type": "session.created", "event_id": "event_session",
                                            "session": {"id": "sess_one", "type": "realtime", "model": MODEL,
                                                        "client_secret": {"value": "supplier-private"}}}))
                for raw in connection:
                    data = json.loads(raw)
                    messages.put(data)
                    if data["type"] == "response.create":
                        for reply in (
                            {"type": "response.output_text.delta", "event_id": "event_text", "response_id": "resp_1",
                             "item_id": "item_1", "output_index": 0, "content_index": 0, "delta": "你好，实时"},
                            {"type": "response.output_audio.delta", "event_id": "event_audio", "response_id": "resp_1",
                             "item_id": "item_1", "output_index": 0, "content_index": 0, "delta": AUDIO},
                            {"type": "response.done", "event_id": "event_done", "response": {
                                "id": "resp_1", "object": "realtime.response", "status": "completed", "output": [],
                                "usage": {"input_tokens": 4, "output_tokens": 2, "total_tokens": 6,
                                          "input_token_details": {"cached_tokens": 1}}}},
                        ):
                            connection.send(json.dumps(reply, ensure_ascii=False))
                        connection.send(json.dumps(reply))
            except ConnectionClosed:
                pass
            except Exception as error:
                failures.put(error)
                raise
            finally:
                closed.put(True)

        supplier = stack.enter_context(serve(upstream, "127.0.0.1", 0, ssl=tls))
        thread = Thread(target=supplier.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join, timeout=3)
        stack.callback(supplier.shutdown)
        port = supplier.socket.getsockname()[1]
        settings = {
            "CLEVER_SNAPSHOT_REFRESH_INTERVAL_MS": "250",
            "CLEVER_JWT_SECRET": secrets.token_urlsafe(48),
            "CLEVER_ENCRYPTION_KEY": base64.b64encode(os.urandom(32)).decode(),
            "CLEVER_BOOTSTRAP_ADMIN_PASSWORD": "A1!" + secrets.token_urlsafe(24),
            "JAVA_TOOL_OPTIONS": f"-Djavax.net.ssl.trustStore={trust} -Djavax.net.ssl.trustStorePassword=fixture-only",
        }
        if engine != "h2":
            prefix = "CLEVER_TEST_" + engine.upper() + "_"
            settings.update(CLEVER_DB_DIALECT="postgresql" if engine == "postgres" else "mysql",
                            CLEVER_DB_URL=os.environ[prefix + "URL"], CLEVER_DB_USER=os.environ[prefix + "USER"],
                            CLEVER_DB_PASSWORD=os.environ[prefix + "PASSWORD"])
        if engine == "mysql":
            settings["CLEVER_MYSQL_DRIVER_JAR"] = os.environ["CLEVER_MYSQL_DRIVER_JAR"]

        def replica():
            directory = Path(stack.enter_context(tempfile.TemporaryDirectory(dir=root)))
            if installer is not None:
                shutil.copytree(installer, directory, dirs_exist_ok=True)
            return stack.enter_context(gateway(jar, directory, settings, installed=installer is not None,
                                               startup_timeout=150))[:2]

        first, admin = replica()
        second, second_admin = replica() if engine != "h2" else (first, admin)

        def manage(method, path, data, expected=201):
            status, result = api(first, method, path, data, admin)
            assert status == expected, (method, path, status, result)
            return result

        team = manage("POST", "/teams", {"name": "realtime-" + secrets.token_hex(6)})["id"]
        ns = f"/teams/{team}/llm/"
        provider = manage("POST", ns + "providers", {"name": "fixture", "adapter": "openai", "secret": secret,
                                                   "base_url": f"https://127.0.0.1:{port}/v1"})
        model = manage("POST", ns + "models", {"name": ALIAS, "provider_id": provider["id"],
                                               "provider_model": MODEL, "capability": "realtime"})
        token = manage("POST", "/tokens", {"name": "realtime-" + secrets.token_hex(6), "team_id": team,
                                          "permissions": ["llm.invoke"], "allowed_model_ids": [model["id"]]})

        wait_caller_snapshots((first, second), token["access_token"], (ALIAS,))

        def sdk(api_key):
            return stack.enter_context(OpenAI(api_key=api_key, base_url=second + "/v1", max_retries=0,
                                             websocket_base_url=second.replace("http://", "ws://", 1) + "/v1"))

        def connect(client, model=ALIAS, **kwargs):
            return client.realtime.connect(model=model, **kwargs, websocket_connection_options={
                "open_timeout": 10, "close_timeout": 3, "proxy": None})

        def reject(client, status, model=ALIAS, **kwargs):
            try:
                with connect(client, model, **kwargs):
                    raise AssertionError("unexpected downstream upgrade")
            except InvalidStatus as failure:
                assert failure.response.status_code == status, (status, failure.response.status_code)

        caller = sdk(token["access_token"])
        reject(sdk("invalid"), 401)
        reject(caller, 403, MODEL)
        reject(caller, 400, extra_query={"call_id": "unbound"})
        assert opened.empty() and failures.empty()

        def session_created(connection):
            opened.get(timeout=5)
            raw = json.loads(connection._connection.recv(timeout=5, decode=False))
            assert raw["type"] == "session.created" and raw["session"]["model"] == ALIAS
            assert "client_secret" not in raw["session"]

        with connect(caller, extra_headers={"X-Caller-Private": "private", "Cookie": "private=1"}) as connection:
            session_created(connection)
            connection.send({"type": "session.update", "session": {"type": "realtime", "model": ALIAS,
                                                                    "instructions": "请用中文回复"}})
            connection.input_audio_buffer.append(audio=AUDIO)
            connection.response.create()
            updates = [messages.get(timeout=5) for _ in range(3)]
            assert updates[0]["session"]["model"] == MODEL and updates[0]["session"]["instructions"] == "请用中文回复"
            assert updates[1] == {"type": "input_audio_buffer.append", "audio": AUDIO}
            assert updates[2]["type"] == "response.create"
            text_event, audio_event, done, duplicate = (connection._connection.recv(timeout=5, decode=False) for _ in range(4))
            assert connection.parse_event(text_event).delta == "你好，实时"
            assert connection.parse_event(audio_event).delta == AUDIO
            assert connection.parse_event(done).response.usage.total_tokens == 6
            assert connection.parse_event(duplicate).response.id == "resp_1"
        closed.get(timeout=5)

        usage_path = ns + f"usage?caller_id={token['token']['id']}&model_id={model['id']}"
        for _ in range(100):
            code, usage = api(second, "GET", usage_path, bearer=second_admin)
            assert code == 200, (code, usage)
            if usage["usage_states"]["provider_reported"] == 1:
                break
            time.sleep(.05)
        assert usage["attempts"] == 1 and usage["tokens"] == {"input": 4, "output": 2, "cached": 1, "total": 6}, usage

        def expect_close(connection, code):
            try:
                connection._connection.recv(timeout=8, decode=False)
                raise AssertionError("unexpected Realtime event after rejection")
            except ConnectionClosed as closed_connection:
                assert closed_connection.rcvd.code == code, closed_connection

        with connect(caller) as connection:
            session_created(connection)
            connection.send({"type": "session.update", "session": {"type": "realtime", "model": "foreign-model"}})
            expect_close(connection, 1008)
        closed.get(timeout=5)
        assert messages.empty()

        with connect(caller) as connection:
            session_created(connection)
            connection._connection.socket.shutdown(socket.SHUT_RDWR)
            closed.get(timeout=5)
        assert messages.empty()

        with connect(caller) as connection:
            session_created(connection)
            manage("PATCH", f"/tokens/{token['token']['id']}", {"version": 0, "suspended": True}, expected=204)
            wait_caller_revoked(second, token["access_token"])
            connection.response.create()
            expect_close(connection, 1008)
        closed.get(timeout=5)
        reject(caller, 401)
        assert messages.empty() and opened.empty() and failures.empty()
        print(f"PASS {engine} OpenAI Realtime SDK over WSS, text/audio, grant and authority fences, usage dedup, abort")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    parser.add_argument("engines", nargs="+", choices=("h2", "postgres", "mysql"))
    parser.add_argument("--installer", type=Path, help="already verified and unpacked fresh JVM installer")
    args = parser.parse_args()
    if args.installer is not None:
        args.installer = args.installer.resolve(strict=True)
        if not (args.installer / "bin" / "clever").is_file():
            parser.error("--installer must point to the unpacked JVM distribution")
    for engine in args.engines:
        verify(args.jar.resolve(), engine, args.installer)

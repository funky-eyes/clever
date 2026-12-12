#!/usr/bin/env python3
"""Exercise the OpenAI Files SDK against a packaged JVM and a disposable provider."""

import argparse
import base64
from contextlib import ExitStack
from email import policy
from email.parser import BytesParser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import tempfile
import threading
import time

import httpx
from openai import APIStatusError, OpenAI

from smoke_llm_openai_sdk import api, gateway, policy_changed_probe, wait_caller_snapshots


REQUEST_LIMIT = 256 * 1024
RESPONSE_LIMIT = 64 * 1024


def await_list(resource, *, present=(), absent=(), providers=()):
    """Poll the read-only list until the required snapshot state is visible."""
    baseline = [len(provider.calls) for provider in providers]
    deadline = time.monotonic() + 15
    while True:
        if time.monotonic() >= deadline:
            raise TimeoutError("file list snapshot did not settle")
        try:
            observed = {item.id for item in resource.list(limit=100)}
        except APIStatusError as error:
            # Repeating GET is safe; never generalize this to upload/delete.
            if not policy_changed_probe(error.status_code, error.response.json(), error.response.headers):
                raise
            observed = None
        assert [len(provider.calls) for provider in providers] == baseline, "File list dispatched upstream"
        if observed is not None and set(present) <= observed and set(absent).isdisjoint(observed):
            return
        if time.monotonic() >= deadline:
            raise TimeoutError("file list snapshot did not settle")
        time.sleep(0.1)


class Provider(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def handle_one_request(self):
        try:
            super().handle_one_request()
        except ConnectionResetError:
            # The gateway may retire a keep-alive connection after a cancelled download.
            self.close_connection = True

    def authorized(self):
        self.server.calls.append((self.command, self.path))
        return (self.headers.get_all("Authorization") == ["Bearer " + self.server.key]
                and not self.headers.get_all("X-Clever-Model")
                and not self.headers.get_all("X-Caller-Private"))

    def reply(self, status, body, content_type="application/json"):
        raw = body if isinstance(body, bytes) else json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("X-Provider-Private", "fixture-header")
        self.end_headers()
        self.wfile.write(raw)

    def do_POST(self):
        if not self.authorized() or self.path != "/v1/files":
            self.reply(403, {})
            return
        media = self.headers["Content-Type"]
        payload = self.rfile.read(int(self.headers["Content-Length"]))
        message = BytesParser(policy=policy.default).parsebytes(
            b"Content-Type: " + media.encode("ascii") + b"\r\n\r\n" + payload)
        parts = {part.get_param("name", header="content-disposition"): part for part in message.iter_parts()}
        if set(parts) != {"file", "purpose"}:
            self.reply(400, {})
            return
        filename = parts["file"].get_filename()
        data = parts["file"].get_payload(decode=True)
        remote_id = "file-provider-" + secrets.token_hex(10)
        metadata = dict(object="file", id=remote_id, created_at=int(time.time()),
                        bytes=len(data), filename=filename, purpose=parts["purpose"].get_content().strip(),
                        status="processed")
        self.server.files[remote_id] = (metadata, data)
        self.reply(200, metadata)

    def do_GET(self):
        if not self.authorized():
            self.reply(403, {})
            return
        path = self.path.split("/")
        if path[:3] != ["", "v1", "files"] or len(path) not in (4, 5) or path[3] not in self.server.files:
            self.reply(404, {})
            return
        meta, data = self.server.files[path[3]]
        if len(path) == 4:
            self.reply(200, meta)
        elif path[4] != "content":
            self.reply(404, {})
        elif self.server.content_mode == "oversize":
            # No Content-Length for early rejection. Send enough bytes to cross the configured bound.
            self.send_response(200)
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Transfer-Encoding", "chunked")
            self.end_headers()
            chunks = [bytes(8192)] * (RESPONSE_LIMIT // 8192 + 1)
            try:
                for chunk in chunks:
                    self.wfile.write(f"{len(chunk):x}\r\n".encode() + chunk + b"\r\n")
                self.wfile.write(b"0\r\n\r\n")
            except (BrokenPipeError, ConnectionResetError):
                pass
        elif self.server.content_mode == "stall":
            # Release the first half immediately and wait for the caller to disconnect.
            self.send_response(200)
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data[:len(data) // 2])
            self.wfile.flush()
            self.connection.settimeout(5)
            try:
                if self.connection.recv(1) == b"":
                    self.server.cancelled.set()
            except ConnectionResetError:
                self.server.cancelled.set()
            except TimeoutError:
                pass
            self.close_connection = True
        else:
            self.reply(200, data, "application/octet-stream")

    def do_DELETE(self):
        if not self.authorized() or not self.path.startswith("/v1/files/"):
            self.reply(403, {})
            return
        key = self.path.removeprefix("/v1/files/")
        if self.server.files.pop(key, None) is None:
            self.reply(404, {})
        else:
            self.reply(200, {"id": key, "object": "file", "deleted": True})


def denied(action, *statuses):
    try:
        action()
    except APIStatusError as exc:
        assert exc.status_code in statuses, (exc.status_code, exc.code, statuses)
        assert "x-provider-private" not in exc.response.headers
    else:
        raise AssertionError(f"Expected HTTP status in {statuses}")


def verify(jar, engine):
    settings = {
        "CLEVER_SNAPSHOT_REFRESH_INTERVAL_MS": "250",
        "CLEVER_JWT_SECRET": secrets.token_urlsafe(48),
        "CLEVER_ENCRYPTION_KEY": base64.b64encode(os.urandom(32)).decode(),
        "CLEVER_BOOTSTRAP_ADMIN_PASSWORD": "A1!" + secrets.token_urlsafe(24),
        "CLEVER_MAX_REQUEST_BYTES": str(REQUEST_LIMIT),
        "CLEVER_UPSTREAM_MAX_RESPONSE_BYTES": str(RESPONSE_LIMIT),
        "CLEVER_UPSTREAM_REQUEST_TIMEOUT_MS": "10000",
    }
    if engine != "h2":
        prefix = "CLEVER_TEST_" + engine.upper() + "_"
        settings.update(CLEVER_DB_DIALECT="postgresql" if engine == "postgres" else "mysql",
                        CLEVER_DB_URL=os.environ[prefix + "URL"], CLEVER_DB_USER=os.environ[prefix + "USER"],
                        CLEVER_DB_PASSWORD=os.environ[prefix + "PASSWORD"])
    if engine == "mysql":
        settings["CLEVER_MYSQL_DRIVER_JAR"] = os.environ["CLEVER_MYSQL_DRIVER_JAR"]

    with ExitStack() as stack:
        upstream = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Provider))
        upstream.key = secrets.token_urlsafe(30)
        upstream.calls, upstream.files = [], {}
        upstream.cancelled = threading.Event()
        upstream.content_mode = "normal"
        threading.Thread(target=upstream.serve_forever, daemon=True).start()
        stack.callback(upstream.shutdown)
        endpoint = f"http://127.0.0.1:{upstream.server_port}/v1"

        def replica():
            directory = Path(stack.enter_context(tempfile.TemporaryDirectory()))
            return stack.enter_context(gateway(jar, directory, settings, startup_timeout=150))

        first, admin, proc = replica()
        second = first
        if engine != "h2":
            second, _, peer = replica()
            assert second != first and peer.pid != proc.pid

        def manage(method, path, data, expected=201):
            status, obj = api(first, method, path, data, admin)
            assert status == expected, (method, path, status)
            return obj

        def tenant():
            team = manage("POST", "/teams", {"name": "files-" + secrets.token_hex(8)})["id"]
            root = f"/teams/{team}/llm/"
            provider = manage("POST", root + "providers", {
                "name": "remote", "adapter": "openai", "base_url": endpoint, "secret": upstream.key})
            models = [manage("POST", root + "models", {
                "provider_id": provider["id"], "name": name, "capability": "files", "provider_model": "files"
            })["id"] for name in ("input", "private")]

            def token(grants):
                bearer = manage("POST", "/tokens", {"name": "files-" + secrets.token_hex(5), "team_id": team,
                              "permissions": ["llm.invoke"], "allowed_model_ids": grants})["access_token"]
                wait_caller_snapshots((first, second), bearer)
                return bearer

            return root + "providers/" + provider["id"], token(models), token(models[1:])

        path, token, narrow = tenant()
        _, outsider, _ = tenant()

        def client(base, key):
            return stack.enter_context(OpenAI(base_url=base + "/v1", api_key=key, max_retries=0, timeout=15)).files

        a, b = client(first, token), client(second, token)
        other_team, other_alias = client(second, outsider), client(second, narrow)
        payload = b'{"custom_id":"hello"}\n' + bytes(range(256)) * 96

        def upload(resource, name, alias="input", data=payload, purpose="batch"):
            headers = {"X-Caller-Private": "fixture-caller"}
            if alias is not None:
                headers["X-Clever-Model"] = alias
            return resource.create(file=(name, data, "application/octet-stream"), purpose=purpose, extra_headers=headers)

        one = upload(a, "first.jsonl")
        two = upload(b, "second.jsonl")
        hidden = upload(other_alias, "private.jsonl", alias=None, purpose="fine-tune")
        assert len({one.id, two.id, hidden.id}) == 3
        assert one.id not in upstream.files and len(upstream.files) == 3
        assert one.object == "file" and one.filename == "first.jsonl" and one.bytes == len(payload)
        # Resource writes are queued; wait until each replica observes the bindings.
        await_list(a, present=(one.id, two.id, hidden.id))
        await_list(b, present=(one.id, two.id, hidden.id))
        assert b.retrieve(one.id).id == one.id
        with b.with_streaming_response.content(one.id) as response:
            assert "x-provider-private" not in response.headers
            assert response.read() == payload

        before = len(upstream.calls)
        page = a.list(limit=1, order="asc", purpose="batch")
        assert page.has_next_page() and len(page.data) == 1
        next_page = b.list(limit=1, after=page.data[0].id, order="asc", purpose="batch")
        assert not next_page.has_next_page() and len(next_page.data) == 1
        assert {page.data[0].id, next_page.data[0].id} == {one.id, two.id}
        assert [x.id for x in page] == [page.data[0].id, next_page.data[0].id]
        desc = [x.id for x in b.list(limit=1, order="desc", purpose="batch")]
        assert desc == [next_page.data[0].id, page.data[0].id]
        assert [x.id for x in other_alias.list(limit=1)] == [hidden.id]
        assert list(other_team.list(limit=1)) == []
        for resource in other_team, other_alias:
            denied(lambda: resource.retrieve(one.id), 403, 404)
            denied(lambda: resource.content(one.id), 403, 404)
            denied(lambda: resource.delete(one.id), 403, 404)
            denied(lambda: resource.list(after=one.id), 400, 403, 404)
        denied(lambda: upload(a, "ambiguous.jsonl", alias=None), 400)
        denied(lambda: upload(other_alias, "forbidden.jsonl"), 403, 404)
        denied(lambda: upload(a, "large.jsonl", data=bytes(REQUEST_LIMIT)), 413)
        assert len(upstream.calls) == before

        upstream.content_mode = "stall"
        with b.with_streaming_response.content(one.id) as response:
            assert next(response.iter_bytes(chunk_size=32)) == payload[:32]
        assert upstream.cancelled.wait(4), "Downstream cancellation did not close the active upstream body"
        assert len(upstream.calls) == before + 1

        upstream.content_mode = "oversize"
        downloaded = 0
        try:
            with a.with_streaming_response.content(one.id) as response:
                for block in response.iter_bytes(chunk_size=1024):
                    downloaded += len(block)
        except APIStatusError as exc:
            assert exc.status_code == 502
        except httpx.RemoteProtocolError:
            pass
        else:
            raise AssertionError("Oversize content ended as a successful complete download")
        assert downloaded <= RESPONSE_LIMIT and len(upstream.calls) == before + 2
        upstream.content_mode = "normal"

        deleted = a.delete(one.id)
        assert deleted.deleted and deleted.id == one.id and deleted.object == "file"
        before = len(upstream.calls)
        await_list(b, absent=(one.id,))
        assert len(upstream.calls) == before
        denied(lambda: b.retrieve(one.id), 404)
        assert len(upstream.calls) == before

        new_key = secrets.token_urlsafe(30)
        manage("PUT", path, {"version": 0, "secret": new_key}, 200)
        upstream.key = new_key
        await_list(b, absent=(two.id, hidden.id))
        assert len(upstream.calls) == before, "List dispatched while waiting for provider rotation"
        for operation in (b.retrieve, b.content, b.delete):
            denied(lambda: operation(two.id), 403, 404, 409)
        assert list(b.list(limit=1)) == [], "Stale provider metadata remained visible after rotation"
        assert len(upstream.calls) == before, "Stale upstream file handle dispatched after provider rotation"
        fresh = upload(b, "new.jsonl")
        await_list(a, present=(fresh.id,))
        assert a.retrieve(fresh.id).filename == "new.jsonl" and a.delete(fresh.id).deleted
        print(f"PASS {engine}: SDK upload/list/get/content/delete; pagination, tenant and alias isolation, "
              "stream cancellation/size bounds, provider rotation", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    parser.add_argument("engines", nargs="*", metavar="ENGINE", help="h2 (default), postgres, or mysql")
    args = parser.parse_args()
    for engine in args.engines or ["h2"]:
        if engine not in {"h2", "postgres", "mysql"}:
            parser.error(f"Unsupported database: {engine}")
        verify(args.jar.resolve(strict=True), engine)

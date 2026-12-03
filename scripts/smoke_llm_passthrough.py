#!/usr/bin/env python3
"""Exercise granted native HTTP operations on a packaged Clever JVM and a disposable provider."""

from pathlib import Path
import secrets
import time

import httpx

from smoke_llm_batch_jobs import job_gateways, run_signature
from smoke_llm_files import Provider as FileProvider
from smoke_llm_openai_sdk import api, wait_caller_snapshots


BASE_PATH = "/v1/passthrough/"
LIMIT = 2 * 1024 * 1024
EVENT = b'data: {"ok":true}\n\n'


class Provider(FileProvider):
    def operation(self):
        if (not self.authorized() or self.headers.get_all("Accept-Encoding") != ["identity"]
                or self.headers.get_all("Cookie") or self.headers.get_all("X-HTTP-Method-Override")):
            self.reply(403, {"private": "upstream-denied"})
            return
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        if self.path in ("/registered/native/item", "/registered/native/limited"):
            self.reply(202, body, "application/octet-stream")
        elif self.path == "/registered/native/redirect":
            self.send_response(302)
            self.send_header("Location", "/registered/native/unregistered")
            self.send_header("Content-Length", "0")
            self.end_headers()
        elif self.path == "/registered/native/large":
            self.send_response(200)
            self.send_header("Content-Type", "text/plain")
            self.send_header("Content-Length", str(LIMIT + 1))
            self.send_header("Connection", "close")
            self.end_headers()
            self.close_connection = True
        elif self.path == "/registered/native/empty":
            self.send_response(204)
            self.end_headers()
        elif self.path == "/registered/native/events":
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream; charset=utf-8")
            self.send_header("Transfer-Encoding", "chunked")
            self.end_headers()
            try:
                for _ in range(140):
                    self.wfile.write(b"%x\r\n%s\r\n" % (len(EVENT), EVENT))
                    self.wfile.flush()
                    time.sleep(0.05)
                self.wfile.write(b"0\r\n\r\n")
            except (BrokenPipeError, ConnectionResetError):
                self.close_connection = True
                self.server.cancelled.set()
        else:
            self.reply(404, {"private": "unregistered"})

    do_GET = operation
    do_POST = operation
    do_PUT = operation
    do_PATCH = operation
    do_DELETE = operation


def verify(jar, engine, installer=None):
    with job_gateways(jar, engine, Provider, installer=installer) as (stack, first, second, admin, upstream):
        def manage(method, path, data, expected=201):
            status, result = api(first, method, path, data, admin)
            assert status == expected, (method, path, status)
            return result

        team = manage("POST", "/teams", {"name": "passthrough-" + secrets.token_hex(5)})["id"]
        foreign_team = manage("POST", "/teams", {"name": "passthrough-foreign-" + secrets.token_hex(5)})["id"]
        root = f"/teams/{team}/llm/"
        provider = manage("POST", root + "providers", {
            "name": "native-http", "adapter": "openai", "secret": upstream.key,
            "base_url": f"http://127.0.0.1:{upstream.server_port}/registered"})
        suffix = secrets.token_hex(4)
        aliases = {name: f"{name}-{suffix}" for name in ("edit", "redirect", "large", "events", "empty", "limited", "limited-peer")}
        models = {}

        def model(alias, operation, expected=201):
            return manage("POST", root + "models", {"name": alias, "provider_id": provider["id"],
                          "capability": "passthrough", "provider_model": operation}, expected)

        for name, operation in (
            ("edit", "PATCH /native/item"),
            ("redirect", "GET /native/redirect"),
            ("large", "GET /native/large"),
            ("events", "POST /native/events"),
            ("empty", "DELETE /native/empty"),
            ("limited", "PUT /native/limited"),
            ("limited-peer", "PUT /native/limited"),
        ):
            models[name] = model(aliases[name], operation)["id"]

        model("invalid-host-" + suffix, "GET //different-host/native", 400)
        model("invalid-query-" + suffix, "GET /native/item?q=private", 400)
        for operation in (
            {"strategy": "round_robin", "targets": []},
            {"targets": [{"provider_id": provider["id"], "provider_model": "POST /other"}]},
        ):
            manage("PUT", root + f"models/{models['edit']}/fallbacks", {"version": 0, **operation}, 400)

        def issue(scope, grants):
            bearer = manage("POST", "/tokens", {"name": "passthrough-" + secrets.token_hex(5), "team_id": scope,
                          "permissions": ["llm.invoke"], "allowed_model_ids": list(grants)})["access_token"]
            wait_caller_snapshots((first, second), bearer)
            return bearer

        token = issue(team, models.values())
        restricted = issue(team, [models["empty"]])
        foreign = issue(foreign_team, [])
        clients = [stack.enter_context(httpx.Client(base_url=base, timeout=15)) for base in (first, second)]

        def request(replica, method, name, bearer=token, payload=None, headers=None):
            fields = {"Authorization": "Bearer " + bearer} if bearer else {}
            fields.update(headers or {})
            return clients[replica].request(method, BASE_PATH + name, headers=fields, content=payload)

        binary = {"Content-Type": "application/octet-stream"}
        for bearer, status in ((None, 401), (restricted, 403), (foreign, 403)):
            assert request(1, "PATCH", aliases["edit"], bearer=bearer, payload=b"ignored",
                           headers=binary).status_code == status
        method = request(1, "POST", aliases["edit"], payload=b"ignored", headers=binary)
        assert method.status_code == 405 and method.headers["allow"] == "PATCH"
        assert request(1, "PATCH", aliases["edit"] + "?x=y", payload=b"ignored", headers=binary).status_code == 400
        assert request(1, "PATCH", aliases["edit"], payload=b"x" * (LIMIT + 1), headers=binary).status_code == 413
        assert request(1, "PATCH", aliases["edit"], payload=b"bad media",
                       headers={"Content-Type": "text/html"}).status_code == 415
        assert not upstream.calls

        raw = bytes(range(256)) * 1280
        success = request(1, "PATCH", aliases["edit"], payload=raw,
                          headers={**binary, "Cookie": "private", "X-Caller-Private": "private",
                                   "X-HTTP-Method-Override": "DELETE"})
        assert success.status_code == 202 and success.content == raw
        assert success.headers["content-type"] == "application/octet-stream"
        assert success.headers["cache-control"] == "no-store"
        assert success.headers["x-content-type-options"] == "nosniff" and "x-provider-private" not in success.headers
        assert upstream.calls == [("PATCH", "/registered/native/item")]
        assert request(0, "DELETE", aliases["empty"], bearer=restricted).status_code == 204
        redirected = request(0, "GET", aliases["redirect"])
        assert redirected.status_code == 502 and "location" not in redirected.headers
        assert request(0, "GET", aliases["large"]).status_code == 502
        assert ("GET", "/registered/native/unregistered") not in upstream.calls

        before = len(upstream.calls)
        events_path = BASE_PATH + aliases["events"]
        with clients[1].stream("POST", events_path, headers={"Authorization": "Bearer " + token}) as events:
            assert events.status_code == 200 and events.headers["content-type"].startswith("text/event-stream")
            assert next(events.iter_lines()) == 'data: {"ok":true}'
        assert upstream.cancelled.wait(5), "The packaged gateway did not cancel the upstream HTTP stream."
        assert upstream.calls[before:] == [("POST", "/registered/native/events")]

        new_key = secrets.token_urlsafe(32)
        manage("PUT", root + "providers/" + provider["id"],
               {"version": provider["version"], "secret": new_key}, 200)
        upstream.key = new_key
        # Allow the new generation to reach both replicas before a single upstream dispatch.
        time.sleep(0.8)  # Three 250 ms fixture refresh intervals.
        assert request(1, "PATCH", aliases["edit"], payload=raw, headers=binary).status_code == 202
        for name in ("limited", "limited-peer"):
            manage("PUT", root + "quotas/models/" + models[name], {"version": 0, "rpm": 1}, 200)
        time.sleep(0.8)  # Each replica must observe both quota configurations first.
        for replica, name in ((0, "limited"), (1, "limited-peer")):
            before = len(upstream.calls)
            assert request(replica, "PUT", aliases[name], payload=b"first", headers=binary).status_code == 202
            assert request(replica, "PUT", aliases[name], payload=b"second", headers=binary).status_code == 429
            assert len(upstream.calls) == before + 1

    print(f"{engine}: passthrough grants, bytes, rotation, caps, quota and disconnect passed")


if __name__ == "__main__":
    parser = run_signature()
    parser.description = __doc__
    parser.add_argument("--installer", type=Path, help="Verified unpacked JVM installer directory")
    args = parser.parse_args()
    installer = args.installer.resolve(strict=True) if args.installer is not None else None
    if installer is not None and not (installer / "bin" / "clever").is_file():
        parser.error("--installer must contain bin/clever")
    for engine in args.engines or ["h2"]:
        if engine not in {"h2", "postgres", "mysql"}:
            parser.error(f"Unsupported engine {engine}")
        verify(args.jar.resolve(strict=True), engine, installer)

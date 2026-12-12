#!/usr/bin/env python3
"""Verify packaged LLM requests and deferred accounting across a real database restart."""

import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from http.server import ThreadingHTTPServer
import os
from pathlib import Path
import secrets
import signal
import subprocess
import tempfile
import threading
import time
from urllib.error import URLError

from openai import APIStatusError, OpenAI
from smoke_llm_openai_sdk import Provider, api, gateway, setup


class HeldProvider(Provider):
    def do_GET(self):
        self.server.calls.append((self.path, self.headers, None))
        self.send_error(405, "Model discovery must stay local")

    def do_POST(self):
        if self.server.hold.is_set():
            self.server.arrived.set()
            if not self.server.release.wait(15):
                raise TimeoutError("Held provider response was not released")
        super().do_POST()


def assert_policy_changed(error):
    assert error.status_code == 409 and error.code == "policy_changed", error
    body = error.response.json()
    assert body == {"error": {"code": "policy_changed", "outcome": "unknown", "retryable": False}}, body
    assert body["error"]["retryable"] is False
    assert error.response.headers.get("x-should-retry") == "false"
    assert error.response.headers.get("content-type") == "application/json; charset=utf-8"
    assert "no-store" in {
        value.strip().lower() for value in error.response.headers.get("cache-control", "").split(",")
    }


def wait_for_chat(client, upstream):
    """Observe the final bootstrap token and grant before the single warm inference."""
    deadline = time.monotonic() + 15
    while True:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError("Bootstrap caller snapshot did not become ready")
        try:
            models = client.models.list(timeout=min(5, remaining))
        except APIStatusError as error:
            if error.status_code == 409:
                assert_policy_changed(error)
            elif error.status_code == 401:
                assert error.code == "invalid_api_key" and error.response.json() == {"error": {
                    "type": "authentication_error", "code": "invalid_api_key", "param": None,
                    "message": "A valid Clever API token is required.",
                }}, error
            elif error.status_code == 503:
                assert error.response.json() == {"detail": "Data-plane snapshot unavailable"}, error
            else:
                raise
        else:
            assert [model.id for model in models.data] == ["chat"], "Unexpected bootstrap model grants"
            return
        finally:
            assert not upstream.calls, "Model discovery dispatched upstream"
        time.sleep(0.1)


def verify(jar, engine, container):
    prefix = "POSTGRES" if engine == "postgresql" else "MYSQL"
    settings = {
        "CLEVER_DB_DIALECT": engine,
        "CLEVER_DB_URL": os.environ[f"CLEVER_TEST_{prefix}_URL"],
        "CLEVER_DB_USER": os.environ[f"CLEVER_TEST_{prefix}_USER"],
        "CLEVER_DB_PASSWORD": os.environ[f"CLEVER_TEST_{prefix}_PASSWORD"],
        "CLEVER_JWT_SECRET": secrets.token_urlsafe(48),
        "CLEVER_ENCRYPTION_KEY": base64.b64encode(os.urandom(32)).decode(),
        "CLEVER_BOOTSTRAP_ADMIN_PASSWORD": secrets.token_urlsafe(32),
        "CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN": secrets.token_urlsafe(32),
        "CLEVER_SNAPSHOT_REFRESH_INTERVAL_MS": "250",
        # This restart scenario explicitly allocates time for database recovery. The default
        # retry budget is lower; its exhaustion and drop behavior is tested separately.
        "CLEVER_LLM_USAGE_WRITE_MAX_RETRIES": "120",
        "CLEVER_UPSTREAM_REQUEST_TIMEOUT_MS": "20000",
    }
    if engine == "mysql":
        settings["CLEVER_MYSQL_DRIVER_JAR"] = os.environ["CLEVER_MYSQL_DRIVER_JAR"]

    with ExitStack() as stack:
        upstream = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), HeldProvider))
        upstream.calls = []
        upstream.hold = threading.Event()
        upstream.arrived = threading.Event()
        upstream.release = threading.Event()
        threading.Thread(target=upstream.serve_forever, daemon=True).start()
        stack.callback(upstream.shutdown)
        root = Path(stack.enter_context(tempfile.TemporaryDirectory()))
        base, session, process = stack.enter_context(gateway(jar, root, settings))
        human_token = setup(base, session, f"http://127.0.0.1:{upstream.server_port}/v1/", secrets.token_urlsafe(32),
                            team_name="outage-" + secrets.token_hex(5))
        team, = human_token["token"]["teams"]
        status, token = api(base, "POST", "/tokens", {
            "name": "outage-bootstrap", "team_id": team, "permissions": ["llm.invoke"],
            "allowed_model_ids": human_token["token"]["allowed_model_ids"],
        }, bearer=settings["CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN"])
        assert status == 201, (status, token)
        assert token["token"]["subject"] == "bootstrap"
        client = stack.enter_context(OpenAI(base_url=base + "/v1", api_key=token["access_token"], max_retries=0,
                                           timeout=5))
        human_client = stack.enter_context(OpenAI(base_url=base + "/v1", api_key=human_token["access_token"],
                                                 max_retries=0, timeout=20))
        args = {"model": "chat", "messages": [{"role": "user", "content": "outage"}]}

        wait_for_chat(client, upstream)
        warm = client.chat.completions.create(**args)
        assert warm.usage.total_tokens == 5
        assert len(upstream.calls) == 1, f"{engine}: expected exactly one warm inference"

        stopped = True
        try:
            subprocess.run(["docker", "stop", "--time", "1", container], check=True, capture_output=True)
            # Exceed the normal snapshot age while retaining the configured outage window.
            time.sleep(6)
            before = len(upstream.calls)
            # Human-delegated tokens require the live authorization store even with a warm snapshot.
            # The pool can wait 10 seconds before reporting that the database is unavailable.
            try:
                human_client.chat.completions.create(**args)
            except APIStatusError as error:
                assert error.status_code == 503, (error.status_code, error.code)
            else:
                raise AssertionError(f"{engine}: human-delegated token was accepted during the outage")
            assert len(upstream.calls) == before, f"{engine}: human request dispatched during the outage"
            requests = []
            for _ in range(2):
                response = client.chat.completions.with_raw_response.create(**args)
                assert response.parse().usage.total_tokens == 5
                requests.append(response.headers["x-clever-request-id"])
            assert len(upstream.calls) == before + 2 and process.poll() is None
        finally:
            if stopped:
                subprocess.run(["docker", "start", container], check=True, capture_output=True)

        # Each acknowledged outage request must reach durable settlement exactly once.
        deadline = time.monotonic() + 60
        pending = set(requests)
        while pending and time.monotonic() < deadline:
            for request_id in tuple(pending):
                try:
                    status, result = api(base, "GET", f"/teams/{team}/llm/usage/attempts?request_id={request_id}",
                                         bearer=session)
                except (URLError, TimeoutError):
                    continue
                if status != 200:
                    continue
                attempts = result["attempts"]
                if len(attempts) == 1 and attempts[0]["outcome"] == "success":
                    assert attempts[0]["tokens"]["total"] == 5
                    pending.remove(request_id)
            if pending:
                time.sleep(0.25)
        assert not pending, f"{engine}: deferred settlements did not recover"

        # Force revocation after the provider has received a request but before its reply.
        # Once revocation is observed, an already-sent request is either rejected as 401
        # or reported as a non-retryable unknown outcome if its HTTP policy changed.
        # A new request must be rejected without dispatch.
        before = len(upstream.calls)
        upstream.hold.set()
        with ThreadPoolExecutor(max_workers=1) as executor:
            inflight = executor.submit(client.with_options(timeout=25).chat.completions.create, **args)
            try:
                assert upstream.arrived.wait(10), f"{engine}: provider did not receive the held request"
                status, _ = api(base, "DELETE", "/tokens/" + token["token"]["id"], bearer=session)
                assert status == 204
                deadline = time.monotonic() + 10
                while True:
                    try:
                        client.models.list()
                    except APIStatusError as error:
                        if error.status_code == 401:
                            assert error.code == "invalid_api_key"
                            break
                        if error.status_code == 409:
                            assert_policy_changed(error)
                        else:
                            assert error.status_code == 503, (error.status_code, error.code)
                    # HeldProvider records the chat only after its response is released.
                    assert len(upstream.calls) == before, f"{engine}: model lookup dispatched upstream"
                    if time.monotonic() >= deadline:
                        raise AssertionError(f"{engine}: revoked caller remained usable")
                    time.sleep(0.1)
            finally:
                upstream.hold.clear()
                upstream.release.set()
            try:
                inflight.result(timeout=10)
            except APIStatusError as error:
                if error.status_code == 409:
                    assert_policy_changed(error)
                else:
                    assert (error.status_code, error.code) == (401, "invalid_api_key")
            else:
                raise AssertionError(f"{engine}: response after observed revocation was accepted")
        assert len(upstream.calls) == before + 1, f"{engine}: held request dispatch count changed"
        for _ in range(2):
            before = len(upstream.calls)
            try:
                client.chat.completions.create(**args)
            except APIStatusError as error:
                assert (error.status_code, error.code) == (401, "invalid_api_key")
            else:
                raise AssertionError(f"{engine}: revoked caller was accepted")
            assert len(upstream.calls) == before, f"{engine}: request sent after revocation was observed"
        print(f"PASS {engine}: database restart, outage requests, async settlement and revocation")


def interrupted(signum, _frame):
    raise SystemExit(128 + signum)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, interrupted)
    parser = argparse.ArgumentParser()
    parser.add_argument("jar")
    parser.add_argument("engine", choices=("postgresql", "mysql"))
    parser.add_argument("container")
    options = parser.parse_args()
    verify(Path(options.jar).resolve(strict=True), options.engine, options.container)

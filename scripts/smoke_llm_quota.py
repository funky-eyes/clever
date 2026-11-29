#!/usr/bin/env python3
"""Exercise shared LLM quotas with two Clever JVMs and a disposable PostgreSQL database."""
import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, contextmanager
import os
from pathlib import Path
import secrets
import subprocess
import tempfile
import threading
import time

from httpx import RemoteProtocolError
from openai import APIError, APIStatusError, OpenAI
from smoke_llm_openai_sdk import Provider, ThreadingHTTPServer, api, gateway, setup


@contextmanager
def hold_model_policy(jar, root, team, model):
    # Use the PostgreSQL driver already packaged with Clever. EOF releases the single test row.
    src = root / "HoldPolicy.java"
    src.write_text('''
        import java.sql.*;
        class HoldPolicy {
            public static void main(String[] args) throws Exception {
                var env = System.getenv();
                try (var db = DriverManager.getConnection(env.get("CLEVER_TEST_POSTGRES_URL"),
                        env.get("CLEVER_TEST_POSTGRES_USER"), env.get("CLEVER_TEST_POSTGRES_PASSWORD"))) {
                    db.setAutoCommit(false);
                    try (var s = db.prepareStatement("SELECT 1 FROM clever_llm_quota WHERE team_id=? AND scope_kind='MODEL' AND target_id=? FOR UPDATE")) {
                        s.setString(1,args[0]); s.setString(2,args[1]);
                        try (var r = s.executeQuery()) { if (!r.next()) throw new IllegalStateException(); }
                        System.out.println("locked"); System.out.flush();
                        System.in.read(); db.rollback();
                    }
                }
            }
        }
    ''')
    java = str(Path(os.environ["JAVA_HOME"]) / "bin/java") if os.environ.get("JAVA_HOME") else "java"
    with subprocess.Popen([java, "-cp", str(jar), str(src), team, model],
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE) as proc:
        try:
            assert proc.stdout.readline() == b"locked\n"
            yield
        finally:
            proc.stdin.close()
            proc.wait(timeout=10)


def verify(jar):
    url = os.environ["CLEVER_TEST_POSTGRES_URL"]
    settings = {
        "CLEVER_DB_DIALECT": "postgresql",
        "CLEVER_DB_URL": url + ("&" if "?" in url else "?") + "options=-c%20lock_timeout%3D1000ms",
        "CLEVER_DB_USER": os.environ["CLEVER_TEST_POSTGRES_USER"],
        "CLEVER_DB_PASSWORD": os.environ["CLEVER_TEST_POSTGRES_PASSWORD"],
        "CLEVER_JWT_SECRET": secrets.token_urlsafe(48),
        "CLEVER_ENCRYPTION_KEY": base64.b64encode(os.urandom(32)).decode(),
        "CLEVER_BOOTSTRAP_ADMIN_PASSWORD": secrets.token_urlsafe(32),
        "CLEVER_UPSTREAM_REQUEST_TIMEOUT_MS": "4000",
    }
    with ExitStack() as stack:
        provider = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Provider))
        provider.calls = []
        provider.cancelled = threading.Event()
        threading.Thread(target=provider.serve_forever, daemon=True).start()
        stack.callback(provider.shutdown)
        roots = [Path(stack.enter_context(tempfile.TemporaryDirectory())) for _ in range(2)]
        first, admin, proc = stack.enter_context(gateway(jar, roots[0], settings))
        second, _, _ = stack.enter_context(gateway(jar, roots[1], settings))
        issued = setup(first, admin, f"http://127.0.0.1:{provider.server_port}", secrets.token_urlsafe(24),
                       "quota-" + secrets.token_hex(8))
        token = issued["token"]
        team, = token["teams"]
        model, = token["allowed_model_ids"]
        caller = f"/teams/{team}/llm/quotas/callers/{token['id']}"
        alias = f"/teams/{team}/llm/quotas/models/{model}"
        sdk = [stack.enter_context(OpenAI(base_url=base + "/v1", api_key=issued["access_token"], max_retries=0))
               for base in (first, second)]

        def chat(i, mode="ok", stream=False):
            return sdk[i].chat.completions.create(model="chat", stream=stream,
                                                  messages=[{"role": "user", "content": mode}])

        def attempt(i):
            try:
                chat(i)
                return 200, None, None
            except APIStatusError as e:
                return e.status_code, e.code, e.response.headers.get("retry-after")

        def replace(path, version, **limits):
            status, policy = api(second, "PUT", path, {"version": version, **limits}, admin)
            assert status == 200 and policy["version"] == version + 1, (status, policy)

        assert api(first, "GET", alias, bearer=admin)[1]["version"] == 0
        assert api(first, "PUT", alias, {"version": 0, "rpm": 0}, admin)[0] == 400
        assert api(first, "PUT", caller, {"version": 0, "rpm": 1}, issued["access_token"])[0] == 403
        replace(caller, 0, daily_tokens=1)
        replace(alias, 0, rpm=1000)
        assert api(first, "PUT", alias, {"version": 0}, admin)[0] == 409
        with ThreadPoolExecutor(2) as threads:
            gate = threading.Barrier(2)
            def race(i):
                gate.wait()
                return attempt(i)
            results = list(threads.map(race, (0, 1)))
        assert sorted(r[0] for r in results) == [200, 429] and len(provider.calls) == 1, results
        denied = next(r for r in results if r[0] == 429)
        assert denied[1] == "quota_exceeded" and 1 <= int(denied[2]) <= 86400
        again = attempt(1)
        assert again[:2] == denied[:2] and abs(int(again[2]) - int(denied[2])) <= 2
        assert len(provider.calls) == 1
        # The first call overran its provision by four tokens. Missing usage retains one.
        replace(caller, 1, daily_tokens=6)
        assert chat(0, "missing-usage").usage is None
        assert attempt(1)[:2] == (429, "quota_exceeded") and len(provider.calls) == 2
        replace(caller, 2)
        replace(alias, 1, concurrency=1)
        with hold_model_policy(jar, roots[0], team, model):
            assert attempt(1) == (503, "usage_unavailable", None) and len(provider.calls) == 2
        with chat(0, "abort", stream=True) as stream:
            assert next(stream).choices[0].delta.content
            assert attempt(1) == (429, "quota_exceeded", None) and len(provider.calls) == 3
        assert provider.cancelled.wait(3)
        for _ in range(50):
            observed = attempt(1)
            if observed[0] == 200:
                break
            assert observed == (429, "quota_exceeded", None)
            time.sleep(.05)
        assert observed[0] == 200 and len(provider.calls) == 4
        with chat(1, "abort", stream=True) as stream:
            assert next(stream).choices[0].delta.content
            try:
                list(stream)
            except (APIError, RemoteProtocolError):
                # After the first chunk the overall deadline can close the HTTP body.
                pass
            else:
                raise AssertionError("Expected an upstream stream timeout")
        usage_path = f"/teams/{team}/llm/usage?caller_id={token['id']}&model_id={model}"
        for _ in range(50):
            status, usage = api(first, "GET", usage_path, bearer=admin)
            assert status == 200
            if usage["outcomes"]["timeout"] == 1:
                break
            time.sleep(.05)
        assert usage["outcomes"]["timeout"] == 1 and usage["usage_states"]["pending"] == 0
        for _ in range(50):
            observed = attempt(1)
            if observed[0] == 200:
                break
            assert observed == (429, "quota_exceeded", None)
            time.sleep(.05)
        assert observed[0] == 200 and len(provider.calls) == 6
        with chat(0, "abort", stream=True) as stream:
            assert next(stream).choices[0].delta.content
            proc.kill()
            proc.wait(timeout=5)
            assert attempt(1) == (429, "quota_exceeded", None) and len(provider.calls) == 7
            deadline = time.monotonic() + 8
            while time.monotonic() < deadline:
                observed = attempt(1)
                if observed[0] == 200:
                    break
                assert observed == (429, "quota_exceeded", None)
                time.sleep(.1)
            assert observed[0] == 200 and len(provider.calls) == 8
        print("PASS shared last slot, zero denied dispatches, stable reset, token overrun/missing usage, "
              "503 on store timeout, client abort, timeout and SIGKILL lease recovery; eight upstream calls")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    verify(parser.parse_args().jar.resolve())

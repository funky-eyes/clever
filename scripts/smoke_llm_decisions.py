#!/usr/bin/env python3
"""Exercise both decision wire formats against a packaged JVM and a loopback Decisions provider."""

import argparse
import base64
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import tempfile
import threading
import time

import httpx

from smoke_llm_openai_sdk import api, gateway, wait_caller_snapshots


ALIAS = "ticket-review"
MODEL = "gpt-6-luna"
TEXT = "A service ticket requests an invoice dated tomorrow."
QUESTIONS = [
    {"name": "urgent", "type": "predicate", "instructions": "Is this urgent?"},
    {"name": "desk", "type": "choice", "instructions": "Select a desk.",
     "choices": [{"value": "support", "description": "Support"}, {"value": "sales", "description": "Sales"}]},
    {"name": "priority", "type": "score", "instructions": "Rate priority.",
     "levels": [{"label": "low"}, {"label": "high"}]},
]
SYSTEM_QUESTIONS = {
    "urgent": {"type": "noul", "instructions": "Is this urgent?",
               "criteria": {"true": "Due now", "false": "Can wait"}},
    "desk": {"type": "choice", "instructions": "Select a desk.",
             "criteria": {"support": "Support", "sales": "Sales"}},
    "priority": {"type": "score", "instructions": "Rate priority.", "criteria": ["low", "high"]},
}
USAGE = {"input_tokens": 12, "output_tokens": 6, "total_tokens": 18,
         "input_tokens_details": {"cached_tokens": 2, "cache_write_tokens": 1},
         "output_tokens_details": {"reasoning_tokens": 1}}


class Provider(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply(self, status, body):
        payload = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.server.calls.append(body)
        if (self.path != "/v1/decisions" or self.headers.get_all("Authorization") != ["Bearer " + self.server.key]
                or self.headers.get("X-Caller-Private") or body.get("model") != MODEL):
            self.reply(400, {"error": {"message": "wrong fixture binding"}})
            return
        mode = self.server.mode
        if mode == "busy":
            self.reply(429, {"error": {"message": "fixture capacity limit"}})
            return
        answers = [
            {"type": "predicate", "name": "urgent", "probability": 0.3},
            {"type": "choice", "name": "desk", "choice": "sales", "confidence": 0.7,
             "probabilities": [{"value": "sales", "probability": 0.7}, {"value": "support", "probability": 0.3}]},
            {"type": "score", "name": "priority", "score": 0.9, "confidence": 0.9,
             "probabilities": [{"value": 1, "label": "high", "probability": 0.9},
                               {"value": 0, "label": "low", "probability": 0.1}]},
        ]
        if mode == "reverse":
            answers.reverse()
        elif mode == "invalid":
            answers[0]["probability"] = 1.5
        elif mode == "refused":
            answers[0] = {"type": "refusal", "name": "urgent"}
        self.reply(200, {"model": MODEL, "answers": answers, "usage": USAGE})


def verify(jar, engine):
    settings = {"CLEVER_SNAPSHOT_REFRESH_INTERVAL_MS": "250",
                "CLEVER_JWT_SECRET": secrets.token_urlsafe(48),
                "CLEVER_ENCRYPTION_KEY": base64.b64encode(os.urandom(32)).decode(),
                "CLEVER_BOOTSTRAP_ADMIN_PASSWORD": "A1!" + secrets.token_urlsafe(24)}
    if engine != "h2":
        prefix = "CLEVER_TEST_" + engine.upper() + "_"
        settings.update(CLEVER_DB_DIALECT="postgresql" if engine == "postgres" else "mysql",
                        CLEVER_DB_URL=os.environ[prefix + "URL"], CLEVER_DB_USER=os.environ[prefix + "USER"],
                        CLEVER_DB_PASSWORD=os.environ[prefix + "PASSWORD"])
    if engine == "mysql":
        settings["CLEVER_MYSQL_DRIVER_JAR"] = os.environ["CLEVER_MYSQL_DRIVER_JAR"]

    with ExitStack() as stack:
        def provider():
            server = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Provider))
            server.calls, server.mode, server.key = [], "success", secrets.token_urlsafe(28)
            threading.Thread(target=server.serve_forever, daemon=True).start()
            stack.callback(server.shutdown)
            return server

        def replica():
            directory = Path(stack.enter_context(tempfile.TemporaryDirectory()))
            return stack.enter_context(gateway(jar, directory, settings, startup_timeout=150))

        primary, backup = provider(), provider()
        first, admin, process = replica()
        second = first
        if engine != "h2":
            second, _, peer = replica()
            assert peer.pid != process.pid and first != second

        def manage(method, path, data=None, expected=200):
            code, value = api(first, method, path, data, admin)
            assert code == expected, (method, path, code, expected)
            return value

        def token(team, grants):
            bearer = manage("POST", "/tokens", {"name": "decision-" + secrets.token_hex(5), "team_id": team,
                          "permissions": ["llm.invoke"], "allowed_model_ids": grants}, 201)["access_token"]
            wait_caller_snapshots((first, second), bearer)
            return bearer

        team = manage("POST", "/teams", {"name": "decisions-" + secrets.token_hex(8)}, 201)["id"]
        tenant = manage("POST", "/teams", {"name": "other-" + secrets.token_hex(8)}, 201)["id"]
        root = f"/teams/{team}/llm/"
        providers = []
        for label, target in [("primary", primary), ("backup", backup)]:
            providers.append(manage("POST", root + "providers", {"name": label, "adapter": "openai",
                                    "base_url": f"http://127.0.0.1:{target.server_port}/v1",
                                    "secret": target.key}, 201)["id"])
        spec = {"name": ALIAS, "capability": "decisions", "provider_model": MODEL, "provider_id": providers[0]}
        model = manage("POST", root + "models", spec, 201)["id"]
        other = manage("POST", root + "providers", {"name": "unsupported", "adapter": "anthropic",
                       "base_url": f"http://127.0.0.1:{primary.server_port}/v1", "secret": primary.key}, 201)["id"]
        manage("POST", root + "models", dict(spec, name="unsupported", provider_id=other), 400)
        chat = manage("POST", root + "models", dict(spec, name="chat", capability="chat"), 201)["id"]
        route = root + "models/" + model + "/fallbacks"
        manage("PUT", route, {"version": manage("GET", route)["version"],
                              "targets": [{"provider_id": providers[1], "provider_model": MODEL}]})
        bearer = token(team, [model, chat])
        limited, external = token(team, [chat]), token(tenant, [])
        http = stack.enter_context(httpx.Client(timeout=10, trust_env=False))
        native = {"model": ALIAS, "input": TEXT, "questions": QUESTIONS}
        system = {"model": ALIAS, "state": TEXT, "questions": SYSTEM_QUESTIONS}

        def invoke(base, path, body, key=bearer, expected=200):
            response = http.post(base + "/v1/" + path, json=body,
                                 headers={"Authorization": "Bearer " + key, "X-Caller-Private": "test-only"})
            assert response.status_code == expected, (path, response.status_code, response.text, expected)
            return response.json()

        out = invoke(first, "decisions", native)
        assert primary.calls == [dict(native, model=MODEL)] and not backup.calls
        assert out["model"] == ALIAS and out["usage"] == USAGE
        assert [a["name"] for a in out["answers"]] == ["urgent", "desk", "priority"]
        assert out["answers"][0]["probability"] == 0.3
        assert out["answers"][1]["choice"] == "sales" and out["answers"][2]["score"] == 0.9

        out = invoke(second, "systemone", system)
        assert out["model"] == ALIAS and out["usage"] == {"input_tokens": 12, "output_tokens": 6}
        answers = out["answers"]
        assert set(answers) == set(SYSTEM_QUESTIONS) and answers["urgent"]["noul"] == 0.3
        assert answers["desk"]["choice"] == "sales" and answers["desk"]["probabilities"] == {"sales": 0.7, "support": 0.3}
        assert answers["priority"]["score"] == 0.9 and answers["priority"]["legend"] == {"0": "low", "1": "high"}
        assert answers["priority"]["probabilities"] == {"0": 0.1, "1": 0.9}
        wire = primary.calls[-1]
        assert set(wire) == {"model", "input", "questions"} and wire["input"] == TEXT
        assert [q["name"] for q in wire["questions"]] == ["urgent", "desk", "priority"]
        assert [q["type"] for q in wire["questions"]] == ["predicate", "choice", "score"]
        assert all(part in wire["questions"][0]["instructions"] for part in ["Is this urgent?", "Due now", "Can wait"])
        assert wire["questions"][1]["choices"] == QUESTIONS[1]["choices"]
        assert wire["questions"][2]["levels"] == QUESTIONS[2]["levels"]

        deadline = time.monotonic() + 15
        while True:
            status, usage = api(second, "GET", root + "usage?model_id=" + model, bearer=admin)
            assert status == 200, status
            if ((usage["requests"], usage["attempts"]) == (2, 2)
                    and usage["usage_states"]["pending"] == 0
                    and usage["tokens"]["total"] == 36):
                break
            assert time.monotonic() < deadline, usage
            time.sleep(0.1)
        assert status == 200 and (usage["requests"], usage["attempts"]) == (2, 2), usage
        assert all(usage["tokens"][k] == n for k, n in [("input", 24), ("output", 12), ("total", 36), ("cached", 4)]), usage
        for mode in ["reverse", "invalid"]:
            primary.mode = mode
            before = len(primary.calls)
            invoke(second, "decisions", native, expected=502)
            assert len(primary.calls) == before + 1 and not backup.calls
        primary.mode = "refused"
        assert invoke(first, "decisions", native)["answers"][0]["type"] == "refusal"
        assert set(invoke(second, "systemone", system)["answers"]) == {"desk", "priority"}
        before = len(primary.calls)
        for key in [limited, external]:
            invoke(second, "decisions", native, key, expected=403)
        invoke(second, "decisions", dict(native, model="chat"), expected=403)
        invoke(second, "systemone", dict(system, questions={"q": {"type": "score", "criteria": ["only"]}}), expected=400)
        invoke(second, "decisions", dict(native, stream=True), expected=400)
        assert len(primary.calls) == before and not backup.calls

        primary.mode = "busy"
        result = invoke(second, "systemone", system)
        assert result["model"] == ALIAS and result["answers"]["desk"]["choice"] == "sales"
        assert len(primary.calls) == before + 1 and backup.calls == [primary.calls[-1]]
        print(f"PASS {engine}: Decisions and System One HTTP, answer order/key/usage, grants, "
              "zero-dispatch input rejection, malformed billable results without replay and 429 failover")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    parser.add_argument("engines", nargs="*", metavar="h2|postgres|mysql")
    args = parser.parse_args()
    for selected in args.engines or ["h2"]:
        if selected not in {"h2", "postgres", "mysql"}:
            parser.error("Unsupported database " + selected)
        verify(args.jar.resolve(strict=True), selected)

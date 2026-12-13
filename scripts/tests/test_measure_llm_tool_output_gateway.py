import base64
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import unittest
from urllib.parse import parse_qs, urlsplit
from uuid import UUID, uuid4

SCRIPTS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))
from llm_tool_output_fixture import fixture_text
from measure_llm_tool_output_gateway import tool_result

TEAM = str(uuid4())
PROVIDER = str(uuid4())
MANAGER = "manager-test-secret"
CLI = r'''#!INTERPRETER
import json
import os
from pathlib import Path
import re
import sys
from urllib.error import HTTPError
from urllib.request import Request, urlopen

assert not any(key.startswith("CLEVER_EXPERIMENT_") or key == "OPENAI_API_KEY" for key in os.environ)
if "--version" in sys.argv:
    print("test-cli 1.2.3")
    sys.exit(0)

claude = "ANTHROPIC_BASE_URL" in os.environ
if claude:
    assert sys.argv[sys.argv.index("--allowedTools") + 1] == "Read"
    assert sys.argv[sys.argv.index("--max-turns") + 1] == "3"
    assert sys.argv[sys.argv.index("--setting-sources") + 1] == ""
    assert Path(os.environ["HOME"]).resolve() == Path.cwd()
    url = os.environ["ANTHROPIC_BASE_URL"] + "/v1/messages?beta=true"
    token = os.environ["ANTHROPIC_AUTH_TOKEN"]
    alias = os.environ["ANTHROPIC_MODEL"]
else:
    assert "--ignore-user-config" in sys.argv and "--ignore-rules" in sys.argv
    assert sys.argv[sys.argv.index("--sandbox") + 1] == "read-only"
    url = re.search(r'model_providers.clever.base_url="([^"]+)"', " ".join(sys.argv)).group(1) + "/responses"
    token = os.environ["CLEVER_LLM_TOKEN"]
    alias = sys.argv[sys.argv.index("--model") + 1]

root = Path.cwd() if claude else Path(sys.argv[sys.argv.index("--cd") + 1])
assert not token.startswith("header.")
fixture = root / "fixture.log"
text = fixture.read_text(encoding="utf-8")

def post(body):
    payload = json.dumps({"model": alias, **body}).encode()
    request = Request(url, data=payload, headers={"Authorization": "Bearer " + token})
    with urlopen(request, timeout=3) as response:
        assert response.headers["X-Clever-Request-Id"]
        response.read()

try:
    if claude:
        post({"messages": []})
        post({"messages": [
            {"role": "assistant", "content": [
                {"type": "tool_use", "name": "Read", "id": "tool_1", "input": {"file_path": str(fixture)}}]},
            {"role": "user", "content": [
                {"type": "tool_result", "tool_use_id": "tool_1", "content": text}]}]})
    else:
        post({"input": [], "store": False})
        post({"input": [
            {"type": "function_call", "name": "exec_command", "call_id": "call_1",
             "arguments": json.dumps({"cmd": "/bin/cat fixture.log"})},
            {"type": "function_call_output", "call_id": "call_1",
             "output": "Wall time: 0 seconds\nProcess exited with code 0\n\nOutput:\n" + text}], "store": False})
except HTTPError:
    print("Private failure body and " + token, file=sys.stderr)
    sys.exit(9)
if text.startswith("Search results"):
    assert "decode_worker" in sys.argv[-1]
    answer = "src/worker.py:37"
elif text.startswith("Running tests"):
    assert "corrected Python assert" in sys.argv[-1]
    answer = "assert accepts(8) is True" if claude else "assert accepts(8) is False"
else:
    answer = "\n".join(text.splitlines()[-3:])
print(json.dumps({"type": "result", "result": answer}) if claude else answer)
'''


def token(caller, scope=TEAM, admin=False):
    body = {"iss": "clever", "token_use": "api", "jti": caller, "is_admin": admin,
            "permissions": ["llm.invoke"], "teams": [scope]}
    payload = base64.urlsafe_b64encode(json.dumps(body).encode()).decode().rstrip("=")
    return f"header.{payload}.signature"


class Gateway(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def send_json(self, value, code=200, request_id=None):
        raw = json.dumps(value).encode()
        self.send_response(code)
        self.send_header("Content-Length", str(len(raw)))
        if request_id:
            self.send_header("X-Clever-Request-ID", request_id)
        if code == 302:
            self.send_header("Location", f"http://127.0.0.1:{self.server.server_port}/unexpected-redirect")
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self):
        path = urlsplit(self.path)
        actor = self.headers.get("Authorization")
        self.server.gets.append(path.path)
        if path.path == "/v1/models" and actor in self.server.callers:
            alias = self.server.callers[actor][2]
            code = 302 if self.server.redirect else 200
            self.send_json({"data": [{"id": "wrong" if self.server.wrong_alias else alias}]}, code)
            return
        query = parse_qs(path.query)
        request_id = query.get("request_id", [None])[0]
        record = self.server.rows.get(request_id)
        if path.path == "/v1/request-explanations":
            owns = record and record["actor"] == actor and not self.server.wrong_owner
            self.send_json({"request_id": request_id,
                            **({"explanation": {"alias": record["alias"]}} if owns else {})})
        elif actor == "Bearer " + MANAGER and path.path == f"/teams/{TEAM}/llm/usage/attempts":
            self.send_json({"request_id": request_id, "attempts": [] if record is None else record["attempts"]})
        elif actor == "Bearer " + MANAGER and path.path == f"/teams/{TEAM}/llm/usage":
            caller, = query["caller_id"]
            admitted = [row for row in self.server.rows.values() if row["caller"] == caller and row["attempts"]]
            attempts = [attempt for row in admitted for attempt in row["attempts"]]
            tokens = {}
            for field in ("input", "output", "total"):
                known = [row["tokens"][field] for row in attempts if row["tokens"][field] is not None]
                tokens[field] = sum(known) if known else None
            tokens["cached"] = None
            self.send_json({"requests": len(admitted), "attempts": len(attempts),
                            "tokens": tokens, "usage_states": {"pending": 0}})
        else:
            self.send_json({}, 403)

    def do_POST(self):
        actor = self.headers["Authorization"]
        client, arm, alias, caller = self.server.callers[actor]
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        previous = sum(row["actor"] == actor for row in self.server.rows.values())
        self.server.posts.append((client, arm, body["model"]))
        request_id = str(uuid4())
        fails = self.server.fail_codex and client == "codex" and arm == "collapsed" and previous % 2 == 1
        missing = (client == "claude" and arm == "collapsed" and previous % 2 == 1
                   or self.server.no_usage and client == "codex")
        attempts = [] if fails else [{
            "attempt": 1, "alias": alias, "provider_id": PROVIDER, "provider_model": f"{client}-test-model",
            "usage_state": "unavailable" if missing else "provider_reported", "outcome": "success",
            "tokens": {"input": None if missing else 5, "output": None if missing else 2,
                       "total": None if missing else 7},
        }]
        self.server.rows[request_id] = {"actor": actor, "alias": alias, "caller": caller, "attempts": attempts}
        if self.server.withhold_headers:
            self.server.release_headers.wait(20)
            return
        self.send_json({"never_output": actor}, 429 if fails else 200, request_id)


class ApprovedGatewayExperimentTest(unittest.TestCase):
    def setUp(self):
        self.gateway = ThreadingHTTPServer(("127.0.0.1", 0), Gateway)
        self.gateway.rows = {}
        self.gateway.gets = []
        self.gateway.posts = []
        self.gateway.callers = {}
        self.gateway.redirect = self.gateway.wrong_alias = self.gateway.wrong_owner = False
        self.gateway.fail_codex = self.gateway.no_usage = False
        self.gateway.withhold_headers = False
        self.gateway.release_headers = threading.Event()
        safe_env = ("PATH", "LANG", "LC_ALL", "TERM", "SHELL", "USER", "LOGNAME")
        self.env = {key: os.environ[key] for key in safe_env if key in os.environ}
        self.env.update(CLEVER_EXPERIMENT_MANAGER_TOKEN=MANAGER, OPENAI_API_KEY="never-inherit")
        for client in ("claude", "codex"):
            for arm in ("baseline", "collapsed"):
                caller = str(uuid4())
                bearer = token(caller)
                self.env[f"CLEVER_EXPERIMENT_{client.upper()}_{arm.upper()}_TOKEN"] = bearer
                self.gateway.callers["Bearer " + bearer] = (client, arm, client + "-alias", caller)

        self.dir = tempfile.TemporaryDirectory()
        self.addCleanup(self.dir.cleanup)
        self.cli = Path(self.dir.name, "fake-cli")
        self.cli.write_text(CLI.replace("INTERPRETER", sys.executable), encoding="utf-8")
        self.cli.chmod(0o700)
        threading.Thread(target=self.gateway.serve_forever, daemon=True).start()
        self.addCleanup(self.gateway.server_close)
        self.addCleanup(self.gateway.shutdown)
        self.addCleanup(self.gateway.release_headers.set)

    def run_experiment(self, pairs=1, task=None):
        return subprocess.run(
            [sys.executable, str(SCRIPTS / "measure_llm_tool_output_gateway.py"),
             "--gateway", f"http://127.0.0.1:{self.gateway.server_port}", "--team", TEAM,
             "--claude-alias", "claude-alias", "--codex-alias", "codex-alias",
             "--claude", str(self.cli), "--codex", str(self.cli), "--pairs", str(pairs),
             *(["--task", task] if task else [])],
            env=self.env, text=True, capture_output=True, timeout=35,
        )

    def test_task_selection_grades_both_clients_and_limits_deltas_to_comparable_pairs(self):
        for task in ("locate-code", "fix-test"):
            with self.subTest(task=task):
                self.gateway.rows.clear()
                result = self.run_experiment(task=task)
                self.assertEqual(0, result.returncode, result.stderr)
                report = json.loads(result.stdout)
                self.assertEqual(task, report["task"])
                claude, codex = (lane["pairs"][0] for lane in report["results"])
                for pair in (claude, codex):
                    for arm in pair["arms"]:
                        expected = fixture_text(arm["arm"], task).encode("utf-8")
                        self.assertEqual(len(expected), arm["fixture_bytes"])
                self.assertTrue(claude["comparable"])
                self.assertFalse(claude["provider_token_comparable"])
                self.assertNotIn("collapsed_minus_baseline_tokens", claude)
                if task == "locate-code":
                    self.assertTrue(codex["provider_token_comparable"])
                    self.assertEqual({"input": 0, "output": 0, "total": 0}, codex["collapsed_minus_baseline_tokens"])
                else:
                    self.assertFalse(codex["comparable"])
                    self.assertNotIn("collapsed_minus_baseline_tokens", codex)
                    for arm in codex["arms"]:
                        self.assertEqual(["result_facts"], arm["failures"])

    def test_claude_read_requires_all_fixture_lines_in_order_with_repetitions(self):
        fixture = Path(self.dir.name, "fixture.log")
        fixture.write_text(fixture_text("baseline"), encoding="utf-8")
        lines = fixture.read_text(encoding="utf-8").splitlines()

        def verifies(contents):
            numbered = "\n".join(f"{i}→{line}" for i, line in enumerate(contents, 1))
            body = {"messages": [
                {"role": "assistant", "content": [{"type": "tool_use", "name": "Read", "id": "tool_1",
                                                   "input": {"file_path": str(fixture)}}]},
                {"role": "user", "content": [{"type": "tool_result", "tool_use_id": "tool_1", "content": numbered}]},
            ]}
            return tool_result("claude", body, fixture)[1]

        self.assertTrue(verifies(lines))
        self.assertTrue(verifies(lines + [""]))  # Claude Code also numbers the final empty line.
        self.assertFalse(verifies(lines + ["unexpected"]))
        self.assertFalse(verifies(lines[1:]))
        self.assertFalse(verifies(lines[:1] + lines[2:]))
        self.assertFalse(verifies(lines[::-1]))

    def test_entrypoint_alternates_arms_and_preserves_partial_unavailable_and_failed_results(self):
        self.gateway.fail_codex = self.gateway.no_usage = True
        result = self.run_experiment(2)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertNotIn("Private failure body", result.stdout + result.stderr)
        for value in self.env.values():
            if value.startswith("header.") or value == MANAGER:
                self.assertNotIn(value, result.stdout + result.stderr)
        claude, codex = json.loads(result.stdout)["results"]
        for lane in (claude, codex):
            self.assertEqual(["baseline", "collapsed"], lane["pairs"][0]["order"])
            self.assertEqual(["collapsed", "baseline"], lane["pairs"][1]["order"])
        base, collapsed = claude["pairs"][0]["arms"]
        self.assertTrue(base["task_success"] and collapsed["task_success"])
        self.assertEqual("provider_reported", base["usage"]["state"])
        self.assertEqual("partial", collapsed["usage"]["state"])
        self.assertEqual({"input": 5, "output": 2, "total": 7}, collapsed["usage"]["tokens"])
        self.assertIsNone(collapsed["usage"]["cached_input_delta"])
        self.assertEqual("claude-test-model", base["requests"][0]["attempts"][0]["provider_model"])
        UUID(base["requests"][0]["request_id"])
        self.assertTrue(claude["pairs"][0]["comparable"])
        self.assertFalse(claude["pairs"][0]["provider_token_comparable"])
        base, collapsed = codex["pairs"][0]["arms"]
        self.assertEqual("unavailable", base["usage"]["state"])
        self.assertFalse(collapsed["task_success"])
        self.assertIn("gateway_http", collapsed["failures"])
        self.assertEqual(429, collapsed["requests"][1]["status"])
        self.assertTrue(collapsed["attributed"])
        self.assertFalse(codex["pairs"][0]["comparable"])
        self.assertEqual(16, len(self.gateway.posts))

    def test_wrong_token_or_wrong_alias_fails_before_generation(self):
        key = "CLEVER_EXPERIMENT_CLAUDE_BASELINE_TOKEN"
        previous = self.env[key]
        self.env[key] = token(str(uuid4()), scope=str(uuid4()))
        self.assertEqual(2, self.run_experiment().returncode)
        self.assertEqual([], self.gateway.gets)
        self.env[key] = previous
        self.gateway.wrong_alias = True
        self.assertEqual(2, self.run_experiment().returncode)
        self.assertEqual([], self.gateway.posts)

    def test_gateway_redirect_is_never_followed(self):
        self.gateway.redirect = True
        result = self.run_experiment()
        self.assertEqual(2, result.returncode)
        self.assertNotIn("/unexpected-redirect", self.gateway.gets)
        self.assertEqual([], self.gateway.posts)

    def test_unverified_request_ownership_stops_remaining_arms(self):
        self.gateway.wrong_owner = True
        result = self.run_experiment(2)
        self.assertEqual(1, result.returncode, result.stderr)
        report = json.loads(result.stdout)
        self.assertEqual("incomplete_attribution", report["stopped"])
        self.assertEqual(2, len(self.gateway.posts))

    def test_forwarded_request_without_response_stops_before_the_next_arm(self):
        self.gateway.withhold_headers = True
        result = self.run_experiment(2)
        self.assertEqual(1, result.returncode, result.stderr)
        report = json.loads(result.stdout)
        self.assertEqual("incomplete_attribution", report["stopped"])
        arms = report["results"][0]["pairs"][0]["arms"]
        self.assertEqual(1, len(arms))
        self.assertEqual([], arms[0]["requests"])
        self.assertIn("attribution_failed", arms[0]["failures"])
        self.assertEqual(1, len(self.gateway.posts))


if __name__ == "__main__":
    unittest.main()

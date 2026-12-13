import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import subprocess
import sys
import threading
import unittest
from unittest.mock import Mock, patch
from urllib.error import HTTPError
from urllib.request import Request, urlopen
from uuid import UUID, uuid4

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from llm_tool_output_fixture import observe_inference, settled_usage
from measure_llm_tool_output import measure


class ToolOutputMeasurementTest(unittest.TestCase):
    def test_observer_captures_only_authorized_inference(self):
        request_id = str(uuid4())
        seen = []

        class Fixture(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_POST(self):
                seen.append((self.path, self.rfile.read(int(self.headers["Content-Length"])),
                             self.headers["anthropic-beta"]))
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream")
                self.send_header("X-Clever-Request-ID", request_id)
                self.end_headers()
                self.wfile.write(b"data: {}\n\n")

        with ThreadingHTTPServer(("127.0.0.1", 0), Fixture) as server:
            threading.Thread(target=server.serve_forever, daemon=True).start()
            try:
                with observe_inference(f"http://127.0.0.1:{server.server_port}", "fixture-token") as (base, rows):
                    headers = {"Authorization": "Bearer fixture-token", "anthropic-beta": "fixture-beta"}
                    with urlopen(Request(base + "/v1/messages?beta=true", data=b"{}", headers=headers),
                                 timeout=3) as response:
                        self.assertEqual(response.headers["X-Clever-Request-ID"], request_id)
                        self.assertEqual(response.read(), b"data: {}\n\n")
                    with self.assertRaises(HTTPError) as denied:
                        urlopen(Request(base + "/v1/messages", data=b"{}"), timeout=3)
                    self.assertEqual(denied.exception.code, 401)
                    with self.assertRaises(HTTPError) as forbidden_path:
                        urlopen(Request(base + "/teams/test", data=b"{}", headers=headers), timeout=3)
                    self.assertEqual(forbidden_path.exception.code, 404)
                    self.assertEqual(rows, [(request_id, 200)])
            finally:
                server.shutdown()
        self.assertEqual(seen, [("/v1/messages?beta=true", b"{}", "fixture-beta")])

    def test_usage_waits_for_terminal_rows_and_preserves_unknown_cache(self):
        ids = [str(uuid4()) for _ in range(2)]
        row = {
            "attempt": 1, "alias": "test", "provider_model": "fixture",
            "operation": "responses", "outcome": "success", "usage_state": "provider_reported",
            "tokens": {"input": 5, "output": 2, "total": 7},
        }

        def diagnostics(index, rows):
            return 200, {"request_id": ids[index], "attempts": rows}

        aggregate = {"usage_states": {"pending": 0}, "tokens": {"input": 10, "output": 4, "total": 14, "cached": None}}
        api = Mock(side_effect=[diagnostics(0, [dict(row, usage_state="pending")]),
                                diagnostics(0, [row]), diagnostics(1, [row]), (200, aggregate)])
        result = settled_usage(api, "http://localhost", "admin", "team", "caller", [(i, 200) for i in ids])
        self.assertEqual([row["request_id"] for row in result["attempts"]], ids)
        self.assertEqual(result["tokens"], aggregate["tokens"])
        self.assertEqual(result["provider_reported_attempts"], 2)
        self.assertEqual(api.call_args.args[2], "/teams/team/llm/usage?caller_id=caller")

        aggregate["tokens"]["total"] = 42
        api = Mock(side_effect=[diagnostics(0, [row]), diagnostics(1, [row]), (200, aggregate)])
        with self.assertRaisesRegex(RuntimeError, "did not match"):
            settled_usage(api, "http://localhost", "admin", "team", "caller", [(i, 200) for i in ids])

    @patch("measure_llm_tool_output.subprocess.check_output", return_value="test-cli 1.0\n")
    @patch("measure_llm_tool_output.subprocess.run")
    def test_pairs_alternate_order_and_keep_the_missing_fact_control(self, run, _version):
        def sample(command, **_kwargs):
            variant = command[-1]
            success = variant != "missing-fact"
            row = {"alias": "same", "provider_model": "same", "operation": "responses"}
            body = {"client": "test", "task": command[command.index("--task") + 1], "variant": variant,
                    "task_success": success, "evidence_preserved": success,
                    "tool_output_bytes": 10 if variant == "baseline" else 2, "wall_ms": 42, "tool_calls": 1,
                    "usage": {"source": "loopback_mock", "provider_reported_attempts": 2,
                              "attempts": [dict(row, request_id=str(uuid4())) for _ in range(2)]}}
            return subprocess.CompletedProcess(command, 0, json.dumps(body), "")

        run.side_effect = sample
        result = measure("test", "cli", ["launcher"], 2)
        self.assertEqual([call.args[0][-1] for call in run.call_args_list],
                         ["baseline", "collapsed", "collapsed", "baseline", "missing-fact"])
        self.assertEqual(result["task"], "build-log")
        self.assertEqual(result["cli_version"], "test-cli 1.0")
        self.assertEqual(result["bytes_saved"], 16)
        self.assertTrue(result["missing_fact_rejected"])
        self.assertEqual(len({UUID(row["request_id"]) for pair in result["pairs"]
                              for arm in pair["order"] for row in pair[arm]["usage"]["attempts"]}), 8)

        for task in ("locate-code", "fix-test"):
            with self.subTest(task=task):
                run.reset_mock()
                result = measure("test", "cli", ["launcher"], 1, task)
                self.assertEqual(result["task"], task)
                self.assertTrue(result["missing_fact_rejected"])
                self.assertEqual([call.args[0] for call in run.call_args_list], [
                    ["launcher", "--task", task, "--tool-output-variant", variant]
                    for variant in ("baseline", "collapsed", "missing-fact")
                ])

    @patch("measure_llm_tool_output.subprocess.check_output", return_value="cli 1.0")
    @patch("measure_llm_tool_output.subprocess.run")
    def test_rejects_an_observation_from_another_task(self, run, _version):
        run.return_value.stdout = json.dumps({"client": "test", "variant": "baseline", "task": "build-log"})
        with self.assertRaisesRegex(RuntimeError, "mismatched observation"):
            measure("test", "cli", ["launcher"], 1, "locate-code")


if __name__ == "__main__":
    unittest.main()

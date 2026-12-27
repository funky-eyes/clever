"""Check the exact tool name sent back to the Responses-to-Chat bridge."""

from io import BytesIO
import json
from pathlib import Path
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import Mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from smoke_llm_codex_cli import Provider


class CodexBridgeTest(unittest.TestCase):
    def first_call(self, names):
        payload = json.dumps({
            "model": "responses_bridge", "stream": True, "messages": [],
            "tools": [{"type": "function", "function": {"name": name}} for name in names],
        }).encode()
        handler = Provider.__new__(Provider)
        handler.server = SimpleNamespace(calls={}, key="fixture", output_variant=None)
        handler.path = "/v1/chat/completions"
        handler.headers = {"Content-Length": str(len(payload)), "Authorization": "Bearer fixture",
                           "Accept": "text/event-stream"}
        handler.rfile, handler.wfile = BytesIO(payload), BytesIO()
        handler.send_response, handler.send_header, handler.end_headers = Mock(), Mock(), Mock()
        handler.do_POST()
        handler.send_response.assert_called_once_with(200)
        self.assertEqual(handler.server.calls, {"responses_bridge": 1})
        frames = handler.wfile.getvalue().decode().split("\n\n")
        return json.loads(frames[1].removeprefix("data: "))["choices"][0]["delta"]["tool_calls"][0]["function"]["name"]

    def test_returns_the_exact_declared_goal_reader(self):
        for name in ("get_goal", "goals__get_goal"):
            with self.subTest(name=name):
                self.assertEqual(self.first_call(["exec_command", name]), name)

    def test_rejects_missing_ambiguous_and_unrelated_readers(self):
        for names in ([], ["other__get_goal"], ["get_goal", "goals__get_goal"], ["get_goal", "get_goal"]):
            with self.subTest(names=names):
                with self.assertRaisesRegex(AssertionError, "exactly one declared goal reader"):
                    self.first_call(names)

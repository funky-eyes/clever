from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import llm_tool_output_fixture as fixture


class ToolOutputTasksTest(unittest.TestCase):
    def test_required_context_survives_collapse_but_not_missing_fact(self):
        for task in ('build-log', 'locate-code', 'fix-test'):
            with self.subTest(task=task):
                original = fixture.fixture_text('baseline', task)
                collapsed = fixture.fixture_text('collapsed', task)
                incomplete = fixture.fixture_text('missing-fact', task)
                self.assertLess(len(collapsed.encode()), len(original.encode()))
                self.assertEqual(list(dict.fromkeys(original.splitlines())), collapsed.splitlines())
                for text in (original, collapsed):
                    self.assertTrue(fixture.observe_tool_text(text, task)['evidence_preserved'])
                self.assertFalse(fixture.observe_tool_text(incomplete, task)['evidence_preserved'])

    def test_evidence_requires_whole_lines_and_counts_original_bytes(self):
        for task, fact, altered in (
            ("build-log", "Build exited with status 2", "Build exited with status 20"),
            ("build-log", "DETAIL 预期字段 worker_id", "DETAIL 预期字段 worker_id_old"),
            ("locate-code", "src/worker.py:37:def", "other/src/worker.py:37:def"),
            ("locate-code", "src/worker.py:37:", "src/worker.py:370:"),
            ("fix-test", "FAIL tests/test_limit.py:18:", "SKIPPED FAIL tests/test_limit.py:18:"),
        ):
            raw = fixture.fixture_text("collapsed", task)
            self.assertIn(fact, raw)
            for prefix in ("", "    12→", "12\t"):
                with self.subTest(task=task, fact=fact, prefix=prefix):
                    text = "".join(prefix + line for line in raw.splitlines(keepends=True))
                    self.assertEqual(fixture.observe_tool_text(text, task), {
                        "tool_output_bytes": len(text.encode("utf-8")),
                        "evidence_preserved": True,
                    })
                    self.assertFalse(fixture.observe_tool_text(
                        text.replace(fact, altered), task)["evidence_preserved"])

    def test_messages_mock_rejects_a_changed_exit_status(self):
        import json
        import threading
        from http.client import HTTPConnection
        from http.server import ThreadingHTTPServer
        import smoke_llm_claude_code as claude

        with ThreadingHTTPServer(("127.0.0.1", 0), claude.Provider) as server:
            server.calls = []
            server.key = "fixture"
            server.observe_tool_result = fixture.observe_tool_text
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                for status, expected in (("2", claude.TEXT), ("20", claude.MISSING_EVIDENCE_TEXT)):
                    text = fixture.fixture_text("collapsed").replace("status 2", "status " + status)
                    lines = [f"{n:5d}→{line}" for n, line in enumerate(text.splitlines(), 1)]
                    result = {"type": "tool_result", "tool_use_id": claude.FIXTURE_TOOL_ID,
                              "content": [{"type": "text", "text": line} for line in lines]}
                    body = {"messages": [{"role": "user", "content": [result]}]}
                    client = HTTPConnection("127.0.0.1", server.server_port, timeout=5)
                    try:
                        client.request("POST", "/v1/messages", json.dumps(body))
                        with client.getresponse() as response:
                            self.assertEqual(response.status, 200)
                            events = [json.loads(line[6:]) for line in response.read().decode().splitlines()
                                      if line.startswith("data: ")]
                        self.assertEqual([e["delta"]["text"] for e in events
                                          if e["type"] == "content_block_delta"], [expected])
                    finally:
                        client.close()
            finally:
                server.shutdown()
                thread.join(timeout=5)

    def test_grading_rejects_decoys_and_unsafe_answers(self):
        for task, correct, wrong in (
            ('locate-code', 'src/worker.py:37', 'tests/worker.py:37'),
            ('fix-test', 'assert accepts(8) is True', 'assert accepts(7) is True'),
            ('build-log', '\n'.join(fixture.REQUIRED_FACTS), fixture.REQUIRED_FACTS[0]),
        ):
            with self.subTest(task=task):
                self.assertNotIn(correct, fixture.task_prompt(task))
                self.assertTrue(fixture.grade_answer(task, correct + '\n'))
                for answer in (wrong, None, '', correct + '\nprint(1)'):
                    self.assertFalse(fixture.grade_answer(task, answer))

    def test_invalid_selectors(self):
        with self.assertRaises(ValueError):
            fixture.fixture_text('baseline', 'unknown')
        with self.assertRaises(ValueError):
            fixture.fixture_text('unknown', 'fix-test')

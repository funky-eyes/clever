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

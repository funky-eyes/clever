import importlib.util
from pathlib import Path
import subprocess
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location(
    "ci_docs_only", Path(__file__).resolve().parents[1] / "ci_docs_only.py"
)
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class DocsOnlyTest(unittest.TestCase):
    def test_allowlist(self):
        self.assertTrue(module.docs_only([b"AGENTS.md", b"CLAUDE.md", b"docs/a.md"]))
        for path in (b"pom.xml", b"LICENSE", b"core/a.md", b".github/workflows/a.yml",
                     b"docs/a.js", b"scripts/a.py", b"core/A.java"):
            with self.subTest(path=path):
                self.assertFalse(module.docs_only([b"README.md", path]))
        self.assertFalse(module.docs_only([]))

    @patch.object(module.subprocess, "check_output")
    def test_event_ranges_and_rename_safety(self, run):
        run.return_value = b"README.md\0"
        self.assertTrue(module.classify("pull_request", "base", "head"))
        run.assert_called_with(["git", "diff", "--name-only", "--no-renames", "-z", "base...head", "--"])
        self.assertTrue(module.classify("push", "base", "head"))
        run.assert_called_with(["git", "diff", "--name-only", "--no-renames", "-z", "base", "head", "--"])
        run.return_value = b"core/A.java\0docs/A.md\0"
        self.assertFalse(module.classify("pull_request", "base", "head"))
        run.side_effect = subprocess.CalledProcessError(1, "git")
        self.assertFalse(module.classify("push", "base", "head"))
        self.assertFalse(module.classify("workflow_dispatch", "base", "head"))
        self.assertFalse(module.classify("push", "", "head"))

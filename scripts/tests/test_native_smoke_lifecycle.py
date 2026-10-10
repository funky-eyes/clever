"""Native smoke lifecycle regressions without compiling or launching Clever.

The EXIT trap must reap the local upstream fixture on success and failure.
All tests run with POSIX sh and standard-library Python only.
"""

from pathlib import Path
import re
import shlex
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SMOKE = ROOT / "scripts" / "smoke-native.sh"


class NativeSmokeLifecycleTest(unittest.TestCase):
    def test_shell_is_valid_and_cleanup_remains_armed_on_all_exit_paths(self):
        result = subprocess.run(
            ["sh", "-n", str(SMOKE)], capture_output=True, text=True, timeout=4,
        )
        self.assertEqual(0, result.returncode, result.stderr)
        script = SMOKE.read_text()
        self.assertIn("trap cleanup EXIT\n", script)
        self.assertIn("trap 'exit 130' INT\n", script)
        self.assertIn("trap 'exit 143' TERM\n", script)
        self.assertNotIn("trap - EXIT", script)
        failed_health = script.split('if [ "$ready" -ne 1 ]; then', 1)[1].split(
            "\nfi", 1,
        )[0]
        self.assertNotIn('wait "$RUNNER"', failed_health)
        self.assertIn("exit 1", failed_health)

    def test_mock_upstream_is_reaped_on_success_and_term(self):
        script = SMOKE.read_text()
        function = re.search(r"(?ms)^cleanup\(\) \{\n.*?^\}\n", script)
        self.assertIsNotNone(function, "native cleanup function missing")

        for mode, expected in (("success", 0), ("terminated", 143)):
            with self.subTest(mode=mode), tempfile.TemporaryDirectory() as directory:
                fixture = Path(directory) / "mock-upstream"
                fixture.mkdir()
                marker = fixture / "fixture.json"
                marker.write_text("{}")
                mock = subprocess.Popen(
                    ["sleep", "30"], stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                )
                try:
                    commands = [
                        'RUNNER=""',
                        f"MOCK_PID={mock.pid}",
                        f"MOCK_DIR={shlex.quote(str(fixture))}",
                        function.group(),
                        "trap cleanup EXIT",
                        "trap 'exit 143' TERM",
                        "kill -TERM $$" if mode == "terminated" else "exit 0",
                    ]
                    result = subprocess.run(
                        ["sh", "-c", "\n".join(commands)],
                        capture_output=True, text=True, timeout=4,
                    )
                    self.assertEqual(expected, result.returncode, result.stderr)
                    self.assertFalse(fixture.exists(), "mock fixture directory leaked")
                    self.assertIsNotNone(mock.wait(timeout=2), "mock upstream was not reaped")
                finally:
                    if mock.poll() is None:
                        mock.kill()
                        mock.wait(timeout=2)


if __name__ == "__main__":
    unittest.main()

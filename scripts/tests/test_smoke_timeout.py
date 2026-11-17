"""Verify the portable smoke deadline retains termination and exit semantics."""

import os
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import time
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / "smoke_timeout.py"


class SmokeTimeoutTest(unittest.TestCase):
    def test_propagates_child_exit_status(self):
        result = subprocess.run([sys.executable, str(SCRIPT), "2", "1", sys.executable,
                                 "-c", "raise SystemExit(17)"], timeout=5)
        self.assertEqual(17, result.returncode)

    def test_expiry_terminates_responsive_child_and_returns_124(self):
        result = subprocess.run([sys.executable, str(SCRIPT), "1", "1", sys.executable,
                                 "-c", "import time; time.sleep(60)"], timeout=5)
        self.assertEqual(124, result.returncode)

    def test_expiry_kills_unresponsive_child_and_returns_137(self):
        with tempfile.TemporaryDirectory() as directory:
            pid_file = Path(directory) / "child.pid"
            code = ("import os,signal,sys,time; "
                    "signal.signal(signal.SIGTERM,signal.SIG_IGN); "
                    "open(sys.argv[1],'w').write(str(os.getpid())); time.sleep(60)")
            result = subprocess.run([sys.executable, str(SCRIPT), "1", "1", sys.executable,
                                     "-c", code, str(pid_file)], timeout=5)
            self.assertEqual(137, result.returncode)
            pid = int(pid_file.read_text())
            with self.assertRaises(ProcessLookupError):
                os.kill(pid, 0)

    def test_invalid_limits_fail_closed(self):
        for duration, grace in (("0", "1"), ("181", "1"), ("1", "0"), ("1", "31")):
            result = subprocess.run([sys.executable, str(SCRIPT), duration, grace,
                                     sys.executable, "-c", "raise SystemExit(0)"], timeout=5)
            self.assertEqual(2, result.returncode)

    def test_interruption_terminates_the_child(self):
        with tempfile.TemporaryDirectory() as directory:
            pid_file = Path(directory) / "child.pid"
            code = "import os,sys,time; open(sys.argv[1],'w').write(str(os.getpid())); time.sleep(60)"
            process = subprocess.Popen([sys.executable, str(SCRIPT), "60", "1", sys.executable,
                                        "-c", code, str(pid_file)])
            try:
                deadline = time.monotonic() + 5
                while not pid_file.exists() and time.monotonic() < deadline:
                    time.sleep(0.02)
                self.assertTrue(pid_file.exists(), "child did not start")
                pid = int(pid_file.read_text())
                process.send_signal(signal.SIGTERM)
                self.assertEqual(128 + signal.SIGTERM, process.wait(timeout=5))
                with self.assertRaises(ProcessLookupError):
                    os.kill(pid, 0)
            finally:
                if process.poll() is None:
                    process.kill()
                    process.wait()

"""Offline regressions for the release Logback runtime smoke evidence."""

from pathlib import Path
import sys
import subprocess
import tempfile
import threading
import time
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from verify_logback_startup import has_logback_startup, verify_logback_startup


STARTUP = ("2026-10-09 15:31:04,123 INFO  [main] "
           "icu.funkye.clever.CleverApplication - Clever started: "
           "tcpPort=8080, http3Port=8443, workerThreads=8, "
           "protocol=2026-07-28, storage=jdbc/mysql, management=bootstrap-token\n")


class LogbackStartupSmokeTest(unittest.TestCase):
    def test_expected_logback_layout_and_tcp_port_are_required(self):
        self.assertTrue(has_logback_startup(STARTUP, 8080))
        self.assertTrue(has_logback_startup(STARTUP.replace("http3Port=8443", "http3Port=disabled"), 8080))
        self.assertFalse(has_logback_startup(STARTUP, 18080))
        abbreviated = STARTUP.replace("icu.funkye.clever.CleverApplication", "i.f.c.CleverApplication")
        self.assertTrue(has_logback_startup(abbreviated, 8080))

    def test_unformatted_or_non_logback_records_cannot_pass(self):
        mutations = (
            STARTUP.replace("2026-10-09 15:31:04,123 ", ""),
            STARTUP.replace("INFO  [main]", "ERROR [main]"),
            STARTUP.replace("CleverApplication -", "OtherApplication -"),
            STARTUP.replace("Clever started:", "Clever starting:"),
            STARTUP.replace("management=bootstrap-token", "management=disabled"),
            STARTUP.replace("workerThreads=8", "workerThreads=0"),
            STARTUP.replace("http3Port=8443", "http3Port=0"),
            STARTUP.replace("protocol=2026-07-28", "protocol=2025-11-25"),
            'INFO: Clever started: tcpPort=8080',
        )
        for line in mutations:
            with self.subTest(line=line):
                self.assertFalse(has_logback_startup(line, 8080))

    def test_bounded_wait_accepts_delayed_logback_output(self):
        with tempfile.TemporaryDirectory() as tmp:
            log = Path(tmp) / "startup.log"
            log.write_text("early server output\n")
            writer = threading.Thread(target=lambda: (time.sleep(0.15), log.write_text(STARTUP)), daemon=True)
            writer.start()
            self.assertTrue(verify_logback_startup(log, 8080, 1.0))
            writer.join(timeout=1)
            self.assertFalse(writer.is_alive())

    def test_cli_success_and_failure_match_runtime_gate(self):
        script = Path(__file__).resolve().parents[1] / "verify_logback_startup.py"
        with tempfile.TemporaryDirectory() as tmp:
            log = Path(tmp) / "startup.log"
            log.write_text(STARTUP)
            for port, expected in ((8080, 0), (18080, 1)):
                with self.subTest(port=port):
                    result = subprocess.run(
                        [sys.executable, str(script), "--log", str(log),
                         "--tcp-port", str(port), "--wait-seconds", "0"],
                        capture_output=True, text=True, timeout=3,
                    )
                    self.assertEqual(expected, result.returncode, result.stderr)

    def test_missing_log_or_missing_startup_record_fails_closed(self):
        with tempfile.TemporaryDirectory() as tmp:
            log = Path(tmp) / "startup.log"
            self.assertFalse(verify_logback_startup(log, 8080, 0))
            log.write_text("healthy HTTP/3 server, but no SLF4J backend\n")
            self.assertFalse(verify_logback_startup(log, 8080, 0))


if __name__ == "__main__":
    unittest.main()

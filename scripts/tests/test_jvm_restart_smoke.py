"""Deterministic contracts for the standalone JVM RC persistence restart gate."""

import json
import signal
import tempfile
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
from smoke_jvm_restart import (EXPECTED_MYSQL_URL, EXPECTED_RESTORED_MYSQL_URL, RestartEvidenceError,
                               require_names, strict_json, validate_base_url,
                               validate_release_mysql_url, validate_distribution_launcher,
                               restart, wait_port_absent_after_crash)


class JvmRestartEvidenceTest(unittest.TestCase):
    def test_crash_port_wait_retries_transient_listener(self):
        with (patch("smoke_jvm_restart.check_port_absent",
                    side_effect=[RestartEvidenceError("occupied"), None]) as check,
              patch("smoke_jvm_restart.time.monotonic", side_effect=[0.0, 0.1]),
              patch("smoke_jvm_restart.time.sleep") as sleep):
            wait_port_absent_after_crash(18080)
        self.assertEqual(check.call_count, 2)
        sleep.assert_called_once_with(0.05)

    def test_crash_port_wait_fails_closed_for_persistent_listener(self):
        with (patch("smoke_jvm_restart.check_port_absent",
                    side_effect=RestartEvidenceError("occupied")) as check,
              patch("smoke_jvm_restart.time.monotonic", side_effect=[0.0, 5.0]),
              patch("smoke_jvm_restart.time.sleep") as sleep):
            with self.assertRaisesRegex(RestartEvidenceError, "remained occupied"):
                wait_port_absent_after_crash(18080)
        check.assert_called_once_with(18080)
        sleep.assert_not_called()

    def test_crash_port_wait_does_not_mask_other_socket_failures(self):
        with patch("smoke_jvm_restart.check_port_absent", side_effect=OSError("probe failed")):
            with self.assertRaisesRegex(OSError, "probe failed"):
                wait_port_absent_after_crash(18080)

    def test_persisted_fixture_lists_require_expected_names(self):
        require_names(json.dumps([{"name": "native_smoke_local"},
                                  {"name": "openapi_smoke"}]).encode(),
                      ("native_smoke_local", "openapi_smoke"), "Tool")
        require_names(b'[{"name":"native_smoke_gateway"}]', ("native_smoke_gateway",), "Gateway")

    def test_missing_ambiguous_or_invalid_persisted_fixtures_fail(self):
        invalid = (
            b"[]", b"{}", b'{"name":"native_smoke_local"}',
            b'[{"name":"native_smoke_local"},{"name":"native_smoke_local"}]',
            b'[{"name":4}]',
            b'[{"name":"native_smoke_local","name":"openapi_smoke"}]',
            b'[{"name":"native_smoke_local"},{"name":"openapi_smoke","v":NaN}]',
        )
        for raw in invalid:
            with self.subTest(raw=raw), self.assertRaises(RestartEvidenceError):
                require_names(raw, ("native_smoke_local", "openapi_smoke"), "Tool")

    def test_json_rejects_duplicate_fields_and_oversize_payloads(self):
        for raw in (b'{"status":"DOWN","status":"UP"}',
                    b'{"ok":Infinity}', b'not JSON', b'', b'[' + b' ' * (1024 * 1024) + b']'):
            with self.subTest(raw=raw[:48]), self.assertRaises(RestartEvidenceError):
                strict_json(raw)

    def test_only_exact_https_loopback_listener_allowed(self):
        validate_base_url("https://127.0.0.1:18080", "18080")
        for url in ("http://127.0.0.1:18080", "https://localhost:18080",
                    "https://127.0.0.1:18443", "https://127.0.0.1:18080/admin",
                    "https://127.0.0.1:18080/?proxy=1", "https://user@127.0.0.1:18080"):
            with self.subTest(url=url), self.assertRaises(RestartEvidenceError):
                validate_base_url(url, "18080")

    def test_restart_rejects_database_and_connection_option_drift(self):
        validate_release_mysql_url(EXPECTED_MYSQL_URL)
        validate_release_mysql_url(EXPECTED_RESTORED_MYSQL_URL, restored=True)
        with self.assertRaises(RestartEvidenceError):
            validate_release_mysql_url(EXPECTED_MYSQL_URL, restored=True)
        with self.assertRaises(RestartEvidenceError):
            validate_release_mysql_url(EXPECTED_RESTORED_MYSQL_URL)
        for url in (
            EXPECTED_MYSQL_URL.replace("clever_release_jvm?", "clever_release_jvm_backup?"),
            EXPECTED_MYSQL_URL.replace("127.0.0.1", "127.0.0.2"),
            EXPECTED_MYSQL_URL.replace(":3306", ":3307"),
            EXPECTED_MYSQL_URL + "&database=shadow",
            "jdbc:postgresql://127.0.0.1:5432/clever_release_jvm",
            "",
        ):
            with self.subTest(url=url), self.assertRaises(RestartEvidenceError):
                validate_release_mysql_url(url)

    def test_packaged_jvm_restart_requires_identical_candidate_bytes(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for folder in ("bin", "lib", "meta"):
                (root / folder).mkdir()
            (root / "meta/runtime").write_text("jvm\n")
            source = root / "source.jar"
            source.write_bytes(b"original-JVM-candidate")
            packaged = root / "lib/clever-core.jar"
            packaged.write_bytes(source.read_bytes())
            launcher = root / "bin/clever"
            launcher.write_text("#!/bin/sh\nexit 0\n")
            launcher.chmod(0o755)
            validated, base = validate_distribution_launcher(launcher, source)
            self.assertEqual(launcher.resolve(), validated)
            self.assertEqual(root.resolve(), base)
            packaged.write_bytes(b"different-but-not-matching")
            with self.assertRaisesRegex(RestartEvidenceError, "differs"):
                validate_distribution_launcher(launcher, source)
            packaged.write_bytes(source.read_bytes())
            (root / "meta/runtime").write_text("aot\n")
            with self.assertRaisesRegex(RestartEvidenceError, "invalid runtime"):
                validate_distribution_launcher(launcher, source)

    def exercise_double_start(self, *, corrupt_second_phase=False, restored=False):
        class FakeProcess:
            def __init__(self):
                self.result = None
                self.killed = False
                self.terminated = False

            def poll(self):
                return self.result

            def kill(self):
                self.killed = True
                self.result = -signal.SIGKILL

            def terminate(self):
                self.terminated = True
                self.result = -signal.SIGTERM

            def wait(self, timeout=None):
                return self.result

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for directory in ("bin", "lib", "meta"):
                (root / directory).mkdir()
            jar = root / "tested.jar"
            jar.write_bytes(b"exact release candidate JVM")
            (root / "lib/clever-core.jar").write_bytes(jar.read_bytes())
            (root / "meta/runtime").write_text("jvm\n")
            launcher = root / "bin/clever"
            launcher.write_text("#!/bin/sh\nexit 0\n")
            launcher.chmod(0o755)
            cert, key = root / "cert.pem", root / "key.pem"
            cert.write_bytes(b"test TLS certificate")
            key.write_bytes(b"test TLS private key")
            env = {
                "CLEVER_PORT": "18080", "CLEVER_SMOKE_BASE_URL": "https://127.0.0.1:18080",
                "CLEVER_DB_DIALECT": "mysql",
                "CLEVER_DB_URL": EXPECTED_RESTORED_MYSQL_URL if restored else EXPECTED_MYSQL_URL,
                "CLEVER_AUTH_REQUIRED": "true",
                "CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN": "ephemeral-test-token",
                "CLEVER_TLS_CERT": str(cert), "CLEVER_TLS_KEY": str(key),
            }
            launched = []
            probes = []

            def spawn(command, **kwargs):
                process = FakeProcess()
                launched.append((command, kwargs, process))
                return process

            def probe(_client, url, token=None):
                phase = len(launched)
                probes.append((phase, url, token))
                if url.endswith("/health"):
                    return 200, b'{"status":"UP","protocol":"2026-07-28"}'
                if url.endswith("/gateways"):
                    return 401, b'{"error":"unauthorized"}'
                if url.endswith("/gateways?include_inactive=true"):
                    return 200, b'[{"name":"native_smoke_gateway"}]'
                if url.endswith("/tools?include_inactive=true"):
                    if phase == (1 if restored else 2) and corrupt_second_phase:
                        return 200, b'[]'
                    return 200, b'[{"name":"native_smoke_local"},{"name":"openapi_smoke"}]'
                raise AssertionError("Unexpected restart endpoint: " + url)

            with (patch.dict("os.environ", env),
                  patch("smoke_jvm_restart.check_port_absent") as port_check,
                  patch("smoke_jvm_restart.wait_port_absent_after_crash") as port_wait,
                  patch("smoke_jvm_restart.ssl.create_default_context", return_value=None),
                  patch("smoke_jvm_restart.request.build_opener", return_value=object()),
                  patch("smoke_jvm_restart.subprocess.Popen", side_effect=spawn)):
                if corrupt_second_phase:
                    with patch("smoke_jvm_restart.http_response", side_effect=probe):
                        with self.assertRaisesRegex(RestartEvidenceError, "persisted fixtures missing"):
                            restart(jar, root / "recovery.log", launcher=launcher, restored=restored)
                else:
                    with patch("smoke_jvm_restart.http_response", side_effect=probe):
                        restart(jar, root / "recovery.log", launcher=launcher, restored=restored)
                self.assertEqual(port_check.call_count, 1 if restored else 2)
                if restored:
                    port_wait.assert_not_called()
                else:
                    port_wait.assert_called_once_with(18080)

            self.assertEqual(len(launched), 1 if restored else 2)
            for command, options, process in launched:
                self.assertEqual(command, [str(launcher.resolve()), "run"])
                self.assertEqual(options["cwd"], root.resolve())
                self.assertTrue(options["close_fds"])
            if restored:
                self.assertFalse(launched[0][2].killed)
                self.assertTrue(launched[0][2].terminated)
            else:
                self.assertTrue(launched[0][2].killed)
                self.assertFalse(launched[0][2].terminated)
                self.assertFalse(launched[1][2].killed)
                self.assertTrue(launched[1][2].terminated)
            phases = [1] if restored else [1, 2]
            self.assertEqual([p for p, url, _ in probes if url.endswith("/health")], phases)
            self.assertEqual([p for p, url, _ in probes if url.endswith("/gateways")], phases)
            self.assertEqual([p for p, url, _ in probes
                              if url.endswith("/tools?include_inactive=true")], phases)
            evidence = b"restored_backup_relaunch" if restored else b"restart_after_sigkill"
            self.assertIn(evidence, (root / "recovery.log").read_bytes())

    def test_sigkill_recovery_reuses_exact_candidate_and_checks_permissions(self):
        self.exercise_double_start()

    def test_sigkill_recovery_fails_closed_if_second_boot_loses_mcp_state(self):
        self.exercise_double_start(corrupt_second_phase=True)

    def test_restored_backup_reuses_same_launcher_with_single_authenticated_probe(self):
        self.exercise_double_start(restored=True)

    def test_restored_backup_fails_if_persisted_tools_are_missing(self):
        self.exercise_double_start(restored=True, corrupt_second_phase=True)

    def test_jvm_only_rc_invokes_restart_on_same_database_after_full_smoke(self):
        workflow = (ROOT / ".github/workflows/jvm-release-candidate.yml").read_text()
        smoke = workflow.index('smoke-native.sh "$launcher"')
        self.assertIn("--launcher", workflow)
        restart = workflow.index("python3 scripts/smoke_jvm_restart.py")
        attest = workflow.index("      - name: Verify tracked source remained unchanged")
        self.assertLess(smoke, restart)
        restored = workflow.index("python3 scripts/smoke_mysql_backup_restore.py")
        self.assertLess(restart, restored)
        self.assertLess(restored, attest)
        # Verify each release step separately, not a fragile global YAML count.
        def required_step(name):
            marker = "      - name: " + name + "\n"
            self.assertEqual(workflow.count(marker), 1, name)
            return workflow.split(marker, 1)[1].split("\n      - name:", 1)[0]

        for name in ("Smoke packaged JVM artifact on GraalVM 25",
                     "Verify JVM restart and SIGKILL recovery with persisted MCP state",
                     "Verify isolated MySQL backup restoration on JVM archive"):
            self.assertIn("CLEVER_DB_URL: " + EXPECTED_MYSQL_URL, required_step(name))
            self.assertIn("CLEVER_AUTH_REQUIRED: 'true'", required_step(name))
        self.assertIn("--launcher", required_step(
            "Verify isolated MySQL backup restoration on JVM archive"))
        self.assertIn("CLEVER_AUTH_REQUIRED: 'true'", workflow)
        self.assertNotIn("native-image", workflow.lower())
        source = (ROOT / "scripts/smoke_jvm_restart.py").read_text()
        self.assertIn("process.kill()", source)
        self.assertIn("!= -signal.SIGKILL", source)
        self.assertIn('"restart_after_sigkill"', source)

    def test_dual_rc_crash_recovery_reuses_jvm_smoke_before_native_compilation(self):
        workflow = (ROOT / ".github/workflows/release-candidate.yml").read_text()
        smoke = workflow.index('smoke-native.sh "$jvm_launcher"')
        restart_step = workflow.index("python3 scripts/smoke_jvm_restart.py")
        native = workflow.index("      - name: Build exact Native Image")
        self.assertLess(smoke, restart_step)
        self.assertIn('jvm_launcher="$RUNNER_TEMP/clever-$EXPECTED_VERSION-jvm/bin/clever"', workflow)
        self.assertEqual(2, workflow[:native].count('--launcher "$RUNNER_TEMP/clever-$EXPECTED_VERSION-jvm/bin/clever"'))
        self.assertLess(workflow.index('distribution/package.py build --runtime jvm'), smoke)
        self.assertEqual(1, workflow.count('distribution/package.py build --runtime jvm'))
        restored = workflow.index("python3 scripts/smoke_mysql_backup_restore.py")
        self.assertLess(restart_step, restored)
        self.assertLess(restored, native)
        self.assertIn("CLEVER_DB_URL: " + EXPECTED_MYSQL_URL, workflow)
        self.assertEqual(workflow.count("python3 scripts/smoke_jvm_restart.py"), 1)
        self.assertEqual(workflow.count("python3 scripts/smoke_mysql_backup_restore.py"), 1)


if __name__ == "__main__":
    unittest.main()

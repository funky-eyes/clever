"""Deterministic contracts for the standalone JVM RC persistence restart gate."""

import json
import tempfile
from pathlib import Path
import sys
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
from smoke_jvm_restart import (EXPECTED_MYSQL_URL, RestartEvidenceError,
                               require_names, strict_json, validate_base_url,
                               validate_release_mysql_url, validate_distribution_launcher)


class JvmRestartEvidenceTest(unittest.TestCase):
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

    def test_jvm_only_rc_invokes_restart_on_same_database_after_full_smoke(self):
        workflow = (ROOT / ".github/workflows/jvm-release-candidate.yml").read_text()
        smoke = workflow.index('smoke-native.sh "$launcher"')
        self.assertIn("--launcher", workflow)
        restart = workflow.index("python3 scripts/smoke_jvm_restart.py")
        attest = workflow.index("      - name: Verify tracked source remained unchanged")
        self.assertLess(smoke, restart)
        self.assertLess(restart, attest)
        self.assertEqual(2, workflow.count("CLEVER_DB_URL: " + EXPECTED_MYSQL_URL))
        self.assertIn("CLEVER_AUTH_REQUIRED: 'true'", workflow)
        self.assertNotIn("native-image", workflow.lower())


if __name__ == "__main__":
    unittest.main()

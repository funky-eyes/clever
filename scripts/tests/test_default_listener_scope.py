"""Keep unconfigured Clever JVM listeners local while preserving explicit operator overrides."""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[2]


class DefaultListenerScopeTest(unittest.TestCase):
    def test_default_listen_host_is_loopback_and_operator_overridable(self):
        code = (ROOT / "core/src/main/java/icu/funkye/clever/config/CleverConfig.java").read_text()
        host_defaults = re.findall(r'value\("CLEVER_HOST",\s*"([^"]+)"\)', code)
        self.assertEqual(host_defaults, ["127.0.0.1"])
        # The value helper still accepts explicit configuration.
        self.assertRegex(code, r'private static String value\(String key, String fallback\)')
        # CleverConfig now resolves through RuntimeSettings, which overlays the
        # process environment on the selected properties. RuntimeSettingsTest
        # exercises the host override against a properties file.
        self.assertIn("RuntimeSettings.getenv(key)", code)
        self.assertIn("return v == null || v.isBlank() ? fallback : v.trim();", code)
        settings = (ROOT / "core/src/main/java/icu/funkye/clever/config/RuntimeSettings.java").read_text()
        self.assertIn('load(System.getenv(), Path.of("."))', settings)
        self.assertIn("values.putAll(environment)", settings)

    def test_packaged_example_is_not_wildcard_open_by_default(self):
        sample = (ROOT / "distribution/conf/clever.env.example").read_text()
        hosts = re.findall(r"^CLEVER_HOST=(.*)$", sample, flags=re.MULTILINE)
        self.assertEqual(hosts, ["127.0.0.1"])
        self.assertIn("CLEVER_AUTH_REQUIRED=true", sample)
        self.assertNotIn("CLEVER_AUTH_REQUIRED=false", sample)

    def test_document_operators_can_explicitly_enable_network_bind(self):
        guide = (ROOT / "distribution/README.md").read_text()
        self.assertIn("CLEVER_HOST", guide)
        self.assertIn("0.0.0.0", guide)
        self.assertIn("127.0.0.1", guide)
        self.assertIn("TLS", guide)


if __name__ == "__main__":
    unittest.main()

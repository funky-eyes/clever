"""Keep the distributed properties example synchronized and free of private files."""

from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]


class ConfigurationExampleTest(unittest.TestCase):
    def test_example_documents_literal_runtime_settings_and_matches_distribution(self):
        source = ROOT / "core/src/main/resources/clever-defaults.properties"
        example = source.read_text(encoding="utf-8")
        self.assertEqual(example, (ROOT / "distribution/conf/clever.properties.example").read_text(encoding="utf-8"))
        self.assertIn("NOT loaded automatically", example)
        keys = set()
        for path in (ROOT / "core/src/main/java").rglob("*.java"):
            keys.update(re.findall(r'"(CLEVER_[A-Z][A-Z0-9_]+)"', path.read_text(encoding="utf-8")))
        undocumented = sorted(key for key in keys if key not in example)
        self.assertEqual([], undocumented, "Runtime configuration names must appear in the example")

    def test_private_resource_is_excluded_from_resources_and_final_jar(self):
        # Inspect the build rules rather than reading a real local private properties file.
        pom = ET.parse(ROOT / "core/pom.xml").getroot()
        ns = {"m": "http://maven.apache.org/POM/4.0.0"}
        resource_excludes = [node.text for node in pom.findall("./m:build/m:resources/m:resource/m:excludes/m:exclude", ns)]
        self.assertIn("clever.properties", resource_excludes)
        jars = [plugin for plugin in pom.findall("./m:build/m:plugins/m:plugin", ns)
                if plugin.findtext("m:artifactId", namespaces=ns) == "maven-jar-plugin"]
        self.assertEqual(1, len(jars))
        jar_excludes = [node.text for node in jars[0].findall("m:configuration/m:excludes/m:exclude", ns)]
        self.assertIn("clever.properties", jar_excludes)


if __name__ == "__main__":
    unittest.main()

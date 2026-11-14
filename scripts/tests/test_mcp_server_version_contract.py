"""Prevent MCP-advertised server version drifting away from Maven release version."""
import pathlib
import re
import unittest
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parents[2]
NS = {"m": "http://maven.apache.org/POM/4.0.0"}


class McpServerVersionContractTest(unittest.TestCase):
    def test_server_info_version_matches_all_maven_reactor_modules(self):
        root_pom = ET.parse(ROOT / "pom.xml").getroot()
        version = root_pom.findtext("m:version", namespaces=NS)
        self.assertRegex(version or "", r"^\d+\.\d+\.\d+$")
        for module in ("core", "console", "dependencies"):
            with self.subTest(module=module):
                pom = ET.parse(ROOT / module / "pom.xml").getroot()
                self.assertEqual(pom.findtext("m:parent/m:version", namespaces=NS), version)

        handler = (ROOT / "core/src/main/java/icu/funkye/clever/mcp/McpGatewayHandler.java").read_text()
        declared = re.findall(r'\bSERVER_VERSION\s*=\s*"([^"]+)"\s*;', handler)
        self.assertEqual(declared, [version])
        # Both discovery and normal Tool responses use a single shared version constant.
        self.assertEqual(handler.count('serverInfo.put("version", SERVER_VERSION);'), 2)


if __name__ == "__main__":
    unittest.main()

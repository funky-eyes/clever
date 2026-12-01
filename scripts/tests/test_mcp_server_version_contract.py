"""Prevent MCP-advertised server version drifting away from Maven release version."""
import pathlib
import re
import unittest
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parents[2]
NS = {"m": "http://maven.apache.org/POM/4.0.0"}


class McpServerVersionContractTest(unittest.TestCase):
    def test_server_info_and_benchmark_artifact_match_project_version(self):
        root_pom = ET.parse(ROOT / "pom.xml").getroot()
        version_expression = root_pom.findtext("m:version", namespaces=NS)
        version = root_pom.findtext("m:properties/m:revision", namespaces=NS)
        self.assertEqual(version_expression, "${revision}")
        self.assertRegex(version or "", r"^[0-9]+\.[0-9]+(?:\.[0-9]+(?:-SNAPSHOT)?|-SNAPSHOT)$")
        modules = tuple(node.text for node in root_pom.findall("m:modules/m:module", NS))
        self.assertEqual(modules, ("dependencies", "console", "core", "benchmark", "examples/mcp-benchmark-server"))
        for module in modules:
            with self.subTest(module=module):
                pom = ET.parse(ROOT / module / "pom.xml").getroot()
                self.assertEqual(pom.findtext("m:parent/m:version", namespaces=NS),
                                 version_expression)

        benchmark = ROOT / "examples/mcp-benchmark-server"
        benchmark_pom = ET.parse(benchmark / "pom.xml").getroot()
        self.assertIsNone(benchmark_pom.find("m:version", NS))
        self.assertEqual(benchmark_pom.findtext("m:parent/m:groupId", namespaces=NS),
                         "icu.funkye.clever")
        self.assertEqual(benchmark_pom.findtext("m:parent/m:artifactId", namespaces=NS),
                         "clever-parent")
        self.assertEqual(benchmark_pom.findtext("m:parent/m:version", namespaces=NS),
                         version_expression)
        artifact_name = f"mcp-benchmark-server-{version}.jar"
        self.assertIn(artifact_name, (benchmark / "Dockerfile").read_text())
        self.assertIn(artifact_name, (benchmark / "README.md").read_text())
        properties = (benchmark / "src/main/resources/application.properties").read_text()
        self.assertIn("spring.ai.mcp.server.version=@project.version@", properties)

        base = ROOT / "core/src/main/java/icu/funkye/clever"
        shared = (base / "CleverVersion.java").read_text()
        declared = re.findall(r'\bVERSION\s*=\s*"([^"]+)"\s*;', shared)
        self.assertEqual(declared, [version])
        uses = {
            "mcp/McpGatewayHandler.java": (
                "static final String SERVER_VERSION = CleverVersion.VERSION;",
                'serverInfo.put("version", SERVER_VERSION);', 2),
            "mcpapps/AppBridgeApi.java": (
                "private static final String HOST_VERSION = CleverVersion.VERSION;",
                'hostInfo.put("version", HOST_VERSION);', 1),
            "upstream/McpUpstreamClient.java": (
                'clientInfo.put("version", CleverVersion.VERSION);',
                'clientInfo.put("version", CleverVersion.VERSION);', 1),
            "registry/GatewayDiagnosticService.java": (
                'clientInfo.put("version", CleverVersion.VERSION);',
                'clientInfo.put("version", CleverVersion.VERSION);', 2),
            "subscriptions/SubscriptionService.java": (
                'serverInfo.put("version", CleverVersion.VERSION);',
                'serverInfo.put("version", CleverVersion.VERSION);', 1),
        }
        for relative, (declaration, usage, count) in uses.items():
            with self.subTest(relative=relative):
                code = (base / relative).read_text()
                self.assertIn("import icu.funkye.clever.CleverVersion;", code)
                self.assertIn(declaration, code)
                self.assertEqual(code.count(usage), count)
                self.assertNotIn("0.3.0-SNAPSHOT", code)


if __name__ == "__main__":
    unittest.main()

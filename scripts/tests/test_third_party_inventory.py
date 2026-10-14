"""Synthetic inputs: package metadata is not license-approval evidence."""
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from build_third_party_inventory import InventoryError, generate, main, read_json

ROOT_POM = '''<?xml version="1.0"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
<groupId>icu.funkye.clever</groupId><artifactId>clever-parent</artifactId><version>0.3.41</version>
<properties><netty.version>4.2.19.Final</netty.version></properties></project>'''
BOM_POM = '''<project xmlns="http://maven.apache.org/POM/4.0.0">
<dependencyManagement><dependencies><dependency><groupId>io.netty</groupId>
<artifactId>netty-common</artifactId><version>${netty.version}</version>
</dependency></dependencies></dependencyManagement></project>'''
CORE_POM = '''<project xmlns="http://maven.apache.org/POM/4.0.0">
<parent><version>0.3.41</version></parent><artifactId>clever-core</artifactId>
<dependencies>
<dependency><groupId>io.netty</groupId><artifactId>netty-common</artifactId></dependency>
<dependency><groupId>junit</groupId><artifactId>junit</artifactId><scope>test</scope></dependency>
<dependency><groupId>icu.funkye.clever</groupId><artifactId>clever-console</artifactId><scope>provided</scope></dependency>
</dependencies><profiles>
<profile><id>linux-native-transports</id><dependencies>
<dependency><groupId>io.netty</groupId><artifactId>netty-codec-native-quic</artifactId>
<version>${netty.version}</version><classifier>linux-x86_64</classifier><scope>runtime</scope></dependency>
</dependencies></profile></profiles></project>'''
INTEGRITY = "sha512-" + "A" * 86 + "=="


def npm_package(version="1.0.0", license_name="MIT"):
    return {"version": version, "license": license_name,
            "resolved": "https://registry.npmjs.org/a/-/a-1.0.0.tgz",
            "integrity": INTEGRITY}


class ThirdPartyInventoryTest(unittest.TestCase):
    def setUp(self):
        td = tempfile.TemporaryDirectory()
        self.addCleanup(td.cleanup)
        self.root = Path(td.name)
        for name, content in (("pom.xml", ROOT_POM), ("dependencies/pom.xml", BOM_POM),
                              ("core/pom.xml", CORE_POM)):
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content, encoding="utf-8")
        self.console = self.root / "console/src/main/frontend"
        self.console.mkdir(parents=True)
        self.package = {"name": "clever-console", "version": "0.2.0", "dependencies": {"a": "1.0.0"}}
        self.lock = {"name": "clever-console", "version": "0.2.0", "lockfileVersion": 3,
                     "packages": {"": json.loads(json.dumps(self.package)), "node_modules/a": npm_package()}}
        self.save()
        self.tree = self.root / "maven-tree.json"
        self.tree_data = {"groupId": "icu.funkye.clever", "artifactId": "clever-core",
                          "version": "0.3.41", "children": [
                              {"groupId": "io.netty", "artifactId": "netty-common",
                               "version": "4.2.19.Final", "type": "jar", "scope": "compile",
                               "children": [
                                   {"groupId": "org.example", "artifactId": "transitive-only",
                                    "version": "2.4.0", "type": "jar", "scope": "runtime"}]},
                              {"groupId": "io.netty", "artifactId": "netty-codec-native-quic",
                               "version": "4.2.19.Final", "type": "jar", "scope": "runtime",
                               "classifier": "linux-x86_64"}]}
        self.write_tree()

    def save(self):
        (self.console / "package.json").write_text(json.dumps(self.package), encoding="utf-8")
        (self.console / "package-lock.json").write_text(json.dumps(self.lock), encoding="utf-8")

    def write_tree(self):
        self.tree.write_text(json.dumps(self.tree_data), encoding="utf-8")

    def test_deterministic_source_and_resolved_runtime_inventory(self):
        result = generate(self.root, maven_tree=self.tree, require_runtime_tree=True)
        self.assertEqual(result, generate(self.root, maven_tree=self.tree, require_runtime_tree=True))
        self.assertEqual(result["verdict"], "INVENTORY_ONLY_NOT_LEGAL_APPROVAL")
        self.assertEqual(result["counts"], {"npm_lock_packages": 1,
                                           "maven_direct": 2, "maven_runtime_resolved": 3})
        self.assertEqual(result["npm"]["packages"][0]["declared_license"], "MIT")
        self.assertIn("linux-x86_64", [d["classifier"] for d in result["maven"]["declared_direct"]])
        self.assertIn("transitive-only", [entry["name"] for entry in result["maven"]["resolved_runtime"]])
        self.assertNotIn("junit", [entry["name"] for entry in result["maven"]["declared_direct"]])
        self.assertIn("maven_runtime_tree", result["sources_sha256"])

    def test_missing_tree_explicitly_incomplete_and_release_mode_rejects(self):
        partial = generate(self.root)
        self.assertIsNone(partial["maven"]["resolved_runtime"])
        self.assertEqual(partial["counts"]["maven_runtime_resolved"], None)
        with self.assertRaisesRegex(InventoryError, "requires a resolved Maven"):
            generate(self.root, require_runtime_tree=True)

    def test_strict_npm_lock_matches_manifest(self):
        self.package["dependencies"]["a"] = "2.0.0"
        self.save()
        with self.assertRaisesRegex(InventoryError, "disagree on dependencies"):
            generate(self.root)

    def test_lock_metadata_fails_for_missing_license_or_tampered_integrity(self):
        for key, value in (("license", ""), ("integrity", "sha1-ABCD"),
                           ("resolved", "https://evil.example/dep.tgz")):
            with self.subTest(key=key):
                self.lock["packages"]["node_modules/a"][key] = value
                self.save()
                with self.assertRaises(InventoryError):
                    generate(self.root)
                self.lock["packages"]["node_modules/a"] = npm_package()

    def test_duplicate_json_keys_fail_closed(self):
        (self.console / "package-lock.json").write_text(
            '{"lockfileVersion":3,"lockfileVersion":3}', encoding="utf-8")
        with self.assertRaisesRegex(InventoryError, "Duplicate JSON"):
            generate(self.root)

    def test_source_symlink_rejected(self):
        lock = self.console / "package-lock.json"
        lock.unlink()
        lock.symlink_to(self.console / "package.json")
        with self.assertRaisesRegex(InventoryError, "symlink"):
            generate(self.root)

    def test_runtime_tree_requires_all_exact_direct_versions_and_classifiers(self):
        for label, transform in (
            ("missing direct", lambda tree: tree["children"].pop()),
            ("classifier drift", lambda tree: tree["children"][1].update(classifier="linux-aarch_64")),
            ("version drift", lambda tree: tree["children"][0].update(version="4.2.0.Final")),
            ("wrong release", lambda tree: tree.update(version="0.3.40"))):
            with self.subTest(label=label):
                original = json.loads(json.dumps(self.tree_data))
                transform(self.tree_data)
                self.write_tree()
                with self.assertRaises(InventoryError):
                    generate(self.root, maven_tree=self.tree, require_runtime_tree=True)
                self.tree_data = original
        self.write_tree()

    def test_repo_checkout_has_auditable_locked_dependency_sources(self):
        checkout = Path(__file__).resolve().parents[2]
        if not (checkout / "pom.xml").is_file():
            self.skipTest("synthetic-only local test; full repository is exercised in CI")
        report = generate(checkout)
        self.assertTrue(report["project"].endswith(":0.3.41"))
        self.assertGreater(report["counts"]["maven_direct"], 20)
        self.assertGreater(report["counts"]["npm_lock_packages"], 100)
        self.assertEqual(report["counts"]["maven_runtime_resolved"], None)
        self.assertIn("antd", [item["name"] for item in report["npm"]["packages"]])

    def test_command_writes_once_without_overwriting_prior_evidence(self):
        output = self.root / "inventory.json"
        with patch("sys.argv", ["inventory", "--root", str(self.root),
                                "--maven-tree", str(self.tree),
                                "--require-runtime-tree", "--output", str(output)]):
            self.assertEqual(main(), 0)
            self.assertEqual(main(), 1)
        self.assertEqual(json.loads(output.read_text())["counts"]["maven_runtime_resolved"], 3)


class ReleaseInventoryWorkflowTest(unittest.TestCase):
    def test_both_release_only_workflows_collect_transitive_legal_evidence(self):
        root = Path(__file__).resolve().parents[2]
        if not (root / ".github/workflows/jvm-release-candidate.yml").is_file():
            self.skipTest("release workflows present only in full checkout")
        for filename in ("jvm-release-candidate.yml", "release-candidate.yml"):
            with self.subTest(filename=filename):
                source = (root / ".github/workflows" / filename).read_text()
                self.assertEqual(source.count("name: Inventory third-party release dependencies"), 1)
                self.assertIn("org.apache.maven.plugins:maven-dependency-plugin:3.8.1:tree", source)
                self.assertIn("-Dscope=runtime -DoutputType=json", source)
                self.assertIn("scripts/build_third_party_inventory.py", source)
                self.assertIn("--require-runtime-tree", source)
                self.assertNotIn("continue-on-error", source)
                self.assertLess(source.index("name: Inventory third-party release dependencies"),
                                source.index("name: Package JVM release artifact"))


    def test_rc_audit_report_is_preserved_without_changing_release_assets(self):
        root = Path(__file__).resolve().parents[2]
        if not (root / ".github/workflows/jvm-release-candidate.yml").is_file():
            self.skipTest("release workflows present only in full checkout")
        action = ("actions/upload-artifact@"
                  "b7c566a772e6b6bfb58ed0dc250532a479d7789f")
        for filename in ("jvm-release-candidate.yml", "release-candidate.yml"):
            with self.subTest(filename=filename):
                source = (root / ".github/workflows" / filename).read_text()
                self.assertEqual(
                    source.count("name: Preserve third-party audit evidence (not a GA asset)"), 1)
                self.assertEqual(source.count("id: third_party_audit"), 1)
                action_step = source.split(
                    "      - name: Preserve third-party audit evidence (not a GA asset)", 1
                )[1].split("\n      - name:", 1)[0]
                self.assertIn(action, action_step)
                self.assertIn("name: third-party-inventory-", action_step)
                self.assertIn("steps.candidate.outputs.version", action_step)
                self.assertIn("steps.candidate.outputs.sha", action_step)
                self.assertIn("if-no-files-found: error", action_step)
                self.assertIn("retention-days: 30", action_step)
                for expected in (
                    "clever-runtime-dependencies.json",
                    "clever-third-party-inventory.json",
                    "clever-third-party-inventory.sha256",
                ):
                    self.assertIn(expected, action_step)
                self.assertNotIn("candidate-upload", action_step)
                self.assertNotIn("release-artifacts/", action_step)
                self.assertIn("sha256sum", source)
                self.assertIn("> clever-third-party-inventory.sha256", source)
                self.assertIn("steps.third_party_audit.outputs.artifact-url", source)
                self.assertIn("steps.third_party_audit.outputs.artifact-id", source)
                self.assertIn("steps.third_party_audit.outputs.artifact-digest", source)
                self.assertLess(
                    source.index("name: Inventory third-party release dependencies"),
                    source.index("name: Preserve third-party audit evidence (not a GA asset)"),
                )
                self.assertLess(
                    source.index("name: Preserve third-party audit evidence (not a GA asset)"),
                    source.index("name: Package JVM release artifact"),
                )


if __name__ == "__main__":
    unittest.main()

"""Synthetic inputs: package metadata is not license-approval evidence."""
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import zipfile
import hashlib
import xml.etree.ElementTree as ET
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from build_third_party_inventory import InventoryError, generate, main, read_json

ROOT_POM = '''<?xml version="1.0"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
<groupId>icu.funkye.clever</groupId><artifactId>clever-parent</artifactId><version>${revision}</version>
<properties><revision>0.3.41</revision><netty.version>4.2.21.Final</netty.version></properties></project>'''
BOM_POM = '''<project xmlns="http://maven.apache.org/POM/4.0.0">
<dependencyManagement><dependencies><dependency><groupId>io.netty</groupId>
<artifactId>netty-common</artifactId><version>${netty.version}</version>
</dependency></dependencies></dependencyManagement></project>'''
CORE_POM = '''<project xmlns="http://maven.apache.org/POM/4.0.0">
<parent><version>${revision}</version></parent><artifactId>clever-core</artifactId>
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
                               "version": "4.2.21.Final", "type": "jar", "scope": "compile",
                               "children": [
                                   {"groupId": "org.example", "artifactId": "transitive-only",
                                    "version": "2.4.0", "type": "jar", "scope": "runtime"}]},
                              {"groupId": "io.netty", "artifactId": "netty-codec-native-quic",
                               "version": "4.2.21.Final", "type": "jar", "scope": "runtime",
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

    def make_original_maven_files(self):
        repository = self.root / "m2"
        for dep in self.tree_data["children"]:
            for entry in [dep, *dep.get("children", [])]:
                group, name, version = entry["groupId"], entry["artifactId"], entry["version"]
                folder = repository.joinpath(*group.split("."), name, version)
                folder.mkdir(parents=True, exist_ok=True)
                pom = ("<project xmlns=\"http://maven.apache.org/POM/4.0.0\">"
                       f"<groupId>{group}</groupId><artifactId>{name}</artifactId>"
                       f"<version>{version}</version>"
                       "<licenses><license><name>Apache-2.0</name></license></licenses>"
                       "</project>")
                (folder / f"{name}-{version}.pom").write_text(pom, encoding="utf-8")
                classifier = entry.get("classifier", "")
                jar = folder / f"{name}-{version}{('-' + classifier) if classifier else ''}.jar"
                with zipfile.ZipFile(jar, "w") as archive:
                    archive.writestr("META-INF/LICENSE.txt", f"source {name}")
                    archive.writestr("META-INF/licenses/BSD-3-Clause", "third-party license")
                    archive.writestr("data/file.txt", b"payload")
        return repository

    def test_original_maven_legal_evidence_binds_exact_resolved_inputs(self):
        repo = self.make_original_maven_files()
        report = generate(self.root, maven_tree=self.tree, require_runtime_tree=True,
                          maven_repository=repo)
        self.assertEqual(report, generate(self.root, maven_tree=self.tree,
                                          require_runtime_tree=True, maven_repository=repo))
        sources = report["maven"]["original_license_sources"]
        self.assertEqual(len(sources), 3)
        self.assertEqual(report["maven"]["original_license_source_counts"]["resolved_jars"], 3)
        self.assertEqual(report["maven"]["original_license_source_counts"]["original_jar_legal_resources"], 6)
        quic = next(x for x in sources if x["name"] == "netty-codec-native-quic")
        self.assertEqual(quic["classifier"], "linux-x86_64")
        self.assertEqual(quic["pom_direct_licenses"][0]["name"], "Apache-2.0")
        self.assertEqual({x["path"] for x in quic["original_legal_resources"]},
                         {"META-INF/LICENSE.txt", "META-INF/licenses/BSD-3-Clause"})
        self.assertEqual(next(x["sha256"] for x in quic["original_legal_resources"]
                              if x["path"] == "META-INF/LICENSE.txt"),
                         hashlib.sha256(b"source netty-codec-native-quic").hexdigest())
        self.assertIn("not inherited", report["coverage"]["java_original_sources"])

    def test_reactor_console_is_resolved_without_a_local_repository_jar(self):
        repo = self.make_original_maven_files()
        core_pom = self.root / "core/pom.xml"
        core_pom.write_text(core_pom.read_text(encoding="utf-8").replace(
            "<artifactId>clever-console</artifactId><scope>provided</scope>",
            "<artifactId>clever-console</artifactId><version>${project.version}</version>"), encoding="utf-8")
        self.tree_data["children"].append({
            "groupId": "icu.funkye.clever", "artifactId": "clever-console", "version": "0.3.41",
            "type": "jar", "scope": "compile",
        })
        self.write_tree()
        report = generate(self.root, maven_tree=self.tree, require_runtime_tree=True, maven_repository=repo)
        self.assertIn("clever-console", [entry["name"] for entry in report["maven"]["resolved_runtime"]])
        self.assertEqual({"netty-common", "netty-codec-native-quic", "transitive-only"},
                         {entry["name"] for entry in report["maven"]["original_license_sources"]})

        self.tree_data["children"][-1]["version"] = "0.3.40"
        self.write_tree()
        with self.assertRaisesRegex(InventoryError, "Missing/mismatched.*clever-console"):
            generate(self.root, maven_tree=self.tree, require_runtime_tree=True, maven_repository=repo)

    def test_original_maven_missing_pom_jar_or_mutated_source_fails_closed(self):
        repo = self.make_original_maven_files()
        folder = repo / "io/netty/netty-common/4.2.21.Final"
        pom = folder / "netty-common-4.2.21.Final.pom"
        jar = folder / "netty-common-4.2.21.Final.jar"
        pom_bytes = pom.read_bytes()
        jar_bytes = jar.read_bytes()
        for target, content in ((pom, pom_bytes), (jar, jar_bytes)):
            target.unlink()
            with self.assertRaises(InventoryError):
                generate(self.root, maven_tree=self.tree, maven_repository=repo)
            target.write_bytes(content)
        with zipfile.ZipFile(jar, "w") as archive:
            archive.writestr("META-INF/LICENSE.txt", b"A")
            archive.writestr("META-INF/LICENSE.txt", b"B")
        with self.assertRaisesRegex(InventoryError, "Ambiguous original Maven"):
            generate(self.root, maven_tree=self.tree, maven_repository=repo)
        with zipfile.ZipFile(jar, "w") as archive:
            info = zipfile.ZipInfo("META-INF/LICENSE")
            info.create_system = 3
            info.external_attr = (0o120777 << 16)
            archive.writestr(info, b"link-target")
        with self.assertRaisesRegex(InventoryError, "Non-regular original Maven"):
            generate(self.root, maven_tree=self.tree, maven_repository=repo)
        with self.assertRaisesRegex(InventoryError, "requires a resolved runtime tree"):
            generate(self.root, maven_repository=repo)

    def test_original_maven_pom_without_namespace_preserves_direct_licenses(self):
        repo = self.make_original_maven_files()
        pom = repo / "io/netty/netty-common/4.2.21.Final/netty-common-4.2.21.Final.pom"
        pom.write_text('<project><licenses><license><name> MPL 2.0 </name>'
                       '<url>https://example.org/mpl</url><distribution>repo</distribution>'
                       '</license></licenses></project>', encoding="utf-8")
        report = generate(self.root, maven_tree=self.tree, maven_repository=repo)
        source = next(x for x in report["maven"]["original_license_sources"]
                      if x["name"] == "netty-common")
        self.assertEqual(source["pom_direct_licenses"], [{"name": "MPL 2.0",
                          "url": "https://example.org/mpl", "distribution": "repo"}])
        self.assertEqual(source["pom_sha256"], hashlib.sha256(pom.read_bytes()).hexdigest())
        pom.write_text('<project xmlns="https://example.org/not-maven"><licenses/>'
                       '</project>', encoding="utf-8")
        with self.assertRaisesRegex(InventoryError, "Invalid Maven namespace"):
            generate(self.root, maven_tree=self.tree, maven_repository=repo)
        (self.root / "pom.xml").write_text('<project><version>0.3.41</version></project>',
                                           encoding="utf-8")
        with self.assertRaisesRegex(InventoryError, "Invalid Maven namespace"):
            generate(self.root)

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
        pom = ET.parse(checkout / "pom.xml").getroot()
        ns = "{http://maven.apache.org/POM/4.0.0}"
        self.assertEqual(pom.findtext(ns + "version"), "${revision}")
        version = pom.findtext(ns + "properties/" + ns + "revision")
        self.assertTrue(version)
        self.assertEqual(report["project"], "icu.funkye.clever:clever-core:" + version)
        self.assertGreater(report["counts"]["maven_direct"], 20)
        self.assertGreater(report["counts"]["npm_lock_packages"], 100)
        self.assertEqual(report["counts"]["maven_runtime_resolved"], None)
        console = [entry for entry in report["maven"]["declared_direct"]
                   if (entry["group"], entry["name"]) == ("icu.funkye.clever", "clever-console")]
        self.assertEqual(1, len(console))
        self.assertIn(console[0]["scope"], ("compile", "runtime"))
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
                self.assertIn("--maven-repository \"$HOME/.m2/repository\"", source)
                self.assertNotIn("continue-on-error", source)
                self.assertLess(source.index("name: Inventory third-party release dependencies"),
                                source.index("name: Package JVM release artifact"))


    def test_rc_audit_report_is_preserved_without_changing_release_assets(self):
        root = Path(__file__).resolve().parents[2]
        if not (root / ".github/workflows/jvm-release-candidate.yml").is_file():
            self.skipTest("release workflows present only in full checkout")
        for filename, mode, verified_step in (
            ("jvm-release-candidate.yml", "jvm",
             "Verify downloaded draft Release assets and SHA-256"),
            ("release-candidate.yml", "aot",
             "Verify downloaded six-file Native candidate Release"),
        ):
            with self.subTest(filename=filename):
                source = (root / ".github/workflows" / filename).read_text()
                step = "name: Preserve separate SHA-bound third-party audit Draft"
                self.assertEqual(source.count(step), 1)
                self.assertNotIn("actions/upload-artifact", source)
                self.assertIn("clever-runtime-dependencies.json", source)
                self.assertIn("clever-third-party-inventory.json", source)
                self.assertIn("> clever-third-party-inventory.sha256", source)
                self.assertIn("steps.candidate.outputs.sha", source)
                self.assertIn("steps.candidate.outputs.version", source)
                call = ('bash scripts/preserve_third_party_audit.sh '
                        '"$EXPECTED_SHA" "$EXPECTED_VERSION" ' + mode + ' "$RUNNER_TEMP"')
                self.assertIn(call, source)
                self.assertLess(source.index("name: Inventory third-party release dependencies"),
                                source.index("name: Package JVM release artifact"))
                self.assertLess(source.index("name: " + verified_step), source.index(step))
                # Audit storage must not modify canonical 4/6-file draft publication.
                self.assertEqual(source.count("gh release create"), 1)
                self.assertEqual(source.count("gh release download"), 1)
                self.assertTrue(source.rstrip().endswith(call))

    def test_pr_ci_exercises_original_license_metadata_on_real_maven_tree(self):
        root = Path(__file__).resolve().parents[2]
        workflow = root / ".github/workflows/graalvm-jvm.yml"
        if not workflow.is_file():
            self.skipTest("full GitHub Actions checkout required")
        text = workflow.read_text(encoding="utf-8")
        self.assertEqual(text.count(
            "name: Validate original Maven legal evidence against resolved dependencies"), 1)
        self.assertIn("-Dscope=runtime -DoutputType=json", text)
        self.assertIn("--maven-repository \"$HOME/.m2/repository\"", text)
        self.assertIn("--require-runtime-tree", text)
        self.assertLess(text.index("name: Package JVM JAR"),
                        text.index("name: Validate original Maven legal evidence"))
        # PR CI may retain the test-only JaCoCo report, but must not publish
        # its original third-party legal inventory as a release artifact.
        self.assertEqual(text.count("actions/upload-artifact@"), 1)
        upload = text.split("actions/upload-artifact@", 1)[1].split("\n      - name:", 1)[0]
        self.assertIn("path: core/target/site/jacoco/", upload)
        self.assertNotIn("clever-original-legal", upload)

    def test_shipped_jvm_binary_evidence_is_release_only_and_checksum_bound(self):
        root = Path(__file__).resolve().parents[2]
        if not (root / ".github/workflows/jvm-release-candidate.yml").is_file():
            self.skipTest("full checkout required for release-only evidence contract")
        script = (root / "scripts/preserve_third_party_audit.sh").read_text()
        self.assertIn("clever-packaged-jvm-contents.json", script)
        self.assertIn('-eq 5', script)
        self.assertIn('clever-shade-overlaps.json', script)
        self.assertIn(".original_maven_inventory_sha256 == $inventory_sha", script)
        self.assertNotIn('actions/upload-artifact', script)
        for name in ("jvm-release-candidate.yml", "release-candidate.yml"):
            with self.subTest(name=name):
                contents = (root / ".github/workflows" / name).read_text()
                step = "name: Fingerprint packaged JVM binary resources for legal review"
                self.assertEqual(contents.count(step), 1)
                self.assertEqual(contents.count("scripts/audit_jvm_binary_contents.py"), 1)
                self.assertIn("--inventory \"$RUNNER_TEMP/clever-third-party-inventory.json\"", contents)
                self.assertIn("--output \"$RUNNER_TEMP/clever-packaged-jvm-contents.json\"", contents)
                self.assertIn(
                    "clever-packaged-jvm-contents.json >> clever-third-party-inventory.sha256",
                    contents)
                self.assertLess(contents.index("name: Stage JVM release artifact"),
                                contents.index(step))
                self.assertLess(contents.index(step),
                                contents.index("name: Smoke packaged JVM artifact"))
                self.assertLess(contents.index(step),
                                contents.index("name: Preserve separate SHA-bound third-party audit Draft"))
                self.assertNotIn("actions/upload-artifact", contents)

    def test_draft_audit_publisher_is_shell_valid_and_rejects_invalid_identity(self):
        root = Path(__file__).resolve().parents[2]
        script = root / "scripts/preserve_third_party_audit.sh"
        if not script.is_file():
            self.skipTest("audit shell script present only in full checkout")
        source = script.read_text()
        for fragment in (
            'tag="candidate-audit-$mode-$version-$sha"',
            '[[ "$(git rev-parse HEAD)" == "$sha" ]]',
            'if gh api "$ref"',
            '--verify-tag --draft --prerelease',
            'gh release download "$tag"',
            'gh release view "$tag" --repo "$GITHUB_REPOSITORY" --json databaseId',
            'gh api "repos/$GITHUB_REPOSITORY/releases/$release_id"',
            'sha256sum --status -c clever-third-party-inventory.sha256',
            'cmp -s "$audit_dir/$name" "$download/$name"',
            'GITHUB_STEP_SUMMARY',
        ):
            with self.subTest(fragment=fragment):
                self.assertIn(fragment, source)
        self.assertNotIn("actions/upload-artifact", source)
        self.assertNotIn("releases/tags/$tag", source)
        syntax = subprocess.run(["bash", "-n", str(script)], check=False,
                                capture_output=True, text=True)
        self.assertEqual(syntax.returncode, 0, syntax.stderr)
        for args, expected_status in (([], 2), (["BAD", "0.3.41", "jvm", "/tmp"], 1),
                                      (["a" * 40, "bad", "jvm", "/tmp"], 1),
                                      (["a" * 40, "0.3.41", "invalid", "/tmp"], 1)):
            with self.subTest(args=args):
                result = subprocess.run(["bash", str(script), *args], check=False,
                                        capture_output=True, text=True)
                self.assertEqual(result.returncode, expected_status, result.stderr)


if __name__ == "__main__":
    unittest.main()

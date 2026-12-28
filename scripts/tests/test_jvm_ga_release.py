"""Standalone JVM GA artifact identity, integrity, and frontend regressions."""
import hashlib
import json
from pathlib import Path
import re
import shutil
import struct
import sys
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
from verify_release_artifacts import EvidenceError
from verify_jvm_release_artifacts import (
    verify_embedded_frontend_licenses, verify_jvm_artifacts, PROJECT_LEGAL_ENTRIES, THIRD_PARTY_LEGAL_ENTRIES,
    FRONTEND_LICENSE_REPORT, FRONTEND_LICENSE_FALLBACKS, FRONTEND_RUNTIME_LICENSES,
)

SHA = "a" * 40
TREE = "b" * 40
VERSION = "0.3.41"
NETTY = "4.2.21.Final"
JAR = f"clever-core-{VERSION}.jar"


class JvmArtifactEvidenceTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        packages = json.loads((ROOT / "console/src/main/frontend/package-lock.json").read_text())["packages"]
        self.frontend_licenses = [
            {"name": name, "version": packages["node_modules/" + name]["version"],
             "identifier": "MIT", "text": "Synthetic license text for verifier tests"}
            for name in ("antd", "react", "react-dom")
        ]
        self.frontend_licenses.extend(
            {"name": name, "version": version, "identifier": "MIT",
             "text": (ROOT / "LICENSES/third-party" / filename).read_text().strip()}
            for (name, version), filename in FRONTEND_LICENSE_FALLBACKS.items()
        )
        self.frontend_licenses.extend(
            {"name": name, "version": version, "identifier": "MIT",
             "text": "\n\n".join((ROOT / "LICENSES/third-party" / filename).read_text().strip()
                                  for filename in sources)}
            for (name, version), sources in FRONTEND_RUNTIME_LICENSES.items()
        )
        with zipfile.ZipFile(self.root / JAR, "w") as jar:
            jar.writestr("META-INF/MANIFEST.MF",
                         "Manifest-Version: 1.0\r\nMain-Class: icu.funkye.clever.CleverApplication\r\n\r\n")
            jar.writestr("icu/funkye/clever/CleverApplication.class",
                         b"\xca\xfe\xba\xbe" + struct.pack(">HH", 0, 69) + b"\x00\x01")
            jar.writestr("static/index.html",
                         '<!doctype html><html><head>'
                         '<script type="module" src="/console/assets/index-123.js"></script>'
                         '<link rel="stylesheet" href="/console/assets/index-123.css">'
                         '</head><body></body></html>')
            jar.writestr("static/assets/index-123.js", "console.log('test');")
            jar.writestr("static/assets/index-123.css", "body{}")
            jar.writestr(FRONTEND_LICENSE_REPORT, json.dumps(self.frontend_licenses))
            for name in (*PROJECT_LEGAL_ENTRIES, *THIRD_PARTY_LEGAL_ENTRIES):
                jar.writestr("META-INF/clever/" + name, (ROOT / name).read_bytes())
        self.provenance = {
            "sha": SHA, "tree": TREE, "version": VERSION,
            "runtime": "graalvm-25-jvm", "netty_version": NETTY,
            "antd_version": "6.6.5", "http3_probe_aioquic": "1.3.0",
            "java": "GraalVM 25", "maven": "Maven 3.9",
            "runner_image": "ubuntu-24.04", "postgres_image": "digest",
            "mysql_image": "digest"
        }
        self.write_manifest()
        self.write_checksums()

    def write_manifest(self):
        (self.root / "jvm-candidate.txt").write_text(
            "".join(f"{key}={value}\n" for key, value in self.provenance.items()))

    def write_checksums(self):
        (self.root / "jvm-checksums.sha256").write_text(
            "".join(hashlib.sha256((self.root / name).read_bytes()).hexdigest() + "  " + name + "\n"
                    for name in [JAR, "jvm-candidate.txt"]))

    def verify(self):
        verify_jvm_artifacts(self.root, sha=SHA, tree=TREE,
                             version=VERSION, netty_version=NETTY)

    def test_valid_frozen_jvm_candidate(self):
        self.verify()

    def write_frontend_license_report(self, data, *, duplicate=False):
        path = self.root / JAR
        with zipfile.ZipFile(path) as jar:
            members = [(item, jar.read(item)) for item in jar.infolist()
                       if item.filename != FRONTEND_LICENSE_REPORT]
        with zipfile.ZipFile(path, "w") as jar:
            for item, content in members:
                jar.writestr(item, content)
            if data is not None:
                jar.writestr(FRONTEND_LICENSE_REPORT, data)
                if duplicate:
                    jar.writestr(FRONTEND_LICENSE_REPORT, data)
        self.write_checksums()

    def test_missing_or_duplicate_frontend_license_report_is_rejected(self):
        self.write_frontend_license_report(None)
        with self.assertRaisesRegex(EvidenceError, "frontend license report"):
            self.verify()
        with self.assertWarns(UserWarning):
            self.write_frontend_license_report(json.dumps(self.frontend_licenses), duplicate=True)
        with self.assertRaisesRegex(EvidenceError, "ambiguous"):
            self.verify()

    def test_invalid_empty_or_incomplete_frontend_license_report_is_rejected(self):
        for data in (b"{", b"\xff", b"{}", b"[]", b"[null]"):
            with self.subTest(data=data):
                self.write_frontend_license_report(data)
                with self.assertRaises(EvidenceError):
                    self.verify()
        for field in ("name", "version", "identifier", "text"):
            for value in (None, " \n ", 12):
                with self.subTest(field=field, value=value):
                    entries = [dict(item) for item in self.frontend_licenses]
                    entries[0][field] = value
                    self.write_frontend_license_report(json.dumps(entries))
                    with self.assertRaisesRegex(EvidenceError, "missing license metadata or text"):
                        self.verify()

    def test_frontend_license_identity_and_coverage_must_match_lockfile(self):
        for field, value in (("version", "0.0.0"), ("name", "unbundled-example"),
                             ("identifier", "Apache-2.0")):
            with self.subTest(field=field):
                entries = [dict(item) for item in self.frontend_licenses]
                entries[0][field] = value
                self.write_frontend_license_report(json.dumps(entries))
                with self.assertRaisesRegex(EvidenceError, "lockfile"):
                    self.verify()
        self.write_frontend_license_report(json.dumps(self.frontend_licenses + [self.frontend_licenses[0]]))
        with self.assertRaisesRegex(EvidenceError, "Duplicate frontend"):
            self.verify()
        for name in ("antd", "react", "react-dom", "@ant-design/icons-svg", "is-mobile"):
            with self.subTest(missing=name):
                entries = [item for item in self.frontend_licenses if item["name"] != name]
                self.write_frontend_license_report(json.dumps(entries))
                with self.assertRaisesRegex(EvidenceError, "omits a required"):
                    self.verify()

    def test_npm_omitted_license_texts_match_pinned_upstream_sources(self):
        digests = {
            "ant-design-icons-svg-4.6.0-LICENSE.txt":
                "5d367fb0a07340571542eb4ee8eb1add62d37b71bad6786a57c2e9a86bf76c70",
            "is-mobile-5.0.0-LICENSE.txt":
                "a1bd5deadb6a06dd74efa852c1b8b23f63b67f2214fbe9c8bd591da51da69268",
        }
        for (name, version), filename in FRONTEND_LICENSE_FALLBACKS.items():
            with self.subTest(name=name):
                source = ROOT / "LICENSES/third-party" / filename
                self.assertEqual(digests[filename], hashlib.sha256(source.read_bytes()).hexdigest())
                entries = [dict(item) for item in self.frontend_licenses]
                for item in entries:
                    if (item["name"], item["version"]) == (name, version):
                        item["text"] = "MIT text with the upstream copyright omitted"
                self.write_frontend_license_report(json.dumps(entries))
                with self.assertRaisesRegex(EvidenceError, "differs from pinned upstream"):
                    self.verify()

    def test_generated_runtime_credits_cannot_be_removed_or_replaced(self):
        for name, version in (("vite", "8.2.2"), ("rolldown", "1.2.13")):
            entries = [entry for entry in self.frontend_licenses if entry["name"] != name]
            with self.subTest(missing=name):
                self.write_frontend_license_report(json.dumps(entries))
                with self.assertRaisesRegex(EvidenceError, "omits a required"):
                    self.verify()
            with self.subTest(altered=name):
                entries.append({"name": name, "version": version, "identifier": "MIT",
                                "text": "MIT without the authors and original permission notice"})
                self.write_frontend_license_report(json.dumps(entries))
                with self.assertRaisesRegex(EvidenceError, "differs from pinned upstream"):
                    self.verify()

    def test_generated_license_source_must_be_a_regular_file(self):
        source = self.root / "checkout"
        lock = Path("console/src/main/frontend/package-lock.json")
        (source / lock).parent.mkdir(parents=True)
        shutil.copyfile(ROOT / lock, source / lock)
        directory = Path("LICENSES/third-party")
        shutil.copytree(ROOT / directory, source / directory)
        vite = directory / "vite-8.2.2-LICENSE.txt"
        (source / vite).unlink()
        (source / vite).symlink_to(ROOT / vite)
        with zipfile.ZipFile(self.root / JAR) as jar:
            with self.assertRaisesRegex(EvidenceError, "unsafe frontend license source: vite"):
                verify_embedded_frontend_licenses(jar, source)

    def test_tampered_jar_is_rejected(self):
        (self.root / JAR).write_bytes(b"tampered")
        with self.assertRaisesRegex(EvidenceError, "SHA-256 mismatch"):
            self.verify()

    def test_wrong_antd_version_even_with_matching_checksum_is_rejected(self):
        self.provenance["antd_version"] = "6.6.4"
        self.write_manifest()
        self.write_checksums()
        with self.assertRaisesRegex(EvidenceError, "provenance mismatch: antd_version"):
            self.verify()

    def test_wrong_sha_tree_version_and_missing_field_are_rejected(self):
        for field, value in [("sha", "c" * 40), ("tree", "c" * 40),
                             ("version", "0.3.42"), ("runtime", ""),
                             ("http3_probe_aioquic", "1.2.0")]:
            with self.subTest(field=field):
                previous = self.provenance[field]
                self.provenance[field] = value
                self.write_manifest()
                self.write_checksums()
                with self.assertRaises(EvidenceError):
                    self.verify()
                self.provenance[field] = previous

    def test_unexpected_files_and_symlinks_are_rejected(self):
        extra = self.root / "extra.txt"
        extra.write_text("not a candidate")
        with self.assertRaisesRegex(EvidenceError, "artifact directory mismatch"):
            self.verify()
        extra.unlink()
        jar = self.root / JAR
        jar.unlink()
        jar.symlink_to(self.root / "jvm-candidate.txt")
        with self.assertRaisesRegex(EvidenceError, "non-symlink"):
            self.verify()

    def test_missing_frontend_in_jar_is_rejected(self):
        jar = self.root / JAR
        with zipfile.ZipFile(jar, "w") as archive:
            archive.writestr("META-INF/MANIFEST.MF",
                             "Manifest-Version: 1.0\r\nMain-Class: icu.funkye.clever.CleverApplication\r\n\r\n")
            archive.writestr("icu/funkye/clever/CleverApplication.class",
                             b"\xca\xfe\xba\xbe" + struct.pack(">HH", 0, 69) + b"\x00\x01")
        self.write_checksums()
        with self.assertRaisesRegex(EvidenceError, "management console"):
            self.verify()

    def test_jar_with_missing_referenced_js_asset_is_rejected(self):
        jar = self.root / JAR
        with zipfile.ZipFile(jar) as archive:
            contents = {name: archive.read(name) for name in archive.namelist()}
        contents["static/index.html"] = contents["static/index.html"].replace(
            b"/console/assets/index-123.js", b"/console/assets/missing-999.js"
        )
        with zipfile.ZipFile(jar, "w") as archive:
            for name, data in contents.items():
                archive.writestr(name, data)
        self.write_checksums()
        with self.assertRaisesRegex(EvidenceError, "referenced frontend asset missing"):
            self.verify()

    def test_standalone_shaded_jar_must_carry_own_license_and_notice(self):
        self.verify()
        jar_path = self.root / JAR
        with zipfile.ZipFile(jar_path) as jar:
            original = {name: jar.read(name) for name in jar.namelist()}
        for name in ("LICENSE", "NOTICE"):
            with self.subTest(name=name):
                contents = original.copy()
                contents.pop("META-INF/clever/" + name)
                with zipfile.ZipFile(jar_path, "w") as jar:
                    for path, data in contents.items():
                        jar.writestr(path, data)
                self.write_checksums()
                with self.assertRaisesRegex(EvidenceError, "missing or ambiguous project " + name):
                    self.verify()
        with zipfile.ZipFile(jar_path, "w") as jar:
            for path, data in original.items():
                jar.writestr(path, data)
        self.write_checksums()
        self.verify()

    def test_jar_embeds_full_conjunctive_terms_and_original_postgresql_license(self):
        self.verify()
        original = self.root / JAR
        with zipfile.ZipFile(original) as archive:
            members = {name: archive.read(name) for name in archive.namelist()}
        for name in (*PROJECT_LEGAL_ENTRIES[2:], *THIRD_PARTY_LEGAL_ENTRIES):
            with self.subTest(name=name):
                target = "META-INF/clever/" + name
                altered = dict(members)
                altered.pop(target)
                with zipfile.ZipFile(original, "w") as archive:
                    for path, bytes_ in altered.items():
                        archive.writestr(path, bytes_)
                self.write_checksums()
                with self.assertRaisesRegex(EvidenceError, "missing or ambiguous"):
                    self.verify()
                altered[target] = b"Tampered third-party/project license"
                with zipfile.ZipFile(original, "w") as archive:
                    for path, bytes_ in altered.items():
                        archive.writestr(path, bytes_)
                self.write_checksums()
                with self.assertRaisesRegex(EvidenceError, "differs from source"):
                    self.verify()
        with zipfile.ZipFile(original, "w") as archive:
            for path, bytes_ in members.items():
                archive.writestr(path, bytes_)
        self.write_checksums()
        self.verify()

    def test_standalone_jar_notice_bytes_cannot_be_changed_independently(self):
        jar_path = self.root / JAR
        with zipfile.ZipFile(jar_path) as jar:
            contents = {name: jar.read(name) for name in jar.namelist()}
        contents["META-INF/clever/NOTICE"] += b"\nTampered\n"
        with zipfile.ZipFile(jar_path, "w") as jar:
            for name, data in contents.items():
                jar.writestr(name, data)
        self.write_checksums()
        with self.assertRaisesRegex(EvidenceError, "NOTICE differs from source"):
            self.verify()

    def test_snapshot_identity_and_untrusted_antd_override_rejected(self):
        with self.assertRaisesRegex(EvidenceError, "frozen"):
            verify_jvm_artifacts(self.root, sha=SHA, tree=TREE, version="0.3.41-SNAPSHOT",
                                 netty_version=NETTY)
        with self.assertRaisesRegex(EvidenceError, "Ant Design 6.6.5"):
            verify_jvm_artifacts(self.root, sha=SHA, tree=TREE, version=VERSION,
                                 netty_version=NETTY, antd_version="6.6.4")


class FrontendAntDesignContractTest(unittest.TestCase):
    def test_console_pins_antd_and_all_direct_dependencies(self):
        path = ROOT / "console/src/main/frontend"
        package = json.loads((path / "package.json").read_text())
        self.assertEqual("6.6.5", package["dependencies"]["antd"])
        self.assertEqual("19.2.8", package["dependencies"]["react"])
        self.assertEqual("19.2.8", package["dependencies"]["react-dom"])
        for section in ("dependencies", "devDependencies"):
            self.assertTrue(all(re.fullmatch(r"\d+\.\d+\.\d+", version)
                                for version in package[section].values()))
        self.assertIn("verify:antd", package["scripts"]["build"])
        lock = json.loads((path / "package-lock.json").read_text())
        self.assertEqual(3, lock["lockfileVersion"])
        self.assertEqual("clever-console", lock["packages"][""]["name"])
        self.assertEqual("6.6.5", lock["packages"][""]["dependencies"]["antd"])
        for name, pinned in {**package["dependencies"], **package["devDependencies"]}.items():
            self.assertEqual(pinned, lock["packages"]["node_modules/" + name]["version"], name)
        for name, metadata in lock["packages"].items():
            if name and "resolved" in metadata:
                self.assertTrue(metadata.get("integrity"), name)
        pom = (ROOT / "console/pom.xml").read_text()
        self.assertIn("<arguments>ci --no-audit --no-fund</arguments>", pom)
        self.assertNotIn("<arguments>install --no-audit --no-fund</arguments>", pom)
        source = (path / "src/main.tsx").read_text()
        self.assertIn("from 'antd'", source)
        gateway_source = (path / "src/pages/GatewayPage.tsx").read_text()
        for component in ("Form", "Table", "Input", "Select", "Popconfirm", "Card", "ConfigProvider"):
            self.assertIn(component, source + gateway_source)
        self.assertNotRegex(source, r"<(button|input|form|select|table|textarea)\b")
        # Interactive session JWTs may persist; pasted API/workload credentials
        # stay in memory and first clear any previously stored session JWT.
        storage_keys = re.findall(r"localStorage\.(?:getItem|setItem)\('([^']+)'", source)
        self.assertEqual(["clever.console.locale", "clever.console.locale"], storage_keys)
        self.assertIn("const SESSION_TOKEN_STORAGE_KEY = 'clever.console.session-token'", source)
        self.assertIn("storeSessionToken(body.access_token)", source)
        self.assertIn("clearStoredSessionToken(allSessions ? undefined : token)", source)
        self.assertIn("clearStoredSessionToken(); setToken(tokenDraft.trim())", source)
        self.assertNotIn("storeSessionToken(tokenDraft", source)
        self.assertNotIn("sessionStorage", source)
        self.assertIn("{t('clearCredentials')}", source)
        self.assertIn("setToken('')", source)
        self.assertIn("setGateways([])", gateway_source)
        self.assertIn("verify:i18n", package["scripts"]["build"])

    def test_jvm_rc_branch_ref_binds_frozen_version_and_exact_sha(self):
        workflow = (ROOT / ".github/workflows/jvm-release-candidate.yml").read_text()
        preflight = (ROOT / "scripts/verify_jvm_rc_identity.py").read_text()
        self.assertIn("    tags:\n      - 'jvm-rc-*'", workflow)
        self.assertIn("    branches:\n      - 'jvm-rc-*'", workflow)
        self.assertIn("python3 scripts/verify_jvm_rc_identity.py", workflow)
        self.assertIn('expected_ref = f"jvm-rc-{version}-{sha}"', preflight)
        self.assertIn('if ref_name != expected_ref:', preflight)
        self.assertIn('if ref_type not in ("branch", "tag"):', preflight)
        self.assertIn('requested_sha != sha or requested_version != version', preflight)
        self.assertIn("  cancel-in-progress: false", workflow)
        self.assertNotIn("  pull_request:", workflow)
        self.assertNotIn("help:evaluate", workflow)
        self.assertNotIn("scripts/build-native.sh", workflow)

    def test_jvm_rc_stores_and_redownloads_verified_candidate_artifact(self):
        workflow = (ROOT / ".github/workflows/jvm-release-candidate.yml").read_text()
        upload = "      - name: Upload verified JVM candidate artifact"
        download = "      - name: Download verified JVM candidate artifact"
        verify = "      - name: Verify downloaded JVM candidate artifact and SHA-256"
        self.assertLess(workflow.index("      - name: Independently verify JVM-only candidate"),
                        workflow.index(upload))
        self.assertLess(workflow.index(upload), workflow.index(download))
        self.assertLess(workflow.index(download), workflow.index(verify))
        upload_step = workflow.split(upload, 1)[1].split(download, 1)[0]
        self.assertIn("name: clever-jvm-rc-${{ steps.candidate.outputs.version }}-"
                      "${{ steps.candidate.outputs.sha }}-${{ github.run_attempt }}", upload_step)
        self.assertIn("path: release-artifacts/", upload_step)
        self.assertIn("compression-level: 0", upload_step)
        verify_step = workflow.split(verify, 1)[1].split("\n      - name:", 1)[0]
        self.assertIn('diff -qr release-artifacts "$RUNNER_TEMP/jvm-candidate-downloaded"', verify_step)
        self.assertIn("scripts/verify_jvm_release_artifacts.py", verify_step)
        self.assertIn('--with-distribution --artifacts "$RUNNER_TEMP/jvm-candidate-downloaded"', verify_step)

    def test_jvm_rc_builds_and_revalidates_installable_distribution(self):
        workflow = (ROOT / ".github/workflows/jvm-release-candidate.yml").read_text()
        package_step = "      - name: Assemble and verify JVM deployment distribution"
        self.assertIn(package_step, workflow)
        self.assertIn("python3 distribution/package.py build --runtime jvm", workflow)
        self.assertIn("--with-distribution --artifacts release-artifacts", workflow)
        self.assertIn('clever-$EXPECTED_VERSION-jvm-linux-amd64.tar.gz', workflow)
        self.assertLess(workflow.index("      - name: Independently verify JVM-only candidate"),
                        workflow.index(package_step))
        self.assertLess(workflow.index(package_step),
                        workflow.index("      - name: Upload verified JVM candidate artifact"))
        self.assertNotIn("distribution/package.py build --runtime aot", workflow)

    def test_jvm_rc_has_no_native_build_or_native_artifact(self):
        workflow = (ROOT / ".github/workflows/jvm-release-candidate.yml").read_text()
        self.assertIn("scripts/verify_jvm_release_artifacts.py", workflow)
        self.assertIn("npm", (ROOT / "console/pom.xml").read_text())
        self.assertIn("CLEVER_SMOKE_RUNTIME: jvm", workflow)
        self.assertIn("CLEVER_DB_DIALECT: mysql", workflow)
        self.assertIn('smoke-native.sh "$launcher"', workflow)
        self.assertIn("CLEVER_SMOKE_DISTRIBUTION: 'true'", workflow)
        self.assertLess(workflow.index("Prepare verified JVM deployment archive for runtime smoke"),
                        workflow.index("Smoke packaged JVM artifact on GraalVM 25"))
        self.assertNotIn("build-native.sh", workflow)
        self.assertNotIn("native-image", workflow.lower())
        self.assertNotIn("core/target/clever\n", workflow)
        self.assertIn("--netty-version", workflow)
        self.assertIn("jvm-candidate.txt", workflow)


if __name__ == "__main__":
    unittest.main()

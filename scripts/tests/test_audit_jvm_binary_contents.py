"""Deterministic, offline evidence checks for the *shipped* shaded JVM archive."""
from __future__ import annotations

from io import BytesIO
import json
from pathlib import Path
import stat
import sys
import tempfile
import unittest
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from audit_jvm_binary_contents import EvidenceError, audit, main, file_digest


class ShadedJvmContentsTest(unittest.TestCase):
    def setUp(self):
        td = tempfile.TemporaryDirectory()
        self.addCleanup(td.cleanup)
        self.root = Path(td.name)
        self.jar = self.root / "clever-core-0.3.41.jar"
        self.inventory = self.root / "third-party.json"
        self.report = {
            "format_version": 1,
            "project": "icu.funkye.clever:clever-core:0.3.41",
            "verdict": "INVENTORY_ONLY_NOT_LEGAL_APPROVAL",
            "counts": {"npm_lock_packages": 134, "maven_runtime_resolved": 60},
        }
        self.write_inventory()
        self.entries = [
            ("META-INF/MANIFEST.MF", b"Manifest-Version: 1.0\n", None),
            ("icu/funkye/clever/CleverApplication.class", b"\xca\xfe\xba\xbe", None),
            ("static/index.html", b"<html>example</html>", None),
            ("static/assets/app-123.js", b"const x=1;", None),
            ("META-INF/LICENSE.txt", b"Apache License for example", None),
            ("META-INF/license/LICENSE.boringssl.txt", b"BSD sample", None),
            ("META-INF/maven/io.netty/netty-common/pom.properties",
             b"groupId=io.netty\nartifactId=netty-common\n", None),
            ("META-INF/native/libnetty_quic_linux_x86_64.so", b"\x7fELF", None),
        ]
        self.write_jar()

    def write_inventory(self):
        self.inventory.write_text(json.dumps(self.report), encoding="utf-8")

    def write_jar(self):
        with zipfile.ZipFile(self.jar, "w", zipfile.ZIP_DEFLATED) as archive:
            for name, data, mode in self.entries:
                info = zipfile.ZipInfo(name)
                if mode is not None:
                    info.create_system = 3
                    info.external_attr = mode << 16
                archive.writestr(info, data)

    def test_report_covers_shipped_resources_and_is_deterministic(self):
        a = audit(self.jar, self.inventory)
        self.assertEqual(a, audit(self.jar, self.inventory))
        self.assertEqual(a["verdict"], "BINARY_CONTENT_EVIDENCE_ONLY_NOT_LEGAL_APPROVAL")
        self.assertEqual(a["shaded_jar"]["sha256"], file_digest(self.jar))
        self.assertEqual(a["frozen_maven_npm_inventory"]["sha256"], file_digest(self.inventory))
        self.assertEqual(a["candidate_version"], "0.3.41")
        self.assertEqual(a["shaded_jar"]["class_count"], 1)
        self.assertEqual(a["shaded_jar"]["frontend_file_count"], 2)
        self.assertEqual(len(a["embedded_license_like_resources"]), 2)
        self.assertEqual(len(a["embedded_native_libraries"]), 1)
        self.assertEqual(len(a["embedded_maven_properties"]), 1)
        self.assertEqual(a["frontend_bundled_assets"][0]["path"], "static/assets/app-123.js")
        self.assertTrue(any("not proof" in text for text in a["review_limits"]))

    def test_absent_optional_legal_resources_is_reported_not_approved(self):
        self.entries = [e for e in self.entries if "LICENSE" not in e[0]]
        self.write_jar()
        a = audit(self.jar, self.inventory)
        self.assertEqual(a["embedded_license_like_resources"], [])
        self.assertIn("NOT_LEGAL_APPROVAL", a["verdict"])

    def test_wrong_version_and_missing_resolved_inventory_are_blocked(self):
        for key, value in (
            ("project", "icu.funkye.clever:clever-core:0.3.40"),
            ("verdict", "LEGAL_APPROVED"),
        ):
            with self.subTest(key=key):
                original = self.report[key]
                self.report[key] = value
                self.write_inventory()
                with self.assertRaises(EvidenceError):
                    audit(self.jar, self.inventory)
                self.report[key] = original
        self.report["counts"]["maven_runtime_resolved"] = None
        self.write_inventory()
        with self.assertRaisesRegex(EvidenceError, "resolved Maven/npm"):
            audit(self.jar, self.inventory)

    def test_duplicate_unsafe_and_symlinked_zip_entries_fail_closed(self):
        for label, name, mode in (
            ("traversal", "../META-INF/LICENSE.txt", None),
            ("absolute", "/tmp/LICENSE.txt", None),
            ("backslash", "META-INF\\LICENSE.txt", None),
            ("symlink", "META-INF/LICENSE.fake", stat.S_IFLNK | 0o777),
        ):
            with self.subTest(label=label):
                self.entries.append((name, b"resource", mode))
                self.write_jar()
                with self.assertRaises(EvidenceError):
                    audit(self.jar, self.inventory)
                self.entries.pop()
        self.entries.append(self.entries[-1])
        self.write_jar()
        with self.assertRaisesRegex(EvidenceError, "Duplicate"):
            audit(self.jar, self.inventory)

    def test_zip_oversized_legal_resource_fails_closed(self):
        self.entries.append(("NOTICE.md", b"N" * (2 * 1024 * 1024 + 1), None))
        self.write_jar()
        with self.assertRaisesRegex(EvidenceError, "Oversized embedded"):
            audit(self.jar, self.inventory)

    def test_missing_frontend_or_executable_class_is_blocked(self):
        for unwanted in ("static/index.html", "icu/funkye/clever/CleverApplication.class"):
            with self.subTest(unwanted=unwanted):
                original = list(self.entries)
                self.entries = [x for x in original if x[0] != unwanted]
                self.write_jar()
                with self.assertRaisesRegex(EvidenceError, "missing executable classes or frontend"):
                    audit(self.jar, self.inventory)
                self.entries = original

    def test_inventory_and_jar_symlinks_are_blocked(self):
        content = self.inventory.read_bytes()
        self.inventory.unlink()
        self.inventory.symlink_to(self.jar)
        with self.assertRaises(EvidenceError):
            audit(self.jar, self.inventory)
        self.inventory.unlink()
        self.inventory.write_bytes(content)
        artifact = self.root / "original.jar"
        self.jar.rename(artifact)
        self.jar.symlink_to(artifact)
        with self.assertRaisesRegex(EvidenceError, "symlink"):
            audit(self.jar, self.inventory)

    def test_cli_creates_exact_report_once_without_overwrite(self):
        target = self.root / "audit-report.json"
        args = ["--jar", str(self.jar), "--inventory", str(self.inventory),
                "--output", str(target)]
        self.assertEqual(main(args), 0)
        self.assertEqual(main(args), 1)
        result = json.loads(target.read_text())
        self.assertEqual(result["shaded_jar"]["sha256"], file_digest(self.jar))


if __name__ == "__main__":
    unittest.main()

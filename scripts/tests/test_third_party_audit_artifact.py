"""Offline verification of the SHA-bound third-party audit artifact."""
from __future__ import annotations

import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
VERIFIER = ROOT / "scripts/verify_third_party_audit_artifact.sh"
VERSION = "0.3.41"
SHA = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()


@unittest.skipUnless(shutil.which("jq") and shutil.which("sha256sum"),
                     "jq and sha256sum are required for the audit verifier")
class ThirdPartyAuditArtifactTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.audit = Path(temporary.name) / "audit"
        self.audit.mkdir()
        self.write_sources(VERSION)

    def write_sources(self, version):
        jar_digest = "a" * 64
        inventory = {
            "format_version": 1,
            "project": "icu.funkye.clever:clever-core:" + version,
            "verdict": "INVENTORY_ONLY_NOT_LEGAL_APPROVAL",
        }
        inventory_bytes = (json.dumps(inventory, sort_keys=True) + "\n").encode()
        self.sources = {
            "clever-runtime-dependencies.json": b'{"root":"clever-core"}\n',
            "clever-third-party-inventory.json": inventory_bytes,
            "clever-packaged-jvm-contents.json": (
                json.dumps({
                    "format_version": 1,
                    "verdict": "BINARY_CONTENT_EVIDENCE_ONLY_NOT_LEGAL_APPROVAL",
                    "candidate_version": version,
                    "shaded_jar": {
                        "filename": "clever-core-" + version + ".jar",
                        "sha256": jar_digest,
                    },
                    "frozen_maven_npm_inventory": {
                        "sha256": hashlib.sha256(inventory_bytes).hexdigest(),
                    },
                }, sort_keys=True) + "\n").encode(),
            "clever-shade-overlaps.json": (
                json.dumps({
                    "format_version": 1,
                    "verdict": "SHADE_RESOURCE_COLLISIONS_REVIEW_REQUIRED_NOT_LEGAL_APPROVAL",
                    "candidate_sha": SHA,
                    "original_maven_inventory_sha256": hashlib.sha256(inventory_bytes).hexdigest(),
                    "shaded_jar": {
                        "filename": "clever-core-" + version + ".jar",
                        "sha256": jar_digest,
                    },
                }, sort_keys=True) + "\n").encode(),
        }
        for name, payload in self.sources.items():
            (self.audit / name).write_bytes(payload)
        self.refresh_checksums()

    def refresh_checksums(self):
        checksums = "".join(
            hashlib.sha256((self.audit / name).read_bytes()).hexdigest()
            + "  " + name + "\n"
            for name in self.sources
        )
        (self.audit / "clever-third-party-inventory.sha256").write_text(checksums)

    def invoke(self, *, version=VERSION, sha=SHA, directory=None):
        return subprocess.run(
            ["bash", str(VERIFIER), sha, version, str(directory or self.audit)],
            cwd=ROOT, capture_output=True, text=True, timeout=10, check=False)

    def test_verifies_original_and_downloaded_audit_evidence(self):
        original = self.invoke()
        self.assertEqual(original.returncode, 0, original.stderr)

        downloaded = self.audit.with_name("downloaded")
        shutil.copytree(self.audit, downloaded)
        result = self.invoke(directory=downloaded)
        self.assertEqual(result.returncode, 0, result.stderr)

        for name in self.sources:
            with self.subTest(name=name):
                file = downloaded / name
                original_bytes = file.read_bytes()
                file.write_bytes(b"tampered\n")
                self.assertNotEqual(self.invoke(directory=downloaded).returncode, 0)
                file.write_bytes(original_bytes)

    def test_missing_or_symlink_evidence_fails(self):
        evidence = self.audit / "clever-shade-overlaps.json"
        target = self.audit.with_name("shade.json")
        evidence.rename(target)
        self.assertIn("missing or unsafe audit evidence", self.invoke().stderr)

        evidence.symlink_to(target)
        self.assertIn("missing or unsafe audit evidence", self.invoke().stderr)

    def test_rejects_a_different_checkout_sha(self):
        other_sha = "0" * 40
        result = self.invoke(sha=other_sha)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("audit does not match checked-out SHA", result.stderr)

    def test_verifies_frozen_rc_qualified_version(self):
        version = "0.3.42-RC2"
        self.write_sources(version)
        result = self.invoke(version=version)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_checksum_manifest_requires_each_four_evidence_files_exactly_once(self):
        manifest = self.audit / "clever-third-party-inventory.sha256"
        original = manifest.read_bytes()
        lines = original.splitlines(keepends=True)
        self.assertEqual(len(lines), 4)
        samples = (
            ("missing final source", b"".join(lines[:-1])),
            ("duplicate first source", original + lines[0]),
            ("unexpected extra source", original + b"0" * 64 + b"  unknown.json\n"),
            ("path traversal", lines[0].replace(
                b"clever-runtime-dependencies.json", b"../outside.json") + b"".join(lines[1:])),
            ("binary checksum mode", lines[0].replace(b"  ", b" *", 1)
             + b"".join(lines[1:])),
            ("noncanonical CRLF", original.replace(b"\n", b"\r\n")),
            ("upper-case digest", lines[0][:64].upper() + lines[0][64:] + b"".join(lines[1:])),
            ("extra empty line", original + b"\n"),
            ("missing final newline", original.rstrip(b"\n")),
            ("non-ASCII", original + b"\xff"),
        )
        for label, payload in samples:
            with self.subTest(label=label):
                manifest.write_bytes(payload)
                result = self.invoke()
                self.assertNotEqual(result.returncode, 0, result.stderr)
                self.assertIn("checksum", result.stderr.lower())
        manifest.write_bytes(original)

    def test_cross_report_inconsistency_fails_even_with_valid_checksums(self):
        cases = (
            ("clever-third-party-inventory.json", "project",
             "icu.funkye.clever:clever-core:0.3.40"),
            ("clever-packaged-jvm-contents.json", "candidate_version", "0.3.40"),
            ("clever-packaged-jvm-contents.json", "frozen_maven_npm_inventory",
             {"sha256": "f" * 64}),
            ("clever-shade-overlaps.json", "candidate_sha", "f" * 40),
            ("clever-shade-overlaps.json", "original_maven_inventory_sha256", "f" * 64),
            ("clever-shade-overlaps.json", "shaded_jar",
             {"filename": "clever-core-" + VERSION + ".jar", "sha256": "b" * 64}),
        )
        for filename, key, value in cases:
            with self.subTest(filename=filename, key=key):
                path = self.audit / filename
                original = path.read_bytes()
                obj = json.loads(original)
                obj[key] = value
                path.write_text(json.dumps(obj))
                # The SHA256 manifest is freshly re-signed, but reports disagree.
                self.refresh_checksums()
                failed = self.invoke()
                self.assertNotEqual(failed.returncode, 0, failed.stderr)
                path.write_bytes(original)
                self.refresh_checksums()


if __name__ == "__main__":
    unittest.main()

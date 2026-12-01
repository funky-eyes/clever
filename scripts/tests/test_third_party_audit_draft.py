"""Offline end-to-end tests for the SHA-bound third-party audit Draft publisher.

These tests intentionally mock gh/git: no tag, release, or network call is made.
"""
from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
PUBLISHER = ROOT / "scripts/preserve_third_party_audit.sh"
SHA = "b" * 40
VERSION = "0.3.41"

# The mock is strict enough to test metadata validation and failure behavior.
GITHUB_STUB = r'''#!/usr/bin/env python3
import json
import os
from pathlib import Path
import shutil
import sys

args = sys.argv[1:]
root = Path(os.environ["GH_MOCK_DIR"])
tag_path = root / "tag"
draft_path = root / "draft"
upload_path = root / "uploads"
sha = os.environ["GH_MOCK_SHA"]
files = [
    "clever-runtime-dependencies.json",
    "clever-third-party-inventory.json",
    "clever-packaged-jvm-contents.json",
    "clever-shade-overlaps.json",
    "clever-third-party-inventory.sha256",
]

def fail(why):
    print("stub gh: " + why, file=sys.stderr)
    sys.exit(1)

if args[:1] == ["api"]:
    if "--method" in args:
        if "POST" not in args or not any(a.startswith("ref=refs/tags/") for a in args):
            fail("unexpected mutation")
        if tag_path.exists():
            fail("cannot overwrite tag")
        tag_path.write_text(sha)
        print("{}")
    elif "git/ref/tags/" in args[1]:
        if not tag_path.exists():
            fail("missing ref")
        if "--jq" in args:
            print(tag_path.read_text())
        else:
            print(json.dumps({"object": {"sha": tag_path.read_text()}}))
    elif "/releases/123" in args[1]:
        if not draft_path.exists():
            fail("missing release")
        names = list(files)
        if os.environ.get("GH_MOCK_EXTRA_ASSET") == "1":
            names.append("unapproved-extra.txt")
        print(json.dumps({
            "tag_name": draft_path.read_text(),
            "draft": os.environ.get("GH_MOCK_NOT_DRAFT") != "1",
            "prerelease": True,
            "assets": [{"name": n} for n in names],
        }))
    else:
        fail("unexpected API route " + str(args))
elif args[:2] == ["release", "create"]:
    if not tag_path.exists() or draft_path.exists():
        fail("cannot create mutable release")
    if not all(flag in args for flag in ("--verify-tag", "--draft", "--prerelease")):
        fail("draft or verification flags missing")
    provided = [Path(x) for x in args if x.endswith(".json") or x.endswith(".sha256")]
    if sorted(p.name for p in provided) != sorted(files):
        fail("wrong upload file inventory")
    upload_path.mkdir()
    for p in provided:
        shutil.copyfile(p, upload_path / p.name)
    draft_path.write_text(args[2])
    print("https://github.com/funky-eyes/clever/releases/tag/" + args[2])
elif args[:2] == ["release", "download"]:
    if not draft_path.exists() or draft_path.read_text() != args[2]:
        fail("missing draft for download")
    out = Path(args[args.index("--dir") + 1])
    if not out.is_dir():
        fail("download target missing")
    for p in upload_path.iterdir():
        shutil.copyfile(p, out / p.name)
    if os.environ.get("GH_MOCK_TAMPER_DOWNLOAD") == "1":
        (out / files[1]).write_text('{"tampered":true}')
elif args[:2] == ["release", "view"]:
    if not draft_path.exists() or draft_path.read_text() != args[2]:
        fail("missing draft view")
    print("123")
else:
    fail("unsupported gh call " + str(args))
'''
GIT_STUB = r'''#!/usr/bin/env python3
import os
import sys
if sys.argv[1:] != ["rev-parse", "HEAD"]:
    sys.exit(1)
print(os.environ["GH_MOCK_SHA"])
'''


@unittest.skipUnless(PUBLISHER.is_file(), "full Clever checkout is required")
class ThirdPartyAuditPublisherE2ETest(unittest.TestCase):
    def setUp(self):
        self.td = tempfile.TemporaryDirectory()
        self.addCleanup(self.td.cleanup)
        self.root = Path(self.td.name)
        self.bin = self.root / "bin"
        self.bin.mkdir()
        self.mock = self.root / "gh"
        self.mock.mkdir()
        self.audit = self.root / "audit"
        self.audit.mkdir()
        for name, source in (("gh", GITHUB_STUB), ("git", GIT_STUB)):
            path = self.bin / name
            path.write_text(source)
            path.chmod(0o755)

        self.write_sources(VERSION)
        self.summary = self.root / "summary.md"
        self.env = {**os.environ,
                    "PATH": str(self.bin) + os.pathsep + os.environ.get("PATH", ""),
                    "GH_TOKEN": "test-only-token",
                    "GITHUB_REPOSITORY": "funky-eyes/clever",
                    "GITHUB_STEP_SUMMARY": str(self.summary),
                    "GH_MOCK_DIR": str(self.mock),
                    "GH_MOCK_SHA": SHA}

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

    def invoke(self, *, version=VERSION, mode="jvm", extra: dict | None = None) -> subprocess.CompletedProcess:
        return subprocess.run(
            ["bash", str(PUBLISHER), SHA, version, mode, str(self.audit)],
            env={**self.env, **(extra or {})}, capture_output=True,
            text=True, timeout=10, check=False)

    def test_publishes_audit_only_draft_and_verifies_download_bytes(self):
        if not shutil.which("jq"):
            self.skipTest("jq is necessary for release metadata validation")
        result = self.invoke()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue((self.mock / "tag").exists())
        self.assertEqual((self.mock / "tag").read_text(), SHA)
        self.assertEqual(
            (self.mock / "draft").read_text(),
            "candidate-audit-jvm-" + VERSION + "-" + SHA)
        summary = self.summary.read_text()
        self.assertIn("Third-party audit Draft:", summary)
        self.assertIn("NOT a GA candidate asset", summary)
        downloaded = self.audit / "third-party-audit-downloaded"
        for name in (*self.sources, "clever-third-party-inventory.sha256"):
            self.assertEqual((self.audit / name).read_bytes(),
                             (downloaded / name).read_bytes())

    def test_qualified_version_is_preserved_only_for_jvm_audit_draft(self):
        if not shutil.which("jq"):
            self.skipTest("jq is necessary for release metadata validation")
        version = "0.3.42-RC2"
        self.write_sources(version)
        native = self.invoke(version=version, mode="aot")
        self.assertNotEqual(native.returncode, 0)
        self.assertIn("expected frozen release version", native.stderr)
        self.assertFalse((self.mock / "tag").exists())
        jvm = self.invoke(version=version)
        self.assertEqual(jvm.returncode, 0, jvm.stderr)
        self.assertEqual((self.mock / "draft").read_text(), f"candidate-audit-jvm-{version}-{SHA}")

    def test_existing_tag_cannot_be_overwritten(self):
        (self.mock / "tag").write_text(SHA)
        result = self.invoke()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("already exists", result.stderr)
        self.assertFalse((self.mock / "draft").exists())

    def test_invalid_local_checksum_cannot_create_tag(self):
        for filename in ("clever-third-party-inventory.json",
                         "clever-packaged-jvm-contents.json",
                         "clever-shade-overlaps.json"):
            with self.subTest(filename=filename):
                file = self.audit / filename
                original = file.read_bytes()
                file.write_bytes(b"tampered\n")
                result = self.invoke()
                self.assertNotEqual(result.returncode, 0)
                self.assertFalse((self.mock / "tag").exists())
                file.write_bytes(original)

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
                self.assertFalse((self.mock / "tag").exists())
        manifest.write_bytes(original)

    def test_cross_report_inconsistency_blocks_creation_even_with_valid_checksums(self):
        if not shutil.which("jq"):
            self.skipTest("jq is required for report cross-checks")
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
                self.assertFalse((self.mock / "tag").exists())
                path.write_bytes(original)
                self.refresh_checksums()

    def test_fails_closed_on_download_tampering_and_non_draft(self):
        if not shutil.which("jq"):
            self.skipTest("jq is necessary for release metadata validation")
        for failure in ("GH_MOCK_TAMPER_DOWNLOAD", "GH_MOCK_NOT_DRAFT",
                        "GH_MOCK_EXTRA_ASSET"):
            with self.subTest(failure=failure):
                root = self.mock
                for artifact in ("tag", "draft"):
                    (root / artifact).unlink(missing_ok=True)
                shutil.rmtree(root / "uploads", ignore_errors=True)
                shutil.rmtree(self.audit / "third-party-audit-downloaded",
                              ignore_errors=True)
                result = self.invoke(extra={failure: "1"})
                self.assertNotEqual(result.returncode, 0)
                self.assertFalse(self.summary.exists())


if __name__ == "__main__":
    unittest.main()

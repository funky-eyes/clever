"""Fail-closed, six-asset dual-distribution Native RC draft evidence tests."""
import hashlib
from pathlib import Path
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
from verify_native_draft_release import NativeDraftError, verify_native_draft

VERSION = "0.3.41"
SHA = "a" * 40
TAG = f"candidate-aot-{VERSION}-{SHA}"


class NativeDraftReleaseTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.names = [
            f"clever-core-{VERSION}.jar",
            f"clever-{VERSION}-linux-amd64.tar.gz",
            "release-candidate.txt",
            "release-checksums.sha256",
            f"clever-{VERSION}-jvm-linux-amd64.tar.gz",
            f"clever-{VERSION}-aot-linux-amd64.tar.gz",
        ]
        for name in self.names:
            (self.root / name).write_bytes(name.encode())
        self.release = {"tag_name": TAG, "draft": True, "prerelease": True,
                        "assets": [self.asset(name) for name in self.names]}
        self.ref = {"ref": f"refs/tags/{TAG}", "object": {"type": "commit", "sha": SHA}}

    def asset(self, name):
        data = (self.root / name).read_bytes()
        return {"name": name, "state": "uploaded", "size": len(data),
                "digest": "sha256:" + hashlib.sha256(data).hexdigest()}

    def check(self):
        verify_native_draft(self.release, self.ref, self.root, version=VERSION, sha=SHA)

    def test_accepts_all_six_exact_sha_assets(self):
        self.check()

    def test_rejects_wrong_tag_and_publication(self):
        self.ref["object"]["sha"] = "b" * 40
        with self.assertRaisesRegex(NativeDraftError, "exact Git commit"):
            self.check()
        self.ref["object"]["sha"] = SHA
        self.release["draft"] = False
        with self.assertRaisesRegex(NativeDraftError, "unpublished"):
            self.check()

    def test_rejects_duplicate_missing_and_corrupt_assets(self):
        self.release["assets"].append(self.release["assets"][0].copy())
        with self.assertRaises(NativeDraftError):
            self.check()
        self.release["assets"].pop()
        target = self.root / self.names[0]
        original = target.read_bytes()
        target.write_bytes(b"X" + original[1:])  # same length; test digest, not size
        with self.assertRaisesRegex(NativeDraftError, "SHA-256"):
            self.check()
        (self.root / self.names[2]).unlink()
        with self.assertRaises(NativeDraftError):
            self.check()

    def test_rejects_unexpected_file_and_wrong_platform_archive(self):
        extra = self.root / "clever-0.3.41-aot-linux-arm64.tar.gz"
        extra.write_bytes(b"unsupported")
        with self.assertRaises(NativeDraftError):
            self.check()


if __name__ == "__main__":
    unittest.main()

"""Isolated RC release asset integrity / draft-only acceptance tests."""
import hashlib
from pathlib import Path
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
from verify_jvm_draft_release import DraftReleaseError, verify_draft_release

SHA = "a" * 40
VERSION = "0.3.41"
TAG = f"candidate-jvm-{VERSION}-{SHA}"


class DraftReleaseAcceptanceTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.root.joinpath(f"clever-core-{VERSION}.jar").write_bytes(b"candidate-jar")
        self.root.joinpath("jvm-candidate.txt").write_bytes(b"sha=" + SHA.encode())
        self.root.joinpath("jvm-checksums.sha256").write_bytes(b"placeholder-checksum")
        self.ref = {"ref": f"refs/tags/{TAG}",
                    "object": {"type": "commit", "sha": SHA}}
        self.release = {
            "tag_name": TAG, "draft": True, "prerelease": True,
            "assets": [{"name": f.name, "state": "uploaded", "size": f.stat().st_size,
                        "digest": "sha256:" + hashlib.sha256(f.read_bytes()).hexdigest()}
                       for f in sorted(self.root.iterdir())],
        }

    def verify(self):
        verify_draft_release(self.release, self.ref, self.root,
                             sha=SHA, version=VERSION)

    def test_exact_unpublished_release_is_accepted(self):
        self.verify()

    def test_distribution_asset_is_mandatory_when_requested(self):
        with self.assertRaises(DraftReleaseError):
            verify_draft_release(self.release, self.ref, self.root,
                                 sha=SHA, version=VERSION, expect_distribution=True)
        name = f"clever-{VERSION}-jvm-linux-amd64.tar.gz"
        target = self.root / name
        target.write_bytes(b"candidate-distribution")
        self.release["assets"].append({
            "name": name, "state": "uploaded", "size": target.stat().st_size,
            "digest": "sha256:" + hashlib.sha256(target.read_bytes()).hexdigest(),
        })
        verify_draft_release(self.release, self.ref, self.root,
                             sha=SHA, version=VERSION, expect_distribution=True)

    def test_qualified_draft_reuses_exact_portable_archive(self):
        version = "0.3.42-RC2"
        tag = f"candidate-jvm-{version}-{SHA}"
        old_jar_name = f"clever-core-{VERSION}.jar"
        new_jar_name = f"clever-core-{version}.jar"
        (self.root / old_jar_name).rename(self.root / new_jar_name)
        for asset in self.release["assets"]:
            if asset["name"] == old_jar_name:
                asset["name"] = new_jar_name
        target = self.root / f"clever-{version}-jvm.tar.gz"
        target.write_bytes(b"candidate-portable-distribution")
        self.release["assets"].append({
            "name": target.name, "state": "uploaded", "size": target.stat().st_size,
            "digest": "sha256:" + hashlib.sha256(target.read_bytes()).hexdigest(),
        })
        self.release["tag_name"] = tag
        self.ref["ref"] = f"refs/tags/{tag}"
        identity = dict(sha=SHA, version=version, expect_distribution=True)
        verify_draft_release(self.release, self.ref, self.root, **identity,
                             distribution_platform="portable")
        with self.assertRaisesRegex(DraftReleaseError, "asset set"):
            verify_draft_release(self.release, self.ref, self.root, **identity)

    def test_publication_or_wrong_ref_is_rejected(self):
        for name, value in (("draft", False), ("prerelease", False),
                            ("tag_name", "v0.3.41")):
            original = self.release[name]
            self.release[name] = value
            with self.subTest(name=name), self.assertRaises(DraftReleaseError):
                self.verify()
            self.release[name] = original
        self.ref["object"]["sha"] = "b" * 40
        with self.assertRaisesRegex(DraftReleaseError, "canonical commit"):
            self.verify()

    def test_asset_set_duplicate_and_state_fail_closed(self):
        self.release["assets"].append(self.release["assets"][0].copy())
        with self.assertRaises(DraftReleaseError):
            self.verify()
        self.release["assets"].pop()
        self.release["assets"][0]["state"] = "starter"
        with self.assertRaises(DraftReleaseError):
            self.verify()

    def test_corrupt_bytes_and_bad_digest_fail_closed(self):
        jar = self.root / f"clever-core-{VERSION}.jar"
        jar.write_bytes(b"candidate-jAr")
        with self.assertRaisesRegex(DraftReleaseError, "SHA-256 mismatch"):
            self.verify()

    def test_symlink_and_unexpected_file_fail_closed(self):
        (self.root / "extra.txt").write_text("not an RC file")
        with self.assertRaises(DraftReleaseError):
            self.verify()


if __name__ == "__main__":
    unittest.main()

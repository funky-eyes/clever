"""Offline release POM and exact commit/ref identity regressions."""
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
from verify_jvm_rc_identity import IdentityError, resolve_pushed_tag_commit, verify_identity

SHA = "a" * 40
VERSION = "0.3.41"
NETTY = "4.2.21.Final"


class JvmRcIdentityTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.write_parent()
        for module in ("dependencies", "console", "core", "benchmark", "examples/mcp-benchmark-server"):
            self.write_child(module)

    def write_parent(self, version=VERSION, netty=NETTY):
        (self.root / "pom.xml").write_text(
            '<project xmlns="http://maven.apache.org/POM/4.0.0">'
            '<modelVersion>4.0.0</modelVersion><groupId>icu.funkye.clever</groupId>'
            '<artifactId>clever-parent</artifactId><version>${revision}</version>'
            '<packaging>pom</packaging><modules><module>dependencies</module>'
            '<module>console</module><module>core</module><module>benchmark</module>'
            '<module>examples/mcp-benchmark-server</module></modules>'
            f'<properties><revision>{version}</revision><netty.version>{netty}</netty.version>'
            '</properties></project>')

    def write_child(self, module, version="${revision}"):
        path = self.root / module
        path.mkdir(parents=True, exist_ok=True)
        artifact_id = "mcp-benchmark-server" if module == "examples/mcp-benchmark-server" else f"clever-{module}"
        (path / "pom.xml").write_text(
            '<project xmlns="http://maven.apache.org/POM/4.0.0"><parent>'
            '<groupId>icu.funkye.clever</groupId><artifactId>clever-parent</artifactId>'
            f'<version>{version}</version></parent>'
            f'<artifactId>{artifact_id}</artifactId></project>')

    def check(self, **kw):
        settings = dict(sha=SHA, event="push", ref_type="branch",
                        ref_name=f"jvm-rc-{VERSION}-{SHA}")
        settings.update(kw)
        return verify_identity(self.root, **settings)

    def test_accepts_exact_frozen_candidate_branch_or_tag(self):
        self.assertEqual({"sha": SHA, "version": VERSION, "netty_version": NETTY}, self.check())
        self.check(ref_type="tag")

    def test_accepts_exact_manual_candidate(self):
        self.check(event="workflow_dispatch", requested_sha=SHA, requested_version=VERSION,
                   ref_type="", ref_name="")

    def test_qualified_jvm_candidate_requires_its_exact_pushed_version_tag(self):
        version = "0.3.42-RC2"
        self.write_parent(version=version)
        tag_push = dict(ref_name=version, ref_type="tag", push_commit=SHA)
        self.assertEqual({"sha": SHA, "version": version, "netty_version": NETTY},
                         self.check(**tag_push))
        for invalid in (
            dict(push_commit=""), dict(push_commit="b" * 40), dict(ref_type="branch"),
            dict(ref_name="0.3.42-RC1"), dict(ref_name=f"jvm-rc-{version}-{SHA}"),
            dict(candidate_kind="native"),
            dict(event="workflow_dispatch", requested_sha=SHA, requested_version=version),
        ):
            with self.subTest(invalid=invalid), self.assertRaises(IdentityError):
                self.check(**(tag_push | invalid))

    def test_rejects_noncanonical_version_tags(self):
        for version in ("0.3.42-rc2", "0.3.42-RC0", "0.3.42-RC02", "0.3.42-SNAPSHOT"):
            self.write_parent(version=version)
            with self.subTest(version=version), self.assertRaises(IdentityError):
                self.check(ref_name=version, ref_type="tag", push_commit=SHA)

    def test_peels_annotated_push_tag_and_refuses_a_moved_tag(self):
        def git(*args):
            return subprocess.check_output(
                ["git", "-c", "user.name=Release Tests", "-c", "user.email=rc@example.test",
                 "-c", "commit.gpgSign=false", "-c", "tag.gpgSign=false", *args],
                cwd=self.root, text=True, stderr=subprocess.PIPE,
            ).strip()

        version = "0.3.42-RC2"
        git("init", "--quiet")
        git("commit", "--allow-empty", "--message", "candidate")
        commit = git("rev-parse", "HEAD")
        git("tag", "--annotate", version, "--message", "release")
        tag_object = git("rev-parse", f"refs/tags/{version}")
        self.assertNotEqual(commit, tag_object)
        self.assertEqual(commit, resolve_pushed_tag_commit(self.root, version, tag_object))
        self.assertEqual(commit, resolve_pushed_tag_commit(self.root, version, commit))
        git("commit", "--allow-empty", "--message", "changed candidate")
        git("tag", "--force", "--annotate", version, "--message", "moved release")
        for old_sha in (commit, tag_object):
            with self.subTest(old_sha=old_sha), self.assertRaisesRegex(IdentityError, "event SHA"):
                resolve_pushed_tag_commit(self.root, version, old_sha)

    def test_native_candidate_requires_exact_tag_and_frozen_version(self):
        self.assertEqual(VERSION, self.check(candidate_kind="native", ref_type="tag",
                                             ref_name=f"rc-{VERSION}-{SHA}")["version"])
        for kw in (
            dict(candidate_kind="native", ref_type="branch",
                 ref_name=f"rc-{VERSION}-{SHA}"),
            dict(candidate_kind="native", ref_type="tag",
                 ref_name=f"jvm-rc-{VERSION}-{SHA}"),
            dict(candidate_kind="native", ref_type="tag",
                 ref_name=f"rc-{VERSION}-" + "b" * 40),
            dict(candidate_kind="unknown"),
        ):
            with self.subTest(kw=kw), self.assertRaises(IdentityError):
                self.check(**kw)
        self.check(candidate_kind="native", event="workflow_dispatch",
                   requested_sha=SHA, requested_version=VERSION)

    def test_rejects_wrong_ref_sha_event_and_manual_request(self):
        invalid = (
            dict(ref_name=f"jvm-rc-{VERSION}-" + "b" * 40),
            dict(ref_name=f"jvm-rc-0.3.40-{SHA}"),
            dict(ref_type="pull_request"), dict(sha="not-a-sha"),
            dict(event="pull_request"),
            dict(event="workflow_dispatch", requested_sha="b" * 40,
                 requested_version=VERSION),
            dict(event="workflow_dispatch", requested_sha=SHA,
                 requested_version="0.3.40"),
        )
        for kw in invalid:
            with self.subTest(kw=kw), self.assertRaises(IdentityError):
                self.check(**kw)

    def test_rejects_stale_module_versions_and_missing_modules(self):
        self.write_child("core", version="0.3.40")
        with self.assertRaisesRegex(IdentityError, "core: version"):
            self.check()
        (self.root / "core/pom.xml").unlink()
        with self.assertRaisesRegex(IdentityError, "unreadable release POM"):
            self.check()

    def test_rejects_snapshot_and_unpinned_netty(self):
        self.write_parent(version="0.3.41-SNAPSHOT")
        with self.assertRaises(IdentityError):
            self.check()
        self.write_parent(netty="4.1.0.Final")
        with self.assertRaisesRegex(IdentityError, "pinned Netty"):
            self.check()

    def test_no_maven_help_plugin_or_native_build_in_identity_gate(self):
        workflow = (ROOT / ".github/workflows/jvm-release-candidate.yml").read_text()
        self.assertIn("python3 scripts/verify_jvm_rc_identity.py", workflow)
        self.assertNotIn("help:evaluate", workflow)
        self.assertNotIn("build-native.sh", workflow)


if __name__ == "__main__":
    unittest.main()

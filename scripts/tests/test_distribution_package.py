"""Deterministic dual-runtime Seata-style distribution and launcher regressions."""

from pathlib import Path
import hashlib
import os
import re
import struct
import subprocess
import sys
import tarfile
import tempfile
import time
import unittest
from unittest.mock import patch
import zipfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "distribution"))
from package import LINUX_AMD64_TRANSPORTS, DistributionError, archive_name, build, verify

SHA = "a" * 40
TREE = "b" * 40
VERSION = "0.3.41"
JVM_DEFAULT_OPTIONS = ["-XX:+UseG1GC", "-XX:+UseCompactObjectHeaders", "-XX:InitialRAMPercentage=70", "-XX:MaxRAMPercentage=70",
                       "-XX:MinRAMPercentage=70", "-Xss512k"]


PORTABLE_LIBRARIES = LINUX_AMD64_TRANSPORTS | {
    *(name.replace("x86_64", "aarch_64") for name in LINUX_AMD64_TRANSPORTS),
    "META-INF/native/libnetty_quiche42_osx_x86_64.jnilib",
    "META-INF/native/libnetty_quiche42_osx_aarch_64.jnilib",
    "META-INF/native/netty_quiche42_windows_x86_64.dll",
}


def fake_jar(path: Path, libraries=PORTABLE_LIBRARIES) -> None:
    with zipfile.ZipFile(path, "w") as jar:
        for name in sorted(libraries):
            jar.writestr(name, b"fixture library")
        jar.writestr("META-INF/MANIFEST.MF",
                     "Manifest-Version: 1.0\n"
                     "Main-Class: icu.funkye.clever.CleverApplication\n\n")
        jar.writestr("icu/funkye/clever/CleverApplication.class",
                     b"\xca\xfe\xba\xbe\x00\x00" + struct.pack(">H", 69) + b"\x00\x01")


def fake_native(path: Path) -> None:
    # Minimal ELF64 x86-64 with one file-backed executable PT_LOAD segment.
    image = bytearray(256)
    image[:7] = b"\x7fELF\x02\x01\x01"
    struct.pack_into("<H", image, 16, 2)
    struct.pack_into("<H", image, 18, 62)
    struct.pack_into("<I", image, 20, 1)
    struct.pack_into("<Q", image, 24, 0x400080)
    struct.pack_into("<Q", image, 32, 64)
    struct.pack_into("<H", image, 52, 64)
    struct.pack_into("<H", image, 54, 56)
    struct.pack_into("<H", image, 56, 1)
    struct.pack_into("<IIQQQQQQ", image, 64,
                     1, 5, 0, 0x400000, 0, 256, 256, 0x1000)
    path.write_bytes(image)


class DualDistributionTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name).resolve()
        old_log_home = os.environ.get("CLEVER_LOG_HOME")
        os.environ["CLEVER_LOG_HOME"] = str(self.root / "application logs")
        def restore_log_home():
            if old_log_home is None:
                os.environ.pop("CLEVER_LOG_HOME", None)
            else:
                os.environ["CLEVER_LOG_HOME"] = old_log_home
        self.addCleanup(restore_log_home)
        self.jvm_file = self.root / "candidate.jar"
        self.aot_file = self.root / "candidate-native"
        fake_jar(self.jvm_file)
        fake_native(self.aot_file)

    def package(self, runtime: str, target: str = "packages"):
        payload = self.jvm_file if runtime == "jvm" else self.aot_file
        return build(self.root / target, payload, runtime=runtime,
                     platform="portable" if runtime == "jvm" else "linux-amd64",
                     version=VERSION, sha=SHA, tree=TREE)

    def verify_archive(self, runtime: str, archive: Path) -> None:
        payload = self.jvm_file if runtime == "jvm" else self.aot_file
        verify(archive, payload, runtime=runtime,
               platform="portable" if runtime == "jvm" else "linux-amd64",
               version=VERSION, sha=SHA, tree=TREE)

    def test_operator_guides_link_to_current_compatibility_scope(self):
        for language in ("en-US", "zh-CN", "ja-JP", "ko-KR", "zh-TW"):
            with self.subTest(language=language):
                guide = ROOT / "docs/guide" / language / "README.md"
                text = guide.read_text(encoding="utf-8")
                self.assertTrue("](../../COMPATIBILITY.md)" in text, str(guide))
                self.assertNotIn("../../CONTEXTFORGE_V", text)

    def test_jvm_download_guides_match_the_candidate_manifest(self):
        pages = [*ROOT.glob("README*.md"), *(ROOT / "docs/guide").glob("*/README.md"),
                 ROOT / "distribution/README.md", ROOT / "docs/jvm-ga.md", ROOT / "docs/releases/0.4.0.md"]
        for page in pages:
            with self.subTest(page=page.relative_to(ROOT)):
                text = page.read_text(encoding="utf-8")
                for name in ("clever-0.4.0-jvm.tar.gz", "clever-core-0.4.0.jar",
                             "jvm-candidate.txt", "jvm-checksums.sha256"):
                    self.assertIn(name, text, str(page))
                self.assertNotIn("jvm-build-provenance.json", text, str(page))

    def test_missing_or_redirected_screenshots_block_packaging(self):
        for kind in ("missing", "symlink", "symlink-directory"):
            with self.subTest(kind=kind):
                checkout = self.root / kind
                image = checkout / "docs/guide/images/start-en.png"
                image.parent.mkdir(parents=True)
                if kind == "symlink":
                    image.symlink_to(ROOT / "docs/guide/images/start-en.png")
                if kind == "symlink-directory":
                    image.parent.rmdir()
                    image.parent.symlink_to(ROOT / "docs/guide/images", target_is_directory=True)
                for item in ("distribution", "LICENSES"):
                    (checkout / item).symlink_to(ROOT / item, target_is_directory=True)
                with patch("package.ROOT", checkout), patch("package.GUIDE_FILES", ("docs/guide/images/start-en.png",)):
                    with self.assertRaisesRegex(DistributionError, "missing or unsafe multilingual guide"):
                        self.package("jvm", kind + "-out")

    def test_illustrated_guides_are_complete_offline(self):
        archive = self.package("jvm")
        prefix = archive.name.removesuffix(".tar.gz") + "/"
        with tarfile.open(archive, "r:gz") as tar:
            members = {m.name.removeprefix(prefix) for m in tar if m.isfile()}
            self.assertIn("docs/guide/en-US/console.md", members)
            self.assertIn("docs/releases/0.4.0.md", members)
            for language in ("en-US", "zh-CN", "ja-JP", "ko-KR", "zh-TW"):
                base = f"docs/guide/{language}/"
                self.assertIn(b"](console.md)", tar.extractfile(prefix + base + "README.md").read())
                guide = tar.extractfile(prefix + base + "console.md").read().decode("utf-8")
                images = re.findall(r"!\[.*?\]\(\.\./images/([\w-]+\.png)\)", guide)
                english = language in ("en-US", "ja-JP", "ko-KR")
                expected = {
                    Path(path).name for path in members
                    if path.startswith("docs/guide/images/") and path.endswith("-en.png") == english
                }
                self.assertIn("start-en.png" if english else "start.png", expected)
                self.assertCountEqual(images, expected, language)
                for name in images:
                    path = "docs/guide/images/" + name
                    self.assertIn(path, members)
                    self.assertEqual(tar.extractfile(prefix + path).read(), (ROOT / path).read_bytes())

    def test_jvm_and_aot_are_distinct_reproducible_archives(self):
        for runtime in ("jvm", "aot"):
            with self.subTest(runtime=runtime):
                one = self.package(runtime, "first")
                two = self.package(runtime, "second")
                self.assertEqual(hashlib.sha256(one.read_bytes()).digest(),
                                 hashlib.sha256(two.read_bytes()).digest())
                self.verify_archive(runtime, one)
                platform = "portable" if runtime == "jvm" else "linux-amd64"
                self.assertEqual(archive_name(VERSION, runtime, platform), one.name)
                target = "jvm" if runtime == "jvm" else "aot-linux-amd64"
                self.assertEqual(f"clever-{VERSION}-{target}.tar.gz", one.name)
                with tarfile.open(one, "r:gz") as tar:
                    names = {m.name.removeprefix(one.name.removesuffix(".tar.gz") + "/")
                             for m in tar.getmembers()}
                    self.assertIn("bin/clever", names)
                    prefix = one.name.removesuffix(".tar.gz") + "/"
                    self.assertEqual(0o755, tar.getmember(prefix + "bin/clever").mode)
                    self.assertIn(f"platform={platform}\n".encode(),
                                  tar.extractfile(prefix + "meta/manifest.properties").read())
                    for script in ("bin/clever.cmd", "bin/clever.ps1"):
                        self.assertEqual(runtime == "jvm", script in names)
                        if runtime == "jvm":
                            self.assertEqual((ROOT / "distribution" / script).read_bytes(),
                                             tar.extractfile(prefix + script).read())
                    self.assertIn("conf/clever.env.example", names)
                    self.assertIn("conf/clever.properties.example", names)
                    self.assertNotIn("conf/clever.properties", names)
                    example_name = one.name.removesuffix(".tar.gz") + "/conf/clever.properties.example"
                    self.assertEqual(
                        tar.extractfile(example_name).read(),
                        (ROOT / "core/src/main/resources/clever-defaults.properties").read_bytes(),
                    )
                    self.assertIn("meta/runtime", names)
                    self.assertIn("libs", names)
                    self.assertFalse(any(name.startswith("libs/") for name in names),
                                     "Immutable release must never contain operator JDBC drivers")
                    self.assertIn("data", names)
                    self.assertIn("docs/guide/README.md", names)
                    for language in ("en-US", "zh-CN", "ja-JP", "ko-KR", "zh-TW"):
                        self.assertIn(f"docs/guide/{language}/README.md", names)
                    self.assertIn("docs/COMPATIBILITY.md", names)
                    self.assertFalse(any(name.startswith("docs/CONTEXTFORGE_V") for name in names))
                    self.assertIn("distribution/README.md", names)
                    for license_name in ("LICENSE", "NOTICE",
                                         "LICENSES/Apache-2.0.txt",
                                         "LICENSES/Anti-996-1.0.txt",
                                         "LICENSES/third-party/postgresql-42.7.13.txt",
                                         "LICENSES/third-party/checker-qual-3.55.1.txt",
                                         "LICENSES/third-party/slf4j-api-2.0.17.txt",
                                         "LICENSES/third-party/fastdoubleparser-2.0.1-LICENSE.txt",
                                         "LICENSES/third-party/reactive-streams-1.0.4-LICENSE.txt",
                                         "LICENSES/third-party/re2j-1.9-LICENSE.txt",
                                         "LICENSES/third-party/jspecify-1.0.1-LICENSE.txt",
                                         "LICENSES/third-party/grpc-java-1.83.1-NOTICE.txt",
                                         "LICENSES/third-party/netty-4.2.22.Final-NOTICE.txt",
                                         "LICENSES/third-party/netty-4.2.22.Final-quiche-LICENSE.txt",
                                         "LICENSES/third-party/netty-4.2.22.Final-quic-rust.txt",
                                         "LICENSES/third-party/joni-2.2.6-LICENSE.txt",
                                         "LICENSES/third-party/jcodings-1.0.63-LICENSE.txt",
                                         "LICENSES/third-party/animal-sniffer-annotations-1.27-LICENSE.txt",
                                         "LICENSES/third-party/protobuf-java-3.25.9-LICENSE.txt",
                                         "LICENSES/third-party/h2-2.4.240-LICENSE.txt",
                                         "LICENSES/third-party/logback-1.5.18-LICENSE.txt",
                                         "LICENSES/third-party/lgpl-2.1.txt",
                                         "LICENSES/third-party/rolldown-1.2.13-LICENSE.txt",
                                         "LICENSES/third-party/rolldown-1.2.13-THIRD-PARTY-LICENSE.txt",
                                         "LICENSES/third-party/vite-8.2.2-LICENSE.txt",
                                         "LICENSES/third-party/rolldown-1.2.13-es-module-shims-LICENSE.txt",
                                         "LICENSES/third-party/animal-sniffer-annotations-1.27-IgnoreJRERequirement.txt",
                                         "LICENSES/third-party/jackson-jq-2.0.0-alpha1-COPYING.txt",
                                         "LICENSES/third-party/netty-4.2.22.Final-Utf8Validator.txt",
                                         "LICENSES/third-party/netty-4.2.22.Final-io_uring.txt",
                                         "LICENSES/third-party/netty-4.2.22.Final-logging.txt",
                                         "LICENSES/third-party/h2-2.4.240-CompressLZF.txt",
                                         "LICENSES/third-party/h2-2.4.240-JdbcConnectionPool.txt",
                                         "LICENSES/third-party/rc-async-validator-6.0.0-url-regex-LICENSE.txt",
                                         "LICENSES/third-party/rc-async-validator-6.0.0-ip-regex-LICENSE.txt",
                                         "LICENSES/third-party/rc-input-1.3.1-react-textarea-autosize-LICENSE.txt",
                                         "LICENSES/third-party/rc-util-1.14.1-mui-LICENSE.txt",
                                         "LICENSES/third-party/emotion-hash-0.8.0-murmurhash-js-LICENSE.txt",
                                         "LICENSES/third-party/netty-4.2.22.Final-boringssl-LICENSE.txt"):
                        self.assertIn(license_name, names)
                        member_name = (one.name.removesuffix(".tar.gz")
                                       + "/" + license_name)
                        with tar.extractfile(member_name) as member:
                            self.assertEqual(member.read(),
                                             (ROOT / license_name).read_bytes())
                    if runtime == "jvm":
                        self.assertIn("lib/clever-core.jar", names)
                        self.assertNotIn("bin/clever-server", names)
                    else:
                        self.assertIn("bin/clever-server", names)
                        self.assertNotIn("lib/clever-core.jar", names)

    def test_candidate_mismatch_and_corruption_are_rejected(self):
        archive = self.package("jvm")
        with self.assertRaises(DistributionError):
            verify(archive, self.jvm_file, runtime="jvm", platform="portable",
                   version=VERSION, sha="c" * 40, tree=TREE)
        with self.assertRaises(DistributionError):
            verify(archive, self.jvm_file, runtime="aot", platform="linux-amd64",
                   version=VERSION, sha=SHA, tree=TREE)
        content = archive.read_bytes()
        archive.write_bytes(content[:15])
        with self.assertRaises(DistributionError):
            self.verify_archive("jvm", archive)

    def test_portable_cli_and_verifier_reject_legacy_name_and_partial_jars(self):
        cmd = [sys.executable, str(ROOT / "distribution/package.py"), "build", "--runtime", "jvm",
               "--version", VERSION, "--sha", SHA, "--tree", TREE, "--payload", str(self.jvm_file),
               "--out-dir", str(self.root)]
        subprocess.run(cmd, check=True, capture_output=True)
        archive = self.root / f"clever-{VERSION}-jvm.tar.gz"
        self.assertTrue(archive.is_file())
        self.verify_archive("jvm", archive)
        legacy = archive.rename(self.root / f"clever-{VERSION}-jvm-linux-amd64.tar.gz")
        with self.assertRaisesRegex(DistributionError, "filename"):
            self.verify_archive("jvm", legacy)
        for missing in PORTABLE_LIBRARIES:
            fake_jar(self.jvm_file, PORTABLE_LIBRARIES - {missing})
            with self.subTest(missing=missing), self.assertRaisesRegex(DistributionError, re.escape(missing)):
                self.package("jvm")
        for runtime, platform in (("jvm", "linux-amd64"), ("aot", "portable"), ("aot", "bad")):
            with self.subTest(platform=platform), self.assertRaisesRegex(DistributionError, "supported"):
                build(self.root, self.jvm_file, runtime=runtime, platform=platform,
                      version=VERSION, sha=SHA, tree=TREE)

    def test_aot_target_must_match_executable(self):
        linux = bytearray(self.aot_file.read_bytes())
        struct.pack_into("<H", linux, 18, 183)  # EM_AARCH64
        mac = bytearray(256)
        struct.pack_into("<8I", mac, 0, 0xfeedfacf, 0x0100000c, 0, 2, 3, 120, 0, 0)
        struct.pack_into("<II16sQQQQIIII", mac, 32, 0x19, 72, b"__TEXT", 0x1000, 256, 0, 256, 5, 5, 0, 0)
        struct.pack_into("<IIQQ", mac, 104, 0x80000028, 24, 160, 0)  # LC_MAIN
        struct.pack_into("<6I", mac, 128, 0x32, 24, 1, 0, 0, 0)  # LC_BUILD_VERSION macOS
        for platform, payload in (("linux-arm64", linux), ("darwin-arm64", mac)):
            with self.subTest(platform=platform):
                self.aot_file.write_bytes(payload)
                args = dict(runtime="aot", platform=platform, version=VERSION, sha=SHA, tree=TREE)
                archive = build(self.root, self.aot_file, **args)
                self.assertEqual(f"clever-{VERSION}-aot-{platform}.tar.gz", archive.name)
                verify(archive, self.aot_file, **args)
                with self.assertRaisesRegex(DistributionError, "payload"):
                    self.package("aot")
        for offset, value in ((0, 0), (4, 0x01000007), (12, 6), (20, 300), (36, 0),
                              (80, 1024), (92, 1), (112, 300), (136, 2)):
            invalid = mac.copy()
            struct.pack_into("<I", invalid, offset, value)
            self.aot_file.write_bytes(invalid)
            with self.subTest(offset=offset), self.assertRaisesRegex(DistributionError, "payload"):
                build(self.root / "bad", self.aot_file, **args)

    def test_invalid_payload_and_platform_are_rejected(self):
        self.aot_file.write_bytes(b"not an ELF")
        with self.assertRaises(DistributionError):
            self.package("aot")
        with self.assertRaisesRegex(DistributionError, "supported"):
            build(self.root / "arm", self.jvm_file, runtime="jvm",
                  platform="linux-arm64", version=VERSION, sha=SHA, tree=TREE)
        with self.assertRaisesRegex(DistributionError, "frozen"):
            build(self.root / "snapshot", self.jvm_file, runtime="jvm",
                  platform="portable", version=VERSION + "-SNAPSHOT",
                  sha=SHA, tree=TREE)

    def test_snapshot_jvm_distribution_preserves_version_and_requires_explicit_verification(self):
        version = VERSION + "-SNAPSHOT"
        identity = dict(runtime="jvm", platform="portable", version=version, sha=SHA, tree=TREE)
        archive = build(self.root / "snapshot", self.jvm_file, **identity, snapshot=True)
        self.assertEqual(f"clever-{version}-jvm.tar.gz", archive.name)
        verify(archive, self.jvm_file, **identity, snapshot=True)
        with tarfile.open(archive, "r:gz") as tar:
            with tar.extractfile(archive.name.removesuffix(".tar.gz") + "/meta/manifest.properties") as manifest:
                self.assertIn(f"version={version}\n".encode(), manifest.read())
        with self.assertRaisesRegex(DistributionError, "frozen"):
            verify(archive, self.jvm_file, **identity)
        with self.assertRaisesRegex(DistributionError, "release-grade"):
            verify(archive, self.jvm_file, **identity, snapshot=True, release_grade=True)

    def test_snapshot_mode_rejects_aot_frozen_and_release_grade_builds(self):
        cases = (
            ("aot", VERSION + "-SNAPSHOT", False, "requires a JVM"),
            ("jvm", VERSION, False, "invalid JVM snapshot version"),
            ("jvm", VERSION + "-SNAPSHOT", True, "release-grade"),
        )
        for runtime, version, release_grade, message in cases:
            with self.subTest(runtime=runtime, version=version, release_grade=release_grade):
                with self.assertRaisesRegex(DistributionError, message):
                    build(self.root / "snapshot", self.jvm_file, runtime=runtime,
                          platform="portable" if runtime == "jvm" else "linux-amd64",
                          version=version, sha=SHA, tree=TREE, snapshot=True, release_grade=release_grade)

    def test_rejects_case_variant_executable_jar_manifest(self):
        # Some ZIP consumers handle case-folded names differently. Only one
        # canonical main section is safe for an installable Java distribution.
        with zipfile.ZipFile(self.jvm_file, "a") as jar:
            jar.writestr("META-INF/manifest.mf",
                         "Manifest-Version: 1.0\\n"
                         "Main-Class: icu.funkye.clever.CleverApplication\\n\\n")
        with self.assertRaisesRegex(DistributionError, "not a Clever executable JAR"):
            self.package("jvm", "ambiguous-jvm")

    def test_worktree_jvm_distribution_requires_linux_transports_and_marks_provenance(self):
        identity = dict(runtime="jvm", platform="portable", version=VERSION + "-SNAPSHOT",
                        sha=SHA, tree=TREE)
        output = self.root / "worktree"
        fake_jar(self.jvm_file, ())
        with self.assertRaisesRegex(DistributionError, "required portable JVM transports"):
            build(output, self.jvm_file, worktree=True, **identity)

        fake_jar(self.jvm_file)
        archive = build(output, self.jvm_file, worktree=True, **identity)
        self.assertEqual(f"clever-{VERSION}-SNAPSHOT-jvm-worktree.tar.gz", archive.name)
        verify(archive, self.jvm_file, worktree=True, **identity)
        with tarfile.open(archive, "r:gz") as tar:
            manifest_path = archive.name.removesuffix(".tar.gz") + "/meta/manifest.properties"
            with tar.extractfile(manifest_path) as manifest:
                provenance = dict(line.split("=", 1) for line in manifest.read().decode().splitlines())
        self.assertEqual("worktree", provenance["source"])
        self.assertEqual(SHA, provenance["base_sha"])
        self.assertEqual(TREE, provenance["base_tree"])
        self.assertNotIn("sha", provenance)
        self.assertNotIn("tree", provenance)
        self.assertEqual(hashlib.sha256(self.jvm_file.read_bytes()).hexdigest(),
                         provenance["payload_sha256"])

        identity["version"] = VERSION
        frozen_name = build(output, self.jvm_file, worktree=True, **identity)
        with self.assertRaisesRegex(DistributionError, "filename does not match"):
            verify(frozen_name, self.jvm_file, **identity)

    def test_worktree_aot_distribution_contains_the_native_executable(self):
        identity = dict(runtime="aot", platform="linux-amd64", version=VERSION + "-SNAPSHOT",
                        sha=SHA, tree=TREE, worktree=True)
        archive = build(self.root / "aot-worktree", self.aot_file, **identity)
        verify(archive, self.aot_file, **identity)
        with tarfile.open(archive, "r:gz") as tar:
            root = archive.name.removesuffix(".tar.gz")
            with tar.extractfile(root + "/bin/clever-server") as executable:
                self.assertEqual(self.aot_file.read_bytes(), executable.read())
            self.assertNotIn(root + "/lib/clever-core.jar", tar.getnames())

    def test_refuses_overwrite_or_symlink_payload(self):
        self.package("jvm")
        with self.assertRaisesRegex(DistributionError, "replace"):
            self.package("jvm")
        symlink = self.root / "linked.jar"
        symlink.symlink_to(self.jvm_file)
        with self.assertRaisesRegex(DistributionError, "non-symlink"):
            build(self.root / "sym", symlink, runtime="jvm",
                  platform="portable", version=VERSION, sha=SHA, tree=TREE)

    def test_public_release_requires_explicit_legal_file(self):
        if not (ROOT / "LICENSE").exists():
            with self.assertRaisesRegex(DistributionError, "LICENSE"):
                build(self.root / "legal", self.jvm_file, runtime="jvm",
                      platform="portable", version=VERSION,
                      sha=SHA, tree=TREE, release_grade=True)

    def test_launcher_foreground_jvm_and_aot_use_same_install_root(self):
        base = self.root / "install with spaces"
        for d in ("bin", "lib", "conf", "meta"):
            (base / d).mkdir(parents=True, exist_ok=True)
        launcher = base / "bin/clever"
        launcher.write_bytes((ROOT / "distribution/bin/clever").read_bytes())
        launcher.chmod(0o755)
        (base / "lib/clever-core.jar").write_bytes(self.jvm_file.read_bytes())
        (base / "meta/runtime").write_text("jvm\n")
        fakejava = self.root / "fake java"
        fakejava.write_text(
            '#!/bin/sh\n'
            'if [ "$1" = "-version" ]; then\n'
            '  echo \'openjdk version "25.0.4" 2026-08-18\' >&2\n'
            '  exit 0\n'
            'fi\n'
            'printf "%s\\n" "$PWD" "$@"\n')
        fakejava.chmod(0o755)
        env = dict(os.environ, CLEVER_JAVA=str(fakejava))
        res = subprocess.run([str(launcher), "run", "hello"],
                             env=env, capture_output=True, text=True, timeout=10)
        self.assertEqual(0, res.returncode, res.stderr)
        jvm_target = ["-jar", str(base / "lib/clever-core.jar"), "hello"]
        self.assertEqual([str(base), *JVM_DEFAULT_OPTIONS, *jvm_target],
                         res.stdout.splitlines())
        for xms, xmx, heap_flags in (
            ("", "", JVM_DEFAULT_OPTIONS[2:-1]),
            ("256m", "", ["-Xms256m", "-XX:MaxRAMPercentage=70", "-XX:MinRAMPercentage=70"]),
            ("", "768m", ["-XX:InitialRAMPercentage=70", "-Xmx768m"]),
            ("256m", "768m", ["-Xms256m", "-Xmx768m"]),
        ):
            with self.subTest(xms=xms, xmx=xmx):
                res = subprocess.run([str(launcher), "run", "hello"],
                                     env=dict(env, CLEVER_JVM_XMS=xms, CLEVER_JVM_XMX=xmx),
                                     capture_output=True, text=True, timeout=10)
                self.assertEqual(0, res.returncode, res.stderr)
                self.assertEqual([str(base), "-XX:+UseG1GC", "-XX:+UseCompactObjectHeaders", *heap_flags, "-Xss512k", *jvm_target],
                                 res.stdout.splitlines())
        (base / "meta/runtime").write_text("aot\n")
        fakebin = base / "bin/clever-server"
        fakebin.write_text('#!/bin/sh\nprintf "%s\\n" "$PWD" "$@"\n')
        fakebin.chmod(0o755)
        res = subprocess.run([str(launcher), "run", "hello"],
                             env=env, capture_output=True, text=True, timeout=10)
        self.assertEqual([str(base), "-XX:MaximumHeapSizePercent=75", "-XX:StackSize=512k", "hello"],
                         res.stdout.splitlines())
        self.assertEqual(0, res.returncode, res.stderr)

        env.update(CLEVER_AOT_XMS="256m", CLEVER_AOT_XMX="1g", CLEVER_AOT_STACK_SIZE="1m")
        res = subprocess.run([str(launcher), "run", "hello"], env=env,
                             capture_output=True, text=True, timeout=10)
        self.assertEqual([str(base), "-Xmx1g", "-Xms256m", "-XX:StackSize=1m", "hello"],
                         res.stdout.splitlines())
        self.assertEqual(0, res.returncode, res.stderr)

        env["CLEVER_AOT_XMX"] = "0m"
        rejected = subprocess.run([str(launcher), "run"], env=env,
                                  capture_output=True, text=True, timeout=10)
        self.assertEqual(2, rejected.returncode)
        self.assertIn("CLEVER_AOT_XMX must be a memory size", rejected.stderr)

    def test_launcher_rejects_zero_jvm_memory_sizes(self):
        base = self.root / "zero-memory-install"
        for d in ("bin", "conf", "lib", "meta"):
            (base / d).mkdir(parents=True, exist_ok=True)
        launcher = base / "bin/clever"
        launcher.write_bytes((ROOT / "distribution/bin/clever").read_bytes())
        launcher.chmod(0o755)
        (base / "lib/clever-core.jar").write_bytes(self.jvm_file.read_bytes())
        (base / "meta/runtime").write_text("jvm\n")
        fakejava = self.root / "zero-memory-java"
        fakejava.write_text('#!/bin/sh\nif [ "$1" = "-version" ]; then echo \'openjdk version "25.0.4"\' >&2; exit 0; fi\necho launched\n')
        fakejava.chmod(0o755)
        env = dict(os.environ, CLEVER_JAVA=str(fakejava), CLEVER_JVM_XMS="000m")
        rejected = subprocess.run([str(launcher), "run"], env=env,
                                  capture_output=True, text=True, timeout=10)
        self.assertEqual(2, rejected.returncode)
        self.assertIn("CLEVER_JVM_XMS must be a memory size", rejected.stderr)

    def test_launcher_selects_file_logging_and_rejects_invalid_directory(self):
        base = self.root / "logging-install"
        for folder in ("bin", "conf", "meta"):
            (base / folder).mkdir(parents=True)
        launcher = base / "bin/clever"
        launcher.write_bytes((ROOT / "distribution/bin/clever").read_bytes())
        launcher.chmod(0o755)
        (base / "meta/runtime").write_text("aot\n")
        binary = base / "bin/clever-server"
        binary.write_text('#!/bin/sh\nprintf "%s\\n" "$CLEVER_LOG_CONFIGURATION"\n')
        binary.chmod(0o755)
        result = subprocess.run([str(launcher), "run"], capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.strip(), "logback-file.xml")
        self.assertTrue((self.root / "application logs/clever.log").is_file())
        self.assertTrue((self.root / "application logs/access.log").is_file())
        invalid = self.root / "not-a-directory"
        invalid.write_text("x")
        env = dict(os.environ, CLEVER_LOG_HOME=str(invalid))
        result = subprocess.run([str(launcher), "run"], env=env, capture_output=True, text=True, timeout=10)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Clever log directory is not writable", result.stderr)
        self.assertNotIn("logback-file.xml", result.stdout)

    def test_launcher_uses_external_mysql_classpath_without_bundling_driver(self):
        base = self.root / "mysql-install"
        for folder in ("bin", "conf", "lib", "meta"):
            (base / folder).mkdir(parents=True)
        launcher = base / "bin/clever"
        launcher.write_bytes((ROOT / "distribution/bin/clever").read_bytes())
        launcher.chmod(0o755)
        (base / "lib/clever-core.jar").write_bytes(self.jvm_file.read_bytes())
        (base / "meta/runtime").write_text("jvm\n")
        driver = self.root / "external mysql connector.jar"
        driver.write_bytes(b"user-provided external driver")
        fakejava = self.root / "fake-java-mysql"
        fakejava.write_text(
            '#!/bin/sh\n'
            'if [ "$1" = "-version" ]; then\n'
            '  echo \'openjdk version "25.0.4" 2026-08-18\' >&2\n'
            '  exit 0\n'
            'fi\n'
            'printf "%s\\n" "$@"\n')
        fakejava.chmod(0o755)
        env = {**os.environ, "CLEVER_JAVA": str(fakejava),
               "CLEVER_MYSQL_DRIVER_JAR": str(driver)}
        result = subprocess.run([str(launcher), "run", "hello"], env=env,
                                capture_output=True, text=True, timeout=8)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.splitlines(),
                         [*JVM_DEFAULT_OPTIONS,
                          "-cp", str(base / "lib/clever-core.jar") + ":" + str(driver),
                          "icu.funkye.clever.CleverApplication", "hello"])
        for invalid in ("not-absolute.jar", str(self.root / "missing.jar")):
            env["CLEVER_MYSQL_DRIVER_JAR"] = invalid
            failed = subprocess.run([str(launcher), "run"], env=env,
                                    capture_output=True, text=True, timeout=8)
            self.assertEqual(failed.returncode, 2, failed.stderr)
            self.assertIn("CLEVER_MYSQL_DRIVER_JAR", failed.stderr)
        alias = self.root / "driver-symlink.jar"
        alias.symlink_to(driver)
        env["CLEVER_MYSQL_DRIVER_JAR"] = str(alias)
        failed = subprocess.run([str(launcher), "run"], env=env,
                                capture_output=True, text=True, timeout=8)
        self.assertEqual(failed.returncode, 2, failed.stderr)
        self.assertIn("CLEVER_MYSQL_DRIVER_JAR", failed.stderr)

    def test_launcher_auto_loads_valid_operator_jars_in_libs_without_env(self):
        base = self.root / "external jdbc libs install"
        for folder in ("bin", "conf", "lib", "libs", "meta"):
            (base / folder).mkdir(parents=True)
        launcher = base / "bin/clever"
        launcher.write_bytes((ROOT / "distribution/bin/clever").read_bytes())
        launcher.chmod(0o755)
        (base / "lib/clever-core.jar").write_bytes(self.jvm_file.read_bytes())
        (base / "meta/runtime").write_text("jvm\n")
        fakejava = self.root / "java 25 for libs"
        fakejava.write_text(
            '#!/bin/sh\n'
            'if [ "$1" = "-version" ]; then\n'
            '  echo \'openjdk version "25.0.4" 2026-08-18\' >&2\n'
            '  exit 0\n'
            'fi\n'
            'printf "%s\\n" "$@"\n')
        fakejava.chmod(0o755)
        env = {**os.environ, "CLEVER_JAVA": str(fakejava)}
        env.pop("CLEVER_MYSQL_DRIVER_JAR", None)

        def run():
            return subprocess.run([str(launcher), "run"], env=env, capture_output=True,
                                  text=True, timeout=8)

        # PostgreSQL with no external JAR keeps the regular executable JAR.
        empty = run()
        self.assertEqual(empty.returncode, 0, empty.stderr)
        self.assertEqual(empty.stdout.splitlines(),
                         JVM_DEFAULT_OPTIONS + ["-jar", str(base / "lib/clever-core.jar")])
        driver = base / "libs/mysql-connector-j-9.7.0.jar"
        driver.write_bytes(b"independently-provided driver")
        mysql = run()
        self.assertEqual(mysql.returncode, 0, mysql.stderr)
        self.assertEqual(mysql.stdout.splitlines(), JVM_DEFAULT_OPTIONS + [
            "-cp", str(base / "lib/clever-core.jar") + ":" + str(driver),
            "icu.funkye.clever.CleverApplication"])
        # Generic external JDBC libs work too, without a custom classloader.
        other = base / "libs/other-driver.jar"
        other.write_bytes(b"operator plugin")
        self.assertEqual(run().stdout.splitlines(), JVM_DEFAULT_OPTIONS + [
            "-cp", str(base / "lib/clever-core.jar") + ":" + str(driver) + ":" + str(other),
            "icu.funkye.clever.CleverApplication"])
        driver.unlink()
        (base / "libs/other-driver.jar").unlink()
        symlink = base / "libs/mysql-connector-j-symlink.jar"
        symlink.symlink_to(self.jvm_file)
        failed = run()
        self.assertEqual(failed.returncode, 2, failed.stderr)
        self.assertIn("libs must contain only", failed.stderr)
        symlink.unlink()
        (base / "libs").chmod(0o777)
        failed = run()
        self.assertEqual(failed.returncode, 2, failed.stderr)
        self.assertIn("group/world writable", failed.stderr)
        (base / "libs").chmod(0o755)
        driver.write_bytes(b"independently-provided driver")
        for mode in (0o620, 0o602):
            with self.subTest(driver_mode=oct(mode)):
                driver.chmod(mode)
                failed = run()
                self.assertEqual(failed.returncode, 2, failed.stderr)
                self.assertIn("libs JAR must not be group/world writable", failed.stderr)
        driver.unlink()
        (base / "libs").rmdir()
        (base / "libs").symlink_to(self.root)
        failed = run()
        self.assertEqual(failed.returncode, 2, failed.stderr)
        self.assertIn("libs must be a real", failed.stderr)

    def test_properties_config_keeps_environment_and_defers_profile_defaults(self):
        base = self.root / "properties install"
        for folder in ("bin", "conf", "lib", "libs", "meta"):
            (base / folder).mkdir(parents=True)
        launcher = base / "bin/clever"
        launcher.write_bytes((ROOT / "distribution/bin/clever").read_bytes())
        launcher.chmod(0o755)
        (base / "lib/clever-core.jar").write_bytes(self.jvm_file.read_bytes())
        (base / "meta/runtime").write_text("jvm\n")
        (base / "conf/clever.properties").write_text("clever.db.url=jdbc:mysql://db/test\n")
        fakejava = self.root / "fake-java-properties"
        fakejava.write_text('#!/bin/sh\n'
                            'if [ "$1" = "-version" ]; then echo \'openjdk version "25.0.4"\' >&2; exit 0; fi\n'
                            'printf "%s\\n" "$CLEVER_DISTRIBUTION_PROFILE" "${CLEVER_DB_URL-unset}"\n')
        fakejava.chmod(0o755)
        env = {**os.environ, "CLEVER_JAVA": str(fakejava)}
        for key in ("CLEVER_DB_URL", "CLEVER_CONFIG_FILE", "CLEVER_MYSQL_DRIVER_JAR"):
            env.pop(key, None)
        result = subprocess.run([str(launcher), "run"], env=env, capture_output=True, text=True, timeout=8)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.splitlines(), ["jvm", "unset"])
        env["CLEVER_DB_URL"] = "jdbc:override"
        result = subprocess.run([str(launcher), "run"], env=env, capture_output=True, text=True, timeout=8)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.splitlines(), ["jvm", "jdbc:override"])
        # The standalone filename in the installation root must also defer
        # defaults so its database settings are not shadowed by the launcher.
        env.pop("CLEVER_DB_URL")
        (base / "conf/clever.properties").unlink()
        (base / "clever.properties").write_text("clever.db.url=jdbc:mysql://db/test\n")
        result = subprocess.run([str(launcher), "run"], env=env, capture_output=True, text=True, timeout=8)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.splitlines(), ["jvm", "unset"])

    def test_installed_launcher_defaults_to_postgresql_not_dev_h2(self):
        base = self.root / "postgres default install"
        for folder in ("bin", "conf", "lib", "libs", "meta"):
            (base / folder).mkdir(parents=True)
        launcher = base / "bin/clever"
        launcher.write_bytes((ROOT / "distribution/bin/clever").read_bytes())
        launcher.chmod(0o755)
        (base / "lib/clever-core.jar").write_bytes(self.jvm_file.read_bytes())
        (base / "meta/runtime").write_text("jvm\n")
        fakejava = self.root / "fake-java-pg"
        fakejava.write_text(
            '#!/bin/sh\n'
            'if [ "$1" = "-version" ]; then\n'
            '  echo \'openjdk version "25.0.4" 2026-08-18\' >&2\n'
            '  exit 0\n'
            'fi\n'
            'printf "%s\\n" "$CLEVER_DB_DIALECT" "$CLEVER_DB_URL" "$CLEVER_DB_USER"\n')
        fakejava.chmod(0o755)
        env = {**os.environ, "CLEVER_JAVA": str(fakejava)}
        for key in ("CLEVER_DB_DIALECT", "CLEVER_DB_URL", "CLEVER_DB_USER",
                    "CLEVER_MYSQL_DRIVER_JAR"):
            env.pop(key, None)
        def run():
            return subprocess.run([str(launcher), "run"], env=env, capture_output=True,
                                  text=True, timeout=8)
        default = run()
        self.assertEqual(default.returncode, 0, default.stderr)
        self.assertEqual(default.stdout.splitlines(),
                         ["postgresql", "jdbc:postgresql://127.0.0.1:5432/clever", "clever"])
        # Existing URL-only operator environments still use auto dialect.
        env["CLEVER_DB_URL"] = "jdbc:mysql://127.0.0.1:3306/clever"
        self.assertEqual(run().stdout.splitlines(),
                         ["auto", "jdbc:mysql://127.0.0.1:3306/clever", "clever"])
        env["CLEVER_DB_DIALECT"] = "mysql"
        self.assertEqual(run().stdout.splitlines(),
                         ["mysql", "jdbc:mysql://127.0.0.1:3306/clever", "clever"])

    def test_ga_distribution_template_selects_postgresql_over_mysql(self):
        example = (ROOT / "distribution/conf/clever.env.example").read_text()
        self.assertIn("CLEVER_DB_DIALECT=postgresql\n", example)
        self.assertIn("CLEVER_DB_URL='jdbc:postgresql://127.0.0.1:5432/clever'", example)
        self.assertNotIn("\nCLEVER_DB_DIALECT=mysql\n", example)
        self.assertIn("libs/", example)

    def test_copied_ga_template_explicitly_disables_optional_oauth_dcr_features(self):
        # The Java defaults deliberately remain unchanged; the operator must
        # copy the distributed example for this core-only deployment profile.
        settings = (
            "CLEVER_OAUTH_DISCOVERY_ENABLED",
            "CLEVER_OAUTH_PROTECTED_RESOURCE_METADATA_ENABLED",
            "CLEVER_DCR_ENABLED",
            "CLEVER_DCR_AUTO_REGISTER_ON_MISSING_CREDENTIALS",
            "CLEVER_OIDC_JIT_PROVISIONING",
            "CLEVER_DIRECT_PROXY_ENABLED",
            "CLEVER_DIRECT_PROXY_TASKS_ENABLED",
            "CLEVER_DIRECT_PROXY_MRTR_ENABLED",
            "CLEVER_MCP_APPS_ENABLED",
        )
        example = (ROOT / "distribution/conf/clever.env.example").read_text()
        for name in settings:
            self.assertEqual(example.count(name + "=false"), 1)
        self.assertIn("CLEVER_AUTH_REQUIRED=true", example)
        base = self.root / "profile install"
        for d in ("bin", "conf", "meta"):
            (base / d).mkdir(parents=True)
        launcher = base / "bin/clever"
        launcher.write_bytes((ROOT / "distribution/bin/clever").read_bytes())
        launcher.chmod(0o755)
        (base / "meta/runtime").write_text("aot\n")
        config = base / "conf/clever.env"
        config.write_text(example)
        config.chmod(0o600)
        native = base / "bin/clever-server"
        checks = "\n".join("printenv " + name for name in (*settings, "CLEVER_AUTH_REQUIRED"))
        native.write_text("#!/bin/sh\n" + checks + "\n")
        native.chmod(0o755)
        # Explicit values from the private env file override inherited defaults.
        env = {**os.environ, **{name: "true" for name in settings}}
        result = subprocess.run([str(launcher), "run"], env=env,
                                capture_output=True, text=True, timeout=8)
        self.assertEqual(result.returncode, 0, result.stderr)
        observed = dict(zip((*settings, "CLEVER_AUTH_REQUIRED"), result.stdout.splitlines(), strict=True))
        for name in settings:
            self.assertEqual(observed.get(name), "false", name)
        self.assertEqual(observed.get("CLEVER_AUTH_REQUIRED"), "true")

    def test_packaged_native_core_only_defaults_and_operator_opt_in(self):
        base = self.root / "core-only native"
        for folder in ("bin", "conf", "meta"):
            (base / folder).mkdir(parents=True)
        launcher = base / "bin/clever"
        launcher.write_bytes((ROOT / "distribution/bin/clever").read_bytes())
        launcher.chmod(0o755)
        (base / "meta/runtime").write_text("aot\n")
        flags = (
            "CLEVER_OAUTH_DISCOVERY_ENABLED", "CLEVER_OAUTH_PROTECTED_RESOURCE_METADATA_ENABLED",
            "CLEVER_DCR_ENABLED", "CLEVER_DCR_AUTO_REGISTER_ON_MISSING_CREDENTIALS",
            "CLEVER_OIDC_JIT_PROVISIONING",
        )
        native = base / "bin/clever-server"
        native.write_text("#!/bin/sh\n" + "\n".join("printenv " + flag for flag in flags) + "\n")
        native.chmod(0o755)
        env = {k: v for k, v in os.environ.items() if k not in flags}
        result = subprocess.run([str(launcher), "run"], env=env, capture_output=True, text=True, timeout=8)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.splitlines(), ["false"] * len(flags))
        env.update({flag: "true" for flag in flags})
        result = subprocess.run([str(launcher), "run"], env=env, capture_output=True, text=True, timeout=8)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.splitlines(), ["true"] * len(flags))

    def test_packaged_jvm_core_only_scope_is_default_off_but_operator_opt_in_wins(self):
        # Direct source-JAR defaults remain unchanged; only the extracted JVM
        # launcher has a secure core-only default before optional sign-off.
        base = self.root / "core-only jvm"
        for folder in ("bin", "conf", "lib", "meta"):
            (base / folder).mkdir(parents=True)
        launcher = base / "bin/clever"
        launcher.write_bytes((ROOT / "distribution/bin/clever").read_bytes())
        launcher.chmod(0o755)
        (base / "lib/clever-core.jar").write_bytes(self.jvm_file.read_bytes())
        (base / "meta/runtime").write_text("jvm\n")
        flags = (
            "CLEVER_OAUTH_DISCOVERY_ENABLED",
            "CLEVER_OAUTH_PROTECTED_RESOURCE_METADATA_ENABLED",
            "CLEVER_DCR_ENABLED",
            "CLEVER_DCR_AUTO_REGISTER_ON_MISSING_CREDENTIALS",
            "CLEVER_OIDC_JIT_PROVISIONING",
        )
        fakejava = self.root / "fake java core only"
        checks = "\n".join("printenv " + flag for flag in flags)
        fakejava.write_text(
            '#!/bin/sh\n'
            'if [ "$1" = "-version" ]; then\n'
            '  echo \'openjdk version "25.0.4" 2026-08-18\' >&2\n'
            '  exit 0\n'
            'fi\n' + checks + "\n")
        fakejava.chmod(0o755)
        env = {**os.environ, "CLEVER_JAVA": str(fakejava)}
        for flag in flags:
            env.pop(flag, None)

        def run():
            return subprocess.run([str(launcher), "run"], env=env, capture_output=True,
                                  text=True, timeout=8)

        defaults = run()
        self.assertEqual(defaults.returncode, 0, defaults.stderr)
        self.assertEqual(defaults.stdout.splitlines(), ["false"] * len(flags))
        # Existing explicitly enabled integrations do not break.
        for flag in flags:
            env[flag] = "true"
        opt_in = run()
        self.assertEqual(opt_in.returncode, 0, opt_in.stderr)
        self.assertEqual(opt_in.stdout.splitlines(), ["true"] * len(flags))

        # A private release config has precedence over inherited process env.
        private = base / "conf/clever.env"
        private.write_text("CLEVER_DCR_ENABLED=false\n"
                           "CLEVER_OAUTH_DISCOVERY_ENABLED=false\n")
        private.chmod(0o600)
        configured = run()
        self.assertEqual(configured.returncode, 0, configured.stderr)
        expected = ["true"] * len(flags)
        expected[0] = "false"
        expected[2] = "false"
        self.assertEqual(configured.stdout.splitlines(), expected)
        private.unlink()

        # Invalid booleans are preserved so the strict CleverConfig parser
        # rejects them; never reinterpret "treu" as a safe fallback value.
        env["CLEVER_DCR_ENABLED"] = "treu"
        raw = run()
        self.assertEqual(raw.returncode, 0, raw.stderr)
        self.assertEqual(raw.stdout.splitlines()[2], "treu")

    def test_native_launcher_preserves_preexisting_optional_scope(self):
        base = self.root / "native unchanged"
        for folder in ("bin", "conf", "meta"):
            (base / folder).mkdir(parents=True)
        launcher = base / "bin/clever"
        launcher.write_bytes((ROOT / "distribution/bin/clever").read_bytes())
        launcher.chmod(0o755)
        (base / "meta/runtime").write_text("aot\n")
        native = base / "bin/clever-server"
        native.write_text('#!/bin/sh\nprintf "%s\\n" "$CLEVER_DCR_ENABLED"\n')
        native.chmod(0o755)
        env = {**os.environ, "CLEVER_DCR_ENABLED": "true"}
        result = subprocess.run([str(launcher), "run"], env=env,
                                capture_output=True, text=True, timeout=8)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.strip(), "true")

    def test_launcher_requires_java25_from_selected_executable_but_not_for_aot(self):
        base = self.root / "jvm-version-guard"
        for directory in ("bin", "conf", "lib", "meta"):
            (base / directory).mkdir(parents=True)
        launcher = base / "bin/clever"
        launcher.write_bytes((ROOT / "distribution/bin/clever").read_bytes())
        launcher.chmod(0o755)
        (base / "lib/clever-core.jar").write_bytes(self.jvm_file.read_bytes())
        (base / "meta/runtime").write_text("jvm\n")
        java = self.root / "selected java"
        env = dict(os.environ, CLEVER_JAVA=str(java))

        def write_version(version_line: str, exit_code: int = 0):
            java.write_text(
                "#!/bin/sh\n"
                "if [ \"$1\" = '-version' ]; then\n"
                + "  printf '%s\\n' '" + version_line + "' >&2\n"
                + f"  exit {exit_code}\n"
                + "fi\n"
                + "echo correct-java-runtime\n"
                + "printf '%s\\n' \"$@\"\n")
            java.chmod(0o755)

        for version in ('openjdk version "21.0.10" 2026-01-01',
                        'java version "17.0.15" 2026-01-01',
                        'openjdk version "250.0.0" 2026-01-01',
                        'java version "26.0.0" 2026-01-01',
                        'not-a-java-version'):
            with self.subTest(version=version):
                write_version(version)
                rejected = subprocess.run([str(launcher), "run"],
                                          env=env, capture_output=True,
                                          text=True, timeout=8)
                self.assertEqual(rejected.returncode, 2, rejected.stderr)
                self.assertIn("requires Java 25", rejected.stderr)
                self.assertNotIn("correct-java-runtime", rejected.stdout)

        write_version('openjdk version "25.0.4.1" 2026-08-18', exit_code=1)
        rejected = subprocess.run([str(launcher), "run"], env=env,
                                  capture_output=True, text=True, timeout=8)
        self.assertEqual(rejected.returncode, 2)
        self.assertIn("working Java 25", rejected.stderr)

        for version in ('openjdk version "25.0.4" 2026-08-18',
                        'java version "25.0.4.1.1" 2026-08-18'):
            with self.subTest(valid_version=version):
                write_version(version)
                launched = subprocess.run([str(launcher), "run"], env=env,
                                          capture_output=True, text=True, timeout=8)
                self.assertEqual(launched.returncode, 0, launched.stderr)
                self.assertIn("correct-java-runtime", launched.stdout)

        exclusion = "-XX:CompileCommand=exclude,com.sun.crypto.provider.AESCrypt::makeSessionKey"
        for vendor, affected in (
            ("Oracle GraalVM 25.4.4.1.1+1.1", True),
            ("GraalVM CE 25.4.4.1.1+1.1", False),
            ("Oracle GraalVM 25.6.5.1+1.1", False),
        ):
            with self.subTest(vendor=vendor):
                write_version('java version "25.0.4.1.1" 2026-08-18 LTS\n'
                              f"Java(TM) SE Runtime Environment {vendor} (build test)")
                launched = subprocess.run([str(launcher), "run", "app argument"], env=env,
                                          capture_output=True, text=True, timeout=8)
                self.assertEqual(launched.returncode, 0, launched.stderr)
                expected = [exclusion] if affected else []
                self.assertEqual(launched.stdout.splitlines(),
                                 ["correct-java-runtime", *JVM_DEFAULT_OPTIONS, *expected,
                                  "-jar", str(base / "lib/clever-core.jar"), "app argument"])

        # AOT must have no Java dependency at all, even with invalid CLEVER_JAVA.
        write_version('openjdk version "21.0.10" 2026-01-01')
        (base / "meta/runtime").write_text("aot\n")
        native = base / "bin/clever-server"
        native.write_text("#!/bin/sh\necho native-runtime\n")
        native.chmod(0o755)
        native_run = subprocess.run([str(launcher), "run"], env=env,
                                    capture_output=True, text=True, timeout=8)
        self.assertEqual(native_run.returncode, 0, native_run.stderr)
        self.assertIn("native-runtime", native_run.stdout)

    def test_launcher_java_options_do_not_corrupt_version_check_or_runtime(self):
        base = self.root / "jvm-version-options"
        for directory in ("bin", "conf", "lib", "meta"):
            (base / directory).mkdir(parents=True)
        launcher = base / "bin/clever"
        launcher.write_bytes((ROOT / "distribution/bin/clever").read_bytes())
        launcher.chmod(0o755)
        (base / "lib/clever-core.jar").write_bytes(self.jvm_file.read_bytes())
        (base / "meta/runtime").write_text("jvm\n")
        java = self.root / "selected java with options"
        java.write_text(
            '#!/bin/sh\n'
            'if [ "$1" = "-version" ]; then\n'
            '  [ -z "${JAVA_TOOL_OPTIONS:-}" ] || printf "Picked up JAVA_TOOL_OPTIONS: %s\\n" "$JAVA_TOOL_OPTIONS" >&2\n'
            '  [ -z "${JDK_JAVA_OPTIONS:-}" ] || printf "NOTE: Picked up JDK_JAVA_OPTIONS: %s\\n" "$JDK_JAVA_OPTIONS" >&2\n'
            '  [ -z "${_JAVA_OPTIONS:-}" ] || printf "Picked up _JAVA_OPTIONS: %s\\n" "$_JAVA_OPTIONS" >&2\n'
            '  printf "openjdk version \\\"%s\\\"\\n" "$FAKE_JAVA_VERSION" >&2\n'
            '  exit 0\n'
            'fi\n'
            'printf "%s\\n" "$JAVA_TOOL_OPTIONS" "$JDK_JAVA_OPTIONS" "$_JAVA_OPTIONS"\n')
        java.chmod(0o755)
        env = dict(os.environ, CLEVER_JAVA=str(java), FAKE_JAVA_VERSION="25.0.3",
                   JAVA_TOOL_OPTIONS="-Xmx768m", JDK_JAVA_OPTIONS="-Dexample=one",
                   _JAVA_OPTIONS="-Dexample=two")
        launched = subprocess.run([str(launcher), "run"], env=env,
                                  capture_output=True, text=True, timeout=8)
        self.assertEqual(launched.returncode, 0, launched.stderr)
        self.assertEqual(launched.stdout.splitlines(),
                         [env["JAVA_TOOL_OPTIONS"], env["JDK_JAVA_OPTIONS"], env["_JAVA_OPTIONS"]])

        env["FAKE_JAVA_VERSION"] = "21.0.9"
        env["JAVA_TOOL_OPTIONS"] = '-Xmx768m\nopenjdk version "25.0.3"'
        rejected = subprocess.run([str(launcher), "run"], env=env,
                                  capture_output=True, text=True, timeout=8)
        self.assertEqual(rejected.returncode, 2, rejected.stderr)
        self.assertIn("requires Java 25", rejected.stderr)
        self.assertEqual(rejected.stdout, "")

    def test_launcher_rejects_config_symlink_and_stale_pid(self):
        base = self.root / "install"
        for d in ("bin", "lib", "conf", "meta", "run"):
            (base / d).mkdir(parents=True, exist_ok=True)
        launcher = base / "bin/clever"
        launcher.write_bytes((ROOT / "distribution/bin/clever").read_bytes())
        launcher.chmod(0o755)
        (base / "meta/runtime").write_text("aot\n")
        exe = base / "bin/clever-server"
        exe.write_text('#!/bin/sh\nexit 0\n')
        exe.chmod(0o755)
        (base / "run/clever.pid").write_text("1 1\n")
        result = subprocess.run([str(launcher), "stop"], capture_output=True, timeout=10)
        self.assertEqual(3, result.returncode)
        (base / "conf/clever.env").symlink_to(ROOT / "distribution/conf/clever.env.example")
        result = subprocess.run([str(launcher), "run"], capture_output=True, timeout=10)
        self.assertEqual(2, result.returncode)

    def test_launcher_rejects_dangling_env_symlink_and_redirected_conf_directory(self):
        base = self.root / "config path fence"
        for name in ("bin", "conf", "meta", "run"):
            (base / name).mkdir(parents=True)
        launcher = base / "bin/clever"
        launcher.write_bytes((ROOT / "distribution/bin/clever").read_bytes())
        launcher.chmod(0o755)
        (base / "meta/runtime").write_text("aot\n")
        native = base / "bin/clever-server"
        native.write_text("#!/bin/sh\nprintf 'aot-config-safe\\n'\n")
        native.chmod(0o755)

        # No optional private config is a valid default.
        missing = subprocess.run([str(launcher), "run"], capture_output=True,
                                 text=True, timeout=8)
        self.assertEqual(missing.returncode, 0, missing.stderr)
        self.assertIn("aot-config-safe", missing.stdout)

        # POSIX -e follows symlinks. A dangling secret symlink must still
        # cause a hard failure, not silently fall back to default settings.
        config = base / "conf/clever.env"
        config.symlink_to(base / "missing-credentials")
        for operation in ("run", "start"):
            with self.subTest(operation=operation):
                rejected = subprocess.run([str(launcher), operation],
                                          capture_output=True, text=True, timeout=8)
                self.assertEqual(rejected.returncode, 2, rejected.stderr)
                self.assertIn("must be a regular non-symlink file", rejected.stderr)
                self.assertNotIn("aot-config-safe", rejected.stdout)
        config.unlink()

        # A regular, owner-private config is accepted.
        config.write_text("CLEVER_SMOKE_MARKER=ok\n")
        config.chmod(0o600)
        normal = subprocess.run([str(launcher), "run"], capture_output=True,
                                text=True, timeout=8)
        self.assertEqual(normal.returncode, 0, normal.stderr)
        for mode in (0o640, 0o620, 0o610, 0o604, 0o602, 0o601):
            with self.subTest(config_mode=oct(mode)):
                config.chmod(mode)
                rejected = subprocess.run([str(launcher), "run"], capture_output=True,
                                          text=True, timeout=8)
                self.assertEqual(rejected.returncode, 2, rejected.stderr)
                self.assertIn("must be private", rejected.stderr)
        config.chmod(0o600)
        fake_bin = self.root / "failed-permission-check"
        fake_bin.mkdir()
        fake_find = fake_bin / "find"
        fake_find.write_text("#!/bin/sh\nexit 1\n")
        fake_find.chmod(0o755)
        rejected = subprocess.run([str(launcher), "run"], capture_output=True,
                                  text=True, timeout=8,
                                  env={**os.environ, "PATH": str(fake_bin) + os.pathsep + os.environ["PATH"]})
        self.assertEqual(2, rejected.returncode, rejected.stderr)
        self.assertIn("cannot inspect conf/clever.env permissions", rejected.stderr)
        config.unlink()

        # A symlinked conf directory can hide an otherwise normal env file.
        (base / "conf").rmdir()
        outside = self.root / "external-config"
        outside.mkdir()
        (outside / "clever.env").write_text("CLEVER_SMOKE_MARKER=not-ok\n")
        (outside / "clever.env").chmod(0o600)
        (base / "conf").symlink_to(outside, target_is_directory=True)
        for operation in ("run", "start"):
            with self.subTest(parent=operation):
                rejected = subprocess.run([str(launcher), operation],
                                          capture_output=True, text=True, timeout=8)
                self.assertEqual(rejected.returncode, 2, rejected.stderr)
                self.assertIn("conf must be a real non-symlink directory", rejected.stderr)

    @unittest.skipUnless(sys.platform == "linux", "exercise the Darwin ps contract on Linux CI")
    def test_macos_process_identity_checks_start_time_installation_and_marker(self):
        base = self.root / "second install with spaces"
        for directory in ("bin", "conf", "meta", "lib", "run", "libs"):
            (base / directory).mkdir(parents=True)
        (base / "meta/runtime").write_text("jvm\n")
        (base / "lib/clever-core.jar").write_bytes(self.jvm_file.read_bytes())
        (base / "libs/driver jar.jar").write_bytes(b"driver")
        launcher = base / "bin/clever"
        launcher.write_bytes((ROOT / "distribution/bin/clever").read_bytes())
        launcher.chmod(0o755)
        # Only mock platform selection. Use real ps and a live child.
        for name, body in {
            "uname": "echo Darwin",
            "fake-java": ('if [ "$1" = -version ]; then echo \'openjdk version "25"\'; exit 0; fi\n'
                          'exec python3 -c "import time; time.sleep(60)" "$@"'),
        }.items():
            path = base / "bin" / name
            path.write_text("#!/bin/sh\n" + body + "\n")
            path.chmod(0o755)
        env = dict(os.environ, PATH=str(base / "bin") + os.pathsep + os.environ["PATH"],
                   CLEVER_JAVA=str(base / "bin/fake-java"))
        state = base / "run/clever.pid"

        def invoke(command, expected=0):
            result = subprocess.run([launcher, command], env=env, capture_output=True, text=True, timeout=40)
            self.assertEqual(expected, result.returncode, result.stderr)

        invoke("start")
        original = state.read_text()
        try:
            pid, stamp, marker = original.split()
            self.assertRegex(marker, r"^[0-9a-f]{32}$")
            invoke("status")
            invoke("start")
            self.assertEqual(original, state.read_text())
            for invalid in (f"{pid} 0 {marker}", f"{pid} {stamp} {'0' * 32}", f"0 {stamp} {marker}"):
                state.write_text(invalid + "\n")
                invoke("stop", 3)
                os.kill(int(pid), 0)
            state.write_text(original)
            # Copying the state to another installation must not authorize stop.
            other = self.root / "other"
            for directory in ("bin", "meta", "run"):
                (other / directory).mkdir(parents=True)
            (other / "meta/runtime").write_text("jvm\n")
            (other / "run/clever.pid").write_text(original)
            (other / "bin/clever").write_bytes(launcher.read_bytes())
            (other / "bin/clever").chmod(0o755)
            denied = subprocess.run([other / "bin/clever", "stop"], env=env, timeout=8, capture_output=True)
            self.assertEqual(3, denied.returncode)
            invoke("status")
        finally:
            state.write_text(original)
            invoke("stop")
        invoke("status", 3)

    @unittest.skipIf(sys.platform == "darwin" or Path("/proc/self/stat").is_file(), "unsupported OS only")
    def test_background_start_without_proc_never_spawns_process(self):
        base = self.root / "unsupported background"
        for name in ("bin", "conf", "meta"):
            (base / name).mkdir(parents=True)
        launcher = base / "bin/clever"
        launcher.write_bytes((ROOT / "distribution/bin/clever").read_bytes())
        launcher.chmod(0o755)
        (base / "meta/runtime").write_text("aot\n")
        marker = base / "started"
        server = base / "bin/clever-server"
        server.write_text(f"#!/bin/sh\ntouch '{marker}'\n")
        server.chmod(0o755)
        result = subprocess.run([str(launcher), "start"], capture_output=True,
                                text=True, timeout=8)
        self.assertEqual(2, result.returncode, result.stderr)
        self.assertIn("background lifecycle requires Linux /proc or macOS", result.stderr)
        self.assertFalse(marker.exists())
        self.assertFalse((base / "run/clever.pid").exists())

    @unittest.skipUnless(sys.platform == "linux" and Path("/proc/self/stat").is_file(),
                         "managed release lifecycle requires Linux /proc")
    def test_launcher_manages_background_lifecycle_without_global_process_grep(self):
        base = self.root / "managed"
        for name in ("bin", "conf", "meta", "run"):
            (base / name).mkdir(parents=True, exist_ok=True)
        launcher = base / "bin/clever"
        launcher.write_bytes((ROOT / "distribution/bin/clever").read_bytes())
        launcher.chmod(0o755)
        (base / "meta/runtime").write_text("aot\n")
        server = base / "bin/clever-server"
        server.write_text("#!/bin/sh\necho duplicate-business-output\necho runtime-diagnostic >&2\n"
                          "while :; do sleep 1; done\n")
        server.chmod(0o755)
        subprocess.run([str(launcher), "start"], check=True, timeout=10,
                       capture_output=True)
        try:
            diagnostics = (base / "logs/clever.log").read_text()
            self.assertIn("runtime-diagnostic", diagnostics)
            self.assertNotIn("duplicate-business-output", diagnostics)
            online = subprocess.run([str(launcher), "status"], timeout=10,
                                    capture_output=True)
            self.assertEqual(0, online.returncode, online.stderr)
            pid, stamp = (base / "run/clever.pid").read_text().split()
            self.assertTrue(pid.isdecimal() and stamp.isdecimal())
            stopped = subprocess.run([str(launcher), "stop"], timeout=35,
                                     capture_output=True)
            self.assertEqual(0, stopped.returncode, stopped.stderr)
            offline = subprocess.run([str(launcher), "status"], timeout=10,
                                     capture_output=True)
            self.assertEqual(3, offline.returncode)
        finally:
            # Prevent orphaned fixture process if an assertion fails mid-test.
            if (base / "run/clever.pid").is_file():
                pid = (base / "run/clever.pid").read_text().split()[0]
                if pid.isdecimal():
                    try:
                        os.kill(int(pid), 15)
                    except ProcessLookupError:
                        pass

    @unittest.skipUnless(sys.platform == "linux" and Path("/proc/self/stat").is_file(),
                         "managed release lifecycle requires Linux /proc")
    def test_jvm_background_keeps_stderr_without_duplicate_stdout(self):
        base = self.root / "managed jvm"
        for name in ("bin", "conf", "lib", "meta"):
            (base / name).mkdir(parents=True)
        launcher = base / "bin/clever"
        launcher.write_bytes((ROOT / "distribution/bin/clever").read_bytes())
        launcher.chmod(0o755)
        (base / "meta/runtime").write_text("jvm\n")
        (base / "lib/clever-core.jar").write_bytes(self.jvm_file.read_bytes())
        java = base / "bin/java25"
        java.write_text("#!/bin/sh\n"
                        "if [ \"$1\" = -version ]; then\n"
                        "  echo 'java version \"25.0.4.1.1\" 2026-08-18 LTS' >&2\n"
                        "  echo 'Java(TM) SE Runtime Environment Oracle GraalVM 25.4.4.1.1+1.1 (build test)' >&2\n"
                        "  exit 0\n"
                        "fi\n"
                        "printf '%s\\n' \"$@\" >&2\n"
                        "echo duplicate-business-output\necho runtime-diagnostic >&2\n"
                        "while :; do sleep 1; done\n")
        java.chmod(0o755)
        env = dict(os.environ, CLEVER_JAVA=str(java))
        result = subprocess.run([str(launcher), "start"], env=env, capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stderr)
        try:
            diagnostics = (base / "logs/clever.log").read_text()
            self.assertEqual([*JVM_DEFAULT_OPTIONS,
                              "-XX:CompileCommand=exclude,com.sun.crypto.provider.AESCrypt::makeSessionKey",
                              "-jar", str(base / "lib/clever-core.jar")],
                             diagnostics.splitlines()[:-1])
            self.assertIn("runtime-diagnostic", diagnostics)
            self.assertIn("-XX:CompileCommand=exclude,com.sun.crypto.provider.AESCrypt::makeSessionKey\n", diagnostics)
            self.assertNotIn("duplicate-business-output", diagnostics)
            stopped = subprocess.run([str(launcher), "stop"], env=env, capture_output=True, text=True, timeout=35)
            self.assertEqual(stopped.returncode, 0, stopped.stderr)
        finally:
            pid_file = base / "run/clever.pid"
            if pid_file.is_file():
                pid = pid_file.read_text().split()[0]
                if pid.isdecimal():
                    try:
                        os.kill(int(pid), 15)
                    except ProcessLookupError:
                        pass

    @unittest.skipUnless(sys.platform == "linux" and Path("/proc/self/stat").is_file(),
                         "Linux /proc process name regression")
    def test_managed_lifecycle_handles_process_comm_with_spaces_and_parentheses(self):
        base = self.root / "named native service"
        for name in ("bin", "conf", "meta", "run"):
            (base / name).mkdir(parents=True)
        launcher = base / "bin/clever"
        launcher.write_bytes((ROOT / "distribution/bin/clever").read_bytes())
        launcher.chmod(0o755)
        (base / "meta/runtime").write_text("aot\n")
        server = base / "bin/clever-server"
        server.write_text("""#!/usr/bin/env python3
import ctypes
from pathlib import Path
import time

marker = Path(__file__).resolve().parents[1] / "run" / "rename-comm"
while not marker.exists():
    time.sleep(0.05)
libc = ctypes.CDLL(None, use_errno=True)
libc.prctl.argtypes = [ctypes.c_int, ctypes.c_char_p,
                       ctypes.c_ulong, ctypes.c_ulong, ctypes.c_ulong]
if libc.prctl(15, b"clever worker )", 0, 0, 0) != 0:
    raise SystemExit(2)
while True:
    time.sleep(0.2)
""")
        server.chmod(0o755)
        result = subprocess.run([str(launcher), "start"], capture_output=True,
                                text=True, timeout=12)
        self.assertEqual(result.returncode, 0, result.stderr)
        pid, before_stamp = (base / "run/clever.pid").read_text().split()
        try:
            before = subprocess.run([str(launcher), "status"], capture_output=True,
                                    text=True, timeout=6)
            self.assertEqual(before.returncode, 0, before.stderr)
            (base / "run/rename-comm").write_text("rename\n")
            comm_file = Path("/proc") / pid / "comm"
            deadline = time.monotonic() + 6
            while time.monotonic() < deadline:
                if comm_file.is_file() and comm_file.read_text().strip() == "clever worker )":
                    break
                time.sleep(0.05)
            self.assertEqual(comm_file.read_text().strip(), "clever worker )")
            stat_tail = (Path("/proc") / pid / "stat").read_text().rsplit(") ", 1)[1].split()
            self.assertEqual(stat_tail[19], before_stamp)
            running = subprocess.run([str(launcher), "status"], capture_output=True,
                                     text=True, timeout=6)
            self.assertEqual(running.returncode, 0, running.stderr)
            already_running = subprocess.run([str(launcher), "start"],
                                             capture_output=True, text=True, timeout=8)
            self.assertEqual(already_running.returncode, 0, already_running.stderr)
            self.assertIn("already running", already_running.stdout)
            self.assertEqual((base / "run/clever.pid").read_text().split()[0], pid)
            stopped = subprocess.run([str(launcher), "stop"],
                                     capture_output=True, text=True, timeout=35)
            self.assertEqual(stopped.returncode, 0, stopped.stderr)
            offline = subprocess.run([str(launcher), "status"],
                                     capture_output=True, timeout=6)
            self.assertEqual(offline.returncode, 3)
        finally:
            try:
                os.kill(int(pid), 15)
            except ProcessLookupError:
                pass

    @unittest.skipUnless(sys.platform == "linux" and Path("/proc/self/stat").is_file(),
                         "managed release lifecycle requires Linux /proc")
    def test_start_stop_and_restart_share_one_lifecycle_lock(self):
        base = self.root / "serialized lifecycle"
        for name in ("bin", "conf", "meta", "run"):
            (base / name).mkdir(parents=True)
        launcher = base / "bin/clever"
        launcher.write_bytes((ROOT / "distribution/bin/clever").read_bytes())
        launcher.chmod(0o755)
        (base / "meta/runtime").write_text("aot\n")
        server = base / "bin/clever-server"
        server.write_text("#!/bin/sh\nwhile :; do sleep 1; done\n")
        server.chmod(0o755)
        lock = base / "run/.clever.lock"
        result = subprocess.run([str(launcher), "start"], capture_output=True,
                                text=True, timeout=10)
        self.assertEqual(0, result.returncode, result.stderr)
        try:
            pid_before = (base / "run/clever.pid").read_text()
            lock.mkdir()
            try:
                for operation in ("start", "stop", "restart"):
                    with self.subTest(operation=operation):
                        blocked = subprocess.run([str(launcher), operation],
                                                 capture_output=True, text=True, timeout=6)
                        self.assertEqual(2, blocked.returncode, blocked.stderr)
                        self.assertIn("another Clever lifecycle operation",
                                      blocked.stderr)
                        self.assertEqual(pid_before,
                                         (base / "run/clever.pid").read_text())
                        alive = subprocess.run([str(launcher), "status"],
                                               capture_output=True, text=True, timeout=6)
                        self.assertEqual(0, alive.returncode, alive.stderr)
            finally:
                lock.rmdir()
            restart = subprocess.run([str(launcher), "restart"],
                                     capture_output=True, text=True, timeout=12)
            self.assertEqual(0, restart.returncode, restart.stderr)
            self.assertNotEqual(pid_before, (base / "run/clever.pid").read_text())
            stopped = subprocess.run([str(launcher), "stop"],
                                     capture_output=True, text=True, timeout=35)
            self.assertEqual(0, stopped.returncode, stopped.stderr)
            self.assertEqual(3, subprocess.run([str(launcher), "status"],
                                               capture_output=True, timeout=6).returncode)
            self.assertFalse(lock.exists(), "lifecycle lock leaked on success")
        finally:
            if lock.exists():
                lock.rmdir()
            pid_file = base / "run/clever.pid"
            if pid_file.is_file():
                pid = pid_file.read_text().split()[0]
                if pid.isdecimal():
                    try:
                        os.kill(int(pid), 15)
                    except ProcessLookupError:
                        pass

    def test_launcher_rejects_symlinked_runtime_directories(self):
        base = self.root / "redirected runtime"
        for name in ("bin", "meta", "conf"):
            (base / name).mkdir(parents=True)
        launcher = base / "bin/clever"
        launcher.write_bytes((ROOT / "distribution/bin/clever").read_bytes())
        launcher.chmod(0o755)
        (base / "meta/runtime").write_text("aot\n")
        binary = base / "bin/clever-server"
        binary.write_text("#!/bin/sh\nexit 0\n")
        binary.chmod(0o755)
        redirected = self.root / "other data"
        redirected.mkdir()
        for directory in ("run", "data", "logs"):
            with self.subTest(directory=directory):
                link = base / directory
                if link.is_dir() and not link.is_symlink():
                    link.rmdir()  # previously created by foreground/managed guards
                link.symlink_to(redirected)
                try:
                    for operation in ("run", "start", "stop", "restart"):
                        with self.subTest(operation=operation):
                            result = subprocess.run([str(launcher), operation],
                                                    capture_output=True, text=True,
                                                    timeout=8)
                            self.assertEqual(2, result.returncode, result.stderr)
                            self.assertIn("runtime directory must be a real directory",
                                          result.stderr)
                            self.assertFalse((redirected / "clever.pid").exists())
                finally:
                    link.unlink()


    def test_shell_syntax_and_no_native_build_in_distribution_tooling(self):
        subprocess.run(["sh", "-n", str(ROOT / "distribution/bin/clever")], check=True)
        source = (ROOT / "distribution/package.py").read_text()
        self.assertNotIn("build-native.sh", source)
        self.assertNotIn("native-image --", source)
        self.assertNotIn("subprocess.run", source)
        self.assertIn("gzip.GzipFile", source)


if __name__ == "__main__":
    unittest.main()

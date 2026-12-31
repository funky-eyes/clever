"""Distribution legal-byte integrity tests. Synthetic texts are NOT a legal license."""
from io import BytesIO
from pathlib import Path
import hashlib
import stat
import sys
import tarfile
import tempfile
import unittest
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from verify_release_legal import VerificationError, verify, digest

LICENSE = ("Example License Text\n" + "Approved sample content for unit tests.\n" * 10).encode()
NOTICE = "Sample Clever Notice\nCopyright 2026 Example Entity\n".encode()


class ReleaseLegalGateTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        (self.root / "LICENSE").write_bytes(LICENSE)
        (self.root / "NOTICE").write_bytes(NOTICE)
        self.approved = {"LICENSE": digest(LICENSE), "NOTICE": digest(NOTICE)}

    def archive_zip(self, name="clever-jvm.zip", notice=NOTICE, include_notice=True):
        path = self.root / name
        with zipfile.ZipFile(path, "w") as f:
            f.writestr("clever/LICENSE", LICENSE)
            if include_notice:
                f.writestr("clever/NOTICE", notice)
        return path

    def test_release_grade_succeeds_with_approved_matching_zip_and_tar(self):
        z = self.archive_zip()
        tgz = self.root / "clever-native.tar.gz"
        with tarfile.open(tgz, "w:gz") as f:
            for name, data in (("LICENSE", LICENSE), ("NOTICE", NOTICE)):
                item = tarfile.TarInfo("clever/" + name)
                item.size = len(data)
                f.addfile(item, BytesIO(data))
        result = verify(self.root, [z, tgz], self.approved, True)
        self.assertEqual(result["verdict"], "PACKAGE_CONSISTENCY_PASS")
        self.assertEqual(result["legal_review"], "source/archive integrity verified; third-party attribution audit is separate")
        self.assertEqual(len(result["archives"]), 2)
        self.assertEqual(verify(self.root, [z, tgz], self.approved, True, 2)["verdict"],
                         "PACKAGE_CONSISTENCY_PASS")

    def test_release_grade_accepts_committed_legal_bytes_without_external_approval(self):
        result = verify(self.root, [self.archive_zip()], {}, True)
        self.assertEqual(result["verdict"], "PACKAGE_CONSISTENCY_PASS")
        self.assertEqual(result["legal_sha256"], self.approved)

    def test_no_release_grade_without_archives(self):
        with self.assertRaisesRegex(VerificationError, "at least one archive"):
            verify(self.root, [], self.approved, True)

    def test_missing_notice_fails_even_if_archive_has_it(self):
        (self.root / "NOTICE").unlink()
        with self.assertRaisesRegex(VerificationError, "NOTICE: missing"):
            verify(self.root, [self.archive_zip()], self.approved, True)

    def test_legal_bytes_must_be_identical_in_archive(self):
        with self.assertRaisesRegex(VerificationError, "differs byte-for-byte"):
            verify(self.root, [self.archive_zip(notice=NOTICE + b"changed")], self.approved, True)

    def test_missing_notice_in_archive_fails(self):
        with self.assertRaisesRegex(VerificationError, "missing root-level legal"):
            verify(self.root, [self.archive_zip(include_notice=False)], self.approved, True)

    def test_unapproved_legal_bytes_fail(self):
        (self.root / "NOTICE").write_bytes(NOTICE + b"changed")
        with self.assertRaisesRegex(VerificationError, "pinned"):
            verify(self.root, [], self.approved, False)

    def test_malformed_or_partial_digest_pin_fails(self):
        with self.assertRaisesRegex(VerificationError, "Pin either both"):
            verify(self.root, [], {"LICENSE": digest(LICENSE)}, False)
        with self.assertRaisesRegex(VerificationError, "Invalid pinned SHA-256"):
            verify(self.root, [], {"LICENSE": "bad-hash", "NOTICE": digest(NOTICE)}, False)

    def test_placeholder_notice_fails(self):
        (self.root / "NOTICE").write_text("TODO fill in legal notice\n")
        with self.assertRaisesRegex(VerificationError, "placeholder"):
            verify(self.root, [], {}, False)

    def test_symlink_legal_file_fails(self):
        (self.root / "LICENSE").unlink()
        (self.root / "LICENSE").symlink_to(self.root / "NOTICE")
        with self.assertRaisesRegex(VerificationError, "symlink"):
            verify(self.root, [], {}, False)

    def test_traversal_entry_fails(self):
        path = self.root / "traversal.zip"
        with zipfile.ZipFile(path, "w") as f:
            f.writestr("../LICENSE", LICENSE)
            f.writestr("NOTICE", NOTICE)
        with self.assertRaisesRegex(VerificationError, "Unsafe archive"):
            verify(self.root, [path], self.approved, True)

    def test_archive_count_must_match_release_manifest(self):
        with self.assertRaisesRegex(VerificationError, "Archive count differs"):
            verify(self.root, [self.archive_zip()], self.approved, True, 2)

    def test_legal_files_cannot_be_in_different_archive_roots(self):
        path = self.root / "disjoint.zip"
        with zipfile.ZipFile(path, "w") as f:
            f.writestr("jvm/LICENSE", LICENSE)
            f.writestr("native/NOTICE", NOTICE)
        with self.assertRaisesRegex(VerificationError, "different archive roots"):
            verify(self.root, [path], self.approved, True)

    def test_duplicate_legal_entries_fail(self):
        path = self.root / "duplicate.zip"
        with zipfile.ZipFile(path, "w") as f:
            f.writestr("LICENSE", LICENSE)
            f.writestr("clever/LICENSE", LICENSE)
            f.writestr("NOTICE", NOTICE)
        with self.assertRaisesRegex(VerificationError, "duplicate LICENSE"):
            verify(self.root, [path], self.approved, True)

    def test_archive_symlink_entry_fails(self):
        path = self.root / "linked.zip"
        with zipfile.ZipFile(path, "w") as f:
            f.writestr("clever/LICENSE", LICENSE)
            f.writestr("clever/NOTICE", NOTICE)
            entry = zipfile.ZipInfo("clever/config-link")
            entry.create_system = 3
            entry.external_attr = (stat.S_IFLNK | 0o777) << 16
            f.writestr(entry, "danger")
        with self.assertRaisesRegex(VerificationError, "non-regular"):
            verify(self.root, [path], self.approved, True)

    def test_tar_symlink_entry_fails(self):
        path = self.root / "linked.tar.gz"
        with tarfile.open(path, "w:gz") as f:
            for name, data in (("LICENSE", LICENSE), ("NOTICE", NOTICE)):
                entry = tarfile.TarInfo("clever/" + name)
                entry.size = len(data)
                f.addfile(entry, BytesIO(data))
            entry = tarfile.TarInfo("clever/conf-link")
            entry.type = tarfile.SYMTYPE
            entry.linkname = "../../etc/passwd"
            f.addfile(entry)
        with self.assertRaisesRegex(VerificationError, "non-regular"):
            verify(self.root, [path], self.approved, True)

    def test_and_license_requires_both_full_texts_in_every_release_archive(self):
        expression = "SPDX-License-Identifier: Apache-2.0 AND LicenseRef-Anti-996-1.0"
        declaration = (LICENSE.decode() + "\n" + expression + "\n").encode()
        (self.root / "LICENSE").write_bytes(declaration)
        folder = self.root / "LICENSES"
        folder.mkdir()
        extras = {
            "LICENSES/Apache-2.0.txt": b"Apache License example\n" * 12,
            "LICENSES/Anti-996-1.0.txt": b"Anti-996 example\n" * 12,
        }
        for name, content in extras.items():
            (self.root / name).write_bytes(content)
        archive = self.root / "conjunctive.zip"
        with zipfile.ZipFile(archive, "w") as payload:
            payload.writestr("clever/LICENSE", declaration)
            payload.writestr("clever/NOTICE", NOTICE)
            payload.writestr("clever/LICENSES/Apache-2.0.txt",
                             extras["LICENSES/Apache-2.0.txt"])
        with self.assertRaisesRegex(VerificationError, "Anti-996-1.0.txt"):
            verify(self.root, [archive], {}, True)
        with zipfile.ZipFile(archive, "a") as payload:
            payload.writestr("clever/LICENSES/Anti-996-1.0.txt",
                             extras["LICENSES/Anti-996-1.0.txt"])
        result = verify(self.root, [archive], {}, True)
        self.assertEqual(result["verdict"], "PACKAGE_CONSISTENCY_PASS")
        self.assertIn("LICENSES/Anti-996-1.0.txt", result["legal_sha256"])
        (self.root / "LICENSES/Anti-996-1.0.txt").unlink()
        with self.assertRaisesRegex(VerificationError, "Anti-996-1.0.txt"):
            verify(self.root, [archive], {}, True)


class ProjectConjunctiveLicenseContractTest(unittest.TestCase):
    def test_project_license_binds_both_complete_terms(self):
        repo = Path(__file__).resolve().parents[2]
        declaration = (repo / "LICENSE").read_text()
        apache = (repo / "LICENSES" / "Apache-2.0.txt").read_text()
        anti = (repo / "LICENSES" / "Anti-996-1.0.txt").read_text()
        notice = (repo / "NOTICE").read_text()
        pom = (repo / "pom.xml").read_text()
        core_pom = (repo / "core" / "pom.xml").read_text()
        expression = "Apache-2.0 AND LicenseRef-Anti-996-1.0"

        self.assertIn("SPDX-License-Identifier: " + expression, declaration)
        self.assertIn("This is NOT a dual-license OR choice.", declaration)
        self.assertIn("LICENSES/Apache-2.0.txt", declaration)
        self.assertIn("LICENSES/Anti-996-1.0.txt", declaration)
        self.assertGreater(len(apache), 11000)
        self.assertIn("Apache License", apache)
        self.assertIn("Version 2.0, January 2004", apache)
        self.assertIn("TERMS AND CONDITIONS FOR USE, REPRODUCTION, AND DISTRIBUTION", apache)
        self.assertIn('"Anti 996" License Version 1.0 (Draft)', anti)
        self.assertIn("strictly comply with all", anti)
        self.assertIn("shall not induce, suggest or force", anti)
        self.assertIn("Core International Labor Standards", anti)
        self.assertNotIn("<year>", anti)
        self.assertNotIn("<copyright holders>", anti)
        self.assertIn("Copyright 2026 Clever contributors", notice)
        self.assertIn("SPDX-License-Identifier: " + expression, notice)
        self.assertIn("not an Apache Software", notice)
        self.assertIn("<name>" + expression + "</name>", pom)
        for name in ("Apache-2.0.txt", "Anti-996-1.0.txt"):
            self.assertIn("<resource>META-INF/clever/LICENSES/" + name + "</resource>",
                          core_pom)


class PostgreSQLJDBCRelicensingGuardTest(unittest.TestCase):
    def test_postgresql_42_7_13_license_is_exact_upstream_and_shipped_separately(self):
        root = Path(__file__).resolve().parents[2]
        name = "LICENSES/third-party/postgresql-42.7.13.txt"
        source = (root / name).read_bytes()
        # Git blob at https://github.com/pgjdbc/pgjdbc/blob/REL42.7.13/LICENSE
        # SHA-1 here checks upstream Git object identity, not cryptographic security.
        git_blob = b"blob " + str(len(source)).encode("ascii") + b"\x00" + source
        self.assertEqual(hashlib.sha1(git_blob).hexdigest(),
                         "5d3a0018c70cc0879c56f1f35370a923a7f00a74")
        self.assertIn(b"PostgreSQL Global Development Group", source)
        self.assertIn(b"Redistributions in binary form", source)
        pom = (root / "pom.xml").read_text()
        self.assertIn("<postgresql.version>42.7.13</postgresql.version>", pom)
        core = (root / "core/pom.xml").read_text()
        self.assertIn("<resource>META-INF/clever/" + name + "</resource>", core)
        self.assertIn("<file>${project.basedir}/../" + name + "</file>", core)
        self.assertIn(name, (root / "NOTICE").read_text())
        package_source = (root / "distribution/package.py").read_text()
        self.assertIn("LICENSES/third-party/", package_source)
        self.assertIn("postgresql-42.7.13.txt", package_source)


class MITBinaryAttributionGuardTest(unittest.TestCase):
    def test_mit_upstream_license_blobs_are_versioned_and_embedded(self):
        root = Path(__file__).resolve().parents[2]
        source_files = (
            # https://github.com/typetools/checker-framework/blob/checker-framework-3.55.1/checker-qual/LICENSE.txt
            ("checker-qual-3.55.1.txt", "9837c6b69fdabbf2aa312faf980aaa5610234618",
             b"Checker Framework qualifiers"),
            # https://github.com/qos-ch/slf4j/blob/v_2.0.17/LICENSE.txt
            ("slf4j-api-2.0.17.txt", "1a3d053237bec66cfaee6cd674f0678a7f7d5aa2",
             b"QOS.ch"),
            # FastDoubleParser 2.0.1 is embedded in Jackson Core 3.3.0.
            # https://github.com/wrandelshofer/FastDoubleParser/blob/2e1235766719b2db4f24c5c28920012850333833/LICENSE
            ("fastdoubleparser-2.0.1-LICENSE.txt", "2138aa2a4dd6aa4fba881f54f88c3562ad0d674d",
             b"Copyright (c) 2024 Werner Randelshofer, Switzerland."),
            # https://github.com/reactive-streams/reactive-streams-jvm/blob/v1.0.4/LICENSE
            ("reactive-streams-1.0.4-LICENSE.txt", "1e141c13ddba2ddfb78f7d4893ea56d810eda16d",
             b"Copyright 2014 Reactive Streams"),
        )
        core = (root / "core/pom.xml").read_text()
        notice = (root / "NOTICE").read_text()
        archive_source = (root / "distribution/package.py").read_text()
        verifier = (root / "scripts/verify_jvm_release_artifacts.py").read_text()
        for filename, upstream_git_blob, copyright_marker in source_files:
            with self.subTest(filename=filename):
                name = "LICENSES/third-party/" + filename
                content = (root / name).read_bytes()
                blob = b"blob " + str(len(content)).encode("ascii") + b"\x00" + content
                self.assertEqual(hashlib.sha1(blob).hexdigest(), upstream_git_blob)
                self.assertIn(b"Permission is hereby granted", content)
                self.assertIn(copyright_marker, content)
                self.assertIn("<resource>META-INF/clever/" + name + "</resource>", core)
                self.assertIn("<file>${project.basedir}/../" + name + "</file>", core)
                self.assertIn(name, notice)
                self.assertIn(filename, archive_source)
                self.assertIn(name, verifier)
        self.assertIn("<slf4j.version>2.0.17</slf4j.version>",
                      (root / "pom.xml").read_text())
        self.assertIn("<jackson.version>3.3.0</jackson.version>",
                      (root / "pom.xml").read_text())


class BundledRuntimeAttributionTest(unittest.TestCase):
    def test_runtime_notices_survive_shading_and_are_checked(self):
        from xml.etree import ElementTree
        from verify_jvm_release_artifacts import THIRD_PARTY_LEGAL_ENTRIES

        root = Path(__file__).resolve().parents[2]
        pom = ElementTree.parse(root / "core/pom.xml")
        includes = [(node.findtext("{*}resource"), node.findtext("{*}file"))
                    for node in pom.findall(".//{*}transformer")
                    if node.get("implementation") ==
                    "org.apache.maven.plugins.shade.resource.IncludeResourceTransformer"]
        notice = (root / "NOTICE").read_text(encoding="utf-8")
        # Source URLs and extraction boundaries are recorded in docs/GA_RELEASE_LEGAL_GATE.md.
        originals = {
            "joni-2.2.6-LICENSE.txt":
                "cd6c90a4a6f514d1e797f090839d0fc553b61ff032037ec1cd94ab437ba68159",
            "netty-4.2.22.Final-quic-rust.txt":
                "4bab85d08e6963c3e18684185d53cff61d51a1e4b4d520f4dd2996ba2ecc3ce6",
            "jcodings-1.0.63-LICENSE.txt":
                "5d3d477f7450dc6abb60ede67707f3365836cb4caf914f63d0c2baa3a5e7764e",
            "animal-sniffer-annotations-1.27-LICENSE.txt":
                "0d17e86dbd1f3504cfa311e67827e1569ad27bbfff29cc405194e4a2549e9df8",
            "protobuf-java-3.25.9-LICENSE.txt":
                "6e5e117324afd944dcf67f36cf329843bc1a92229a8cd9bb573d7a83130fea7d",
            "h2-2.4.240-LICENSE.txt":
                "827b84bb8f84dbd60d1a8955cefab142d65cc17d267e32996db400138a1e0fcf",
            "logback-1.5.18-LICENSE.txt":
                "39a40e634ad63b550cc3e9e20d5a8dd740bed89f22650150b55fc298b9be736e",
            "lgpl-2.1.txt":
                "5749785c8bdefafcb5d798270ed0a967036fe2ca63dcedade1627565dfef81d2",
            "rolldown-1.2.13-LICENSE.txt":
                "23ecfff35a5a2e80d92142f75228912c3b1abc4b5a8337a821ff4397e2f9f734",
            "rolldown-1.2.13-THIRD-PARTY-LICENSE.txt":
                "a877291d800ed43692f3f9ae09d8e01cc6f7293ad39d43896059c188ffbb8b7c",
            "vite-8.2.2-LICENSE.txt":
                "692057af3d664cbb79ac38293eb50aa3c4987f8182e2a440136e59e08f1b4a54",
            "rolldown-1.2.13-es-module-shims-LICENSE.txt":
                "13dc18f97f767475f7ad48fdd12a2e45be30fb309c604730f406f625cf7d8f7f",
            "animal-sniffer-annotations-1.27-IgnoreJRERequirement.txt":
                "406e252a6601b0a9d873d32d413b02fe2fa953d790e42a65dcde6ead022f82e5",
            "jackson-jq-2.0.0-alpha1-COPYING.txt":
                "aeab55d12e9b037333d65f970599616b400f0eca8b4ffd29d6a0c1d7adbe2c14",
            "netty-4.2.22.Final-Utf8Validator.txt":
                "e7c19078eb786ef817fcecf8a234f564e00de11791d1b4ff46197770b103ae9d",
            "netty-4.2.22.Final-io_uring.txt":
                "f0031584ec81ca479fdcb1d8cc99a62a81f37ff1b67f875f9123eb5c039a89f7",
            "netty-4.2.22.Final-logging.txt":
                "4729a2a32a6d67c09673092e9f503fb6d636fb3c3f7d14cd212de9bc969128d1",
            "h2-2.4.240-CompressLZF.txt":
                "6778943157b9452f3940184357e293228522a207345f150c0497a0e61367e591",
            "h2-2.4.240-JdbcConnectionPool.txt":
                "4ceef5443126315580b1e0217b2f12f3ecf94c3a6b8f1f44dcc22efd43263258",
            "rc-async-validator-6.0.0-url-regex-LICENSE.txt":
                "b66429f3556ed500da908cf21c2e7f648ac1e0ec52274f0f49453ed3ee8f4369",
            "rc-async-validator-6.0.0-ip-regex-LICENSE.txt":
                "48da2f39e100d4085767e94966b43f4fa95ff6a0698fba57ed460914e35f94a0",
            "rc-input-1.3.1-react-textarea-autosize-LICENSE.txt":
                "2c2a938456c54cab1c4ecd38ea08230c063d9f1a478fc30ec5b172682f9fb1b1",
            "rc-util-1.14.1-mui-LICENSE.txt":
                "f776953f07d3086635fd33953bcde47ba66fedaeb9a7cbc6ece2d4cb03cc56f8",
            "emotion-hash-0.8.0-murmurhash-js-LICENSE.txt":
                "00309875dc165cf120f89b6d04ff97b9958bbc7b9db1a26457a602dcf4e35937",
        }
        self.assertIn("<jackson-jq.version>2.0.0-alpha1</jackson-jq.version>", (root / "pom.xml").read_text())
        with self.subTest(component="jsr305"):
            self.assertIn("JSR305 3.0.2", notice)
            self.assertIn("Copyright (c) 2005 Brian Goetz", notice)
            self.assertIn("http://creativecommons.org/licenses/by/2.5", notice)
            self.assertIn("http://www.jcip.net", notice)
        with self.subTest(component="perfmark-api"):
            self.assertIn("PerfMark API 0.27.0", notice)
            self.assertIn("Copyright 2019 Google LLC", notice)
        for filename, expected in originals.items():
            with self.subTest(filename=filename):
                name = "LICENSES/third-party/" + filename
                source = "${project.basedir}/../" + name
                self.assertEqual(includes.count(("META-INF/clever/" + name, source)), 1)
                self.assertEqual(THIRD_PARTY_LEGAL_ENTRIES.count(name), 1)
                self.assertEqual(hashlib.sha256((root / name).read_bytes()).hexdigest(), expected)
                self.assertIn(name, notice)


class GrpcNettyUpstreamNoticeRetentionTest(unittest.TestCase):
    """Keep exact upstream Apache attributions independent of Shade's survivor."""

    def test_tagged_notices_are_verified_in_shade_and_both_distributions(self):
        root = Path(__file__).resolve().parents[2]
        originals = (
            # grpc/grpc-java v1.83.1, root NOTICE.txt
            ("grpc-java-1.83.1-NOTICE.txt",
             "f70c5620cf75a7c10de39134b889d4c4379b33d2",
             b"Copyright 2014 The gRPC Authors"),
            # netty/netty netty-4.2.22.Final, root NOTICE.txt
            ("netty-4.2.22.Final-NOTICE.txt",
             "21367472ae93ec2e7e2fc2998589023498b0ef18",
             b"license/LICENSE.boringssl.txt"),
        )
        core_pom = (root / "core/pom.xml").read_text()
        root_pom = (root / "pom.xml").read_text()
        packager = (root / "distribution/package.py").read_text()
        verifier = (root / "scripts/verify_jvm_release_artifacts.py").read_text()
        notice = (root / "NOTICE").read_text()
        self.assertIn("<grpc.version>1.83.1</grpc.version>", root_pom)
        self.assertIn("<netty.version>4.2.22.Final</netty.version>", root_pom)
        for filename, git_blob_sha, required in originals:
            with self.subTest(filename=filename):
                rel = "LICENSES/third-party/" + filename
                source = root / rel
                self.assertFalse(source.is_symlink())
                data = source.read_bytes()
                git_blob = b"blob " + str(len(data)).encode("ascii") + b"\0" + data
                self.assertEqual(hashlib.sha1(git_blob).hexdigest(), git_blob_sha)
                self.assertIn(required, data)
                self.assertIn("<resource>META-INF/clever/" + rel + "</resource>", core_pom)
                self.assertIn("<file>$"+"{project.basedir}/../" + rel + "</file>", core_pom)
                self.assertIn(rel, verifier)
                self.assertIn(filename, packager)
                self.assertIn(rel, notice)


class NettyQuicNativeLicenseRetentionTest(unittest.TestCase):
    """Binary-linked QUIC components keep independent terms and disclaimers."""

    def test_quic_rust_attributions_retain_original_license_bytes(self):
        root = Path(__file__).resolve().parents[2]
        name = "LICENSES/third-party/netty-4.2.22.Final-quic-rust.txt"
        notices = (root / name).read_bytes()
        sections = notices.split(b"\n" + b"=" * 72 + b"\n")[1:]
        members = []
        for section in sections:
            header, original = section.split(b"\n\n", 1)
            with self.subTest(source=header.splitlines()[0]):
                expected = header.splitlines()[-1].removeprefix(b"Text SHA-256: ")
                self.assertEqual(hashlib.sha256(original).hexdigest(), expected.decode("ascii"))
            members.extend(line.strip() for line in header.splitlines() if b"Member: " in line)
        self.assertIn(b"Member: bytes-1.12.2/LICENSE", members)
        self.assertIn(b"Member: slab-0.4.12/LICENSE", members)
        self.assertIn(b"Member: libm-0.2.16/LICENSE.txt", members)
        self.assertIn(b"Member: zmij-1.0.23/LICENSE-MIT", members)
        self.assertIn(b"Member: either-1.8.0/LICENSE-MIT", members)
        self.assertIn(b"Rust Project / LICENSES/Unicode-3.0.txt", sections[2])
        self.assertIn(b"Copyright 2014 Alex Crichton", notices)
        self.assertIn(b"Copyright 2019 The Crossbeam Project Developers", notices)
        self.assertEqual(len(sections), 19)  # 16 distinct crate texts and three Rust Project files
        self.assertEqual(len(members), 29)
        self.assertEqual(len(set(members)), 29)

    def test_upstream_quiche_and_boringssl_terms_are_version_bound(self):
        root = Path(__file__).resolve().parents[2]
        sources = (
            ("netty-4.2.22.Final-quiche-LICENSE.txt",
             "c044775c1d9e6065434d079e852e1a4865dfdf0b",
             (b"Cloudflare, Inc.", b"Redistributions in binary form must reproduce")),
            ("netty-4.2.22.Final-boringssl-LICENSE.txt",
             "37a5b7439bf6d245179326da069fa561e20067ef",
             (b"Apache License", b"copyright")),
        )
        core = (root / "core/pom.xml").read_text()
        notice = (root / "NOTICE").read_text()
        packager = (root / "distribution/package.py").read_text()
        verifier = (root / "scripts/verify_jvm_release_artifacts.py").read_text()
        self.assertIn("<netty.version>4.2.22.Final</netty.version>",
                      (root / "pom.xml").read_text())
        for name, expected_git_blob, required_texts in sources:
            with self.subTest(name=name):
                path = "LICENSES/third-party/" + name
                source = root / path
                self.assertFalse(source.is_symlink())
                data = source.read_bytes()
                git_blob = b"blob " + str(len(data)).encode("ascii") + b"\0" + data
                self.assertEqual(hashlib.sha1(git_blob).hexdigest(), expected_git_blob)
                for required in required_texts:
                    self.assertIn(required, data)
                self.assertIn("<resource>META-INF/clever/" + path + "</resource>", core)
                self.assertIn("<file>$"+"{project.basedir}/../" + path + "</file>", core)
                self.assertIn(name, packager)
                self.assertIn(path, verifier)
                self.assertIn(path, notice)


class LegalWorkflowContractTest(unittest.TestCase):
    def test_both_rc_workflows_verify_source_license_bytes_before_upload(self):
        repo = Path(__file__).resolve().parents[2]
        for name, count, upload_step in (
                ('release-candidate.yml', 2, 'Upload verified JVM and AOT candidate artifact'),
                ('jvm-release-candidate.yml', 1, 'Upload verified JVM candidate artifact')):
            with self.subTest(name=name):
                content = (repo / '.github/workflows' / name).read_text()
                self.assertIn('scripts/verify_release_legal.py --root . --release-grade', content)
                self.assertIn('--expected-archive-count ' + str(count), content)
                self.assertIn('LICENSE and NOTICE archive integrity', content)
                self.assertIn('vars.CLEVER_APPROVED_LICENSE_SHA256', content)
                self.assertIn('vars.CLEVER_APPROVED_NOTICE_SHA256', content)
                self.assertIn('--approved-license-sha256', content)
                self.assertIn('--approved-notice-sha256', content)
                self.assertIn('Both approved LICENSE and NOTICE SHA-256 variables must be configured together',
                              content)
                self.assertLess(content.index('scripts/verify_release_legal.py --root . --release-grade'),
                                content.index('      - name: ' + upload_step))
                self.assertLess(content.index('      - name: ' + upload_step),
                                content.index('actions/upload-artifact@'))
        jvm = (repo / '.github/workflows/jvm-release-candidate.yml').read_text()
        self.assertNotIn('scripts/build-native.sh', jvm)
        self.assertNotIn('native-image', jvm.lower())

    def test_routine_ci_only_runs_stdlib_checks_not_release_grade(self):
        repo = Path(__file__).resolve().parents[2]
        jvm = (repo / '.github/workflows/graalvm-jvm.yml').read_text()
        self.assertIn("python3 -m unittest discover -s scripts/tests -p 'test_*.py'", jvm)
        self.assertNotIn('scripts/verify_release_legal.py --root . --release-grade', jvm)
        self.assertNotIn('run: ./scripts/build-native.sh', jvm)
        self.assertNotIn('mvn -Pnative', jvm)


if __name__ == "__main__":
    unittest.main()

"""Offline positive and tampering regressions for the exact RC artifact verifier."""

import hashlib
from io import BytesIO
from pathlib import Path
import struct
import sys
import tarfile
import tempfile
import unittest
import warnings
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from verify_release_artifacts import EvidenceError, verify_artifacts


SHA = "a" * 40
TREE = "b" * 40
VERSION = "0.3.41"
NETTY_VERSION = "4.2.21.Final"
JAR = f"clever-core-{VERSION}.jar"
NATIVE = f"clever-{VERSION}-linux-amd64.tar.gz"


def elf() -> bytes:
    # Minimal structural fixture, not a runnable program. One ELF64
    # executable PT_LOAD header and eight bytes of file data.
    header = bytearray(128)
    header[:7] = b"\x7fELF\x02\x01\x01"
    struct.pack_into("<H", header, 16, 3)   # PIE executable
    struct.pack_into("<H", header, 18, 62)  # EM_X86_64
    struct.pack_into("<I", header, 20, 1)   # ELF version
    struct.pack_into("<Q", header, 24, 0x400078)  # entry point in executable segment
    struct.pack_into("<Q", header, 32, 64)  # program-header offset
    struct.pack_into("<H", header, 52, 64)  # ELF header size
    struct.pack_into("<H", header, 54, 56)  # ELF64 program-header size
    struct.pack_into("<H", header, 56, 1)   # one program header
    struct.pack_into("<IIQQQQQQ", header, 64, 1, 5, 120, 0x400078,
                     0x400078, 8, 8, 0x1000)  # PT_LOAD, PF_R|PF_X
    return bytes(header)


class ReleaseEvidenceTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.write_jar()
        self.write_archive()
        self.write_manifest()
        self.update_checksums()

    def write_jar(self, manifest=b"Manifest-Version: 1.0\nMain-Class: icu.funkye.clever.CleverApplication\n",
                  main_class=b"\xca\xfe\xba\xbe\x00\x00\x00\x45\x00\x01"):
        with zipfile.ZipFile(self.root / JAR, "w") as jar:
            jar.writestr("META-INF/MANIFEST.MF", manifest)
            if main_class is not None:
                # Structural class-file fixture: Java 25 major=69.
                jar.writestr("icu/funkye/clever/CleverApplication.class", main_class)

    def write_archive(self, content=None, name="clever", mode=0o755):
        data = elf() if content is None else content
        with tarfile.open(self.root / NATIVE, "w:gz") as archive:
            member = tarfile.TarInfo(name)
            member.mode = mode
            member.size = len(data)
            archive.addfile(member, BytesIO(data))

    def write_manifest(self, **updates):
        fields = {
            "sha": SHA, "tree": TREE, "version": VERSION,
            "netty_version": NETTY_VERSION,
            "platform": "linux-amd64", "http3_probe_aioquic": "1.3.0",
            "runner_image": "ubuntu-24.04", "java": "GraalVM 25.4",
            "native_image": "25.4", "maven": "3.9.9",
            "postgres_image": "sha256:postgres", "mysql_image": "sha256:mysql",
        }
        fields.update(updates)
        (self.root / "release-candidate.txt").write_text(
            "".join(f"{key}={value}\n" for key, value in fields.items()))

    def update_checksums(self):
        (self.root / "release-checksums.sha256").write_text("".join(
            f"{hashlib.sha256((self.root / name).read_bytes()).hexdigest()}  {name}\n"
            for name in (JAR, NATIVE, "release-candidate.txt")
        ))

    def verify(self):
        verify_artifacts(self.root, sha=SHA, tree=TREE, version=VERSION,
                         netty_version=NETTY_VERSION)

    def test_valid_complete_release(self):
        self.verify()

    def test_native_checksums_cover_both_downloadable_distributions(self):
        # The public checksum file must verify BOTH installable tarballs in
        # addition to raw candidate files, not only GitHub API asset digests.
        with tempfile.TemporaryDirectory() as temp:
            packaged = Path(temp)
            names = (f"clever-{VERSION}-jvm-linux-amd64.tar.gz",
                     f"clever-{VERSION}-aot-linux-amd64.tar.gz")
            for name in names:
                (packaged / name).write_bytes(("signed:" + name).encode())
            with self.assertRaisesRegex(EvidenceError, "cover exactly raw evidence"):
                verify_artifacts(self.root, sha=SHA, tree=TREE,
                                 version=VERSION, netty_version=NETTY_VERSION,
                                 distributions_dir=packaged)
            checksums = self.root / "release-checksums.sha256"
            checksums.write_text(checksums.read_text() + "".join(
                f"{hashlib.sha256((packaged / name).read_bytes()).hexdigest()}  {name}\n"
                for name in names
            ))
            verify_artifacts(self.root, sha=SHA, tree=TREE,
                             version=VERSION, netty_version=NETTY_VERSION,
                             distributions_dir=packaged)
            # Fail closed if the caller omits the distribution inventory.
            with self.assertRaisesRegex(EvidenceError, "cover exactly JAR"):
                self.verify()
            original = (packaged / names[0]).read_bytes()
            (packaged / names[0]).write_bytes(b"X" + original[1:])
            with self.assertRaisesRegex(EvidenceError, "SHA-256 mismatch"):
                verify_artifacts(self.root, sha=SHA, tree=TREE,
                                 version=VERSION, netty_version=NETTY_VERSION,
                                 distributions_dir=packaged)
            (packaged / names[0]).write_bytes(original)
            (packaged / names[1]).unlink()
            with self.assertRaisesRegex(EvidenceError, "missing or symlinked"):
                verify_artifacts(self.root, sha=SHA, tree=TREE,
                                 version=VERSION, netty_version=NETTY_VERSION,
                                 distributions_dir=packaged)
            (packaged / names[1]).symlink_to(packaged / names[0])
            with self.assertRaisesRegex(EvidenceError, "missing or symlinked"):
                verify_artifacts(self.root, sha=SHA, tree=TREE,
                                 version=VERSION, netty_version=NETTY_VERSION,
                                 distributions_dir=packaged)

    def test_archive_checksum_tampering(self):
        with (self.root / NATIVE).open("ab") as output:
            output.write(b"modified")
        with self.assertRaisesRegex(EvidenceError, "SHA-256 mismatch"):
            self.verify()

    def test_missing_or_duplicate_checksum_entry(self):
        path = self.root / "release-checksums.sha256"
        original = path.read_text()
        path.write_text("\n".join(original.splitlines()[:2]) + "\n")
        with self.assertRaisesRegex(EvidenceError, "cover exactly"):
            self.verify()
        path.write_text(original + original.splitlines()[0] + "\n")
        with self.assertRaisesRegex(EvidenceError, "duplicate checksum"):
            self.verify()

    def test_manifest_mismatch_with_matching_checksum_still_fails(self):
        self.write_manifest(tree="c" * 40)
        self.update_checksums()
        with self.assertRaisesRegex(EvidenceError, "provenance mismatch: tree"):
            self.verify()

    def test_wrong_netty_version_with_recomputed_checksum_is_rejected(self):
        self.write_manifest(netty_version="4.2.18.Final")
        self.update_checksums()
        with self.assertRaisesRegex(EvidenceError, "provenance mismatch: netty_version"):
            self.verify()

    def test_missing_netty_version_with_recomputed_checksum_is_rejected(self):
        path = self.root / "release-candidate.txt"
        path.write_text("".join(
            line for line in path.read_text().splitlines(keepends=True)
            if not line.startswith("netty_version=")
        ))
        self.update_checksums()
        with self.assertRaisesRegex(EvidenceError, "provenance mismatch: netty_version"):
            self.verify()

    def test_invalid_expected_netty_line_is_rejected(self):
        with self.assertRaisesRegex(EvidenceError, "invalid Netty release version"):
            verify_artifacts(self.root, sha=SHA, tree=TREE, version=VERSION,
                             netty_version="4.1.139.Final")

    def test_duplicate_provenance_field_is_rejected(self):
        with (self.root / "release-candidate.txt").open("a") as output:
            output.write(f"sha={SHA}\n")
        self.update_checksums()
        with self.assertRaisesRegex(EvidenceError, "duplicate provenance field"):
            self.verify()

    def test_unsafe_tar_path_even_with_updated_checksum_is_rejected(self):
        self.write_archive(name="../clever")
        self.update_checksums()
        with self.assertRaisesRegex(EvidenceError, "must contain only"):
            self.verify()

    def test_non_executable_tar_member_is_rejected(self):
        self.write_archive(mode=0o644)
        self.update_checksums()
        with self.assertRaisesRegex(EvidenceError, "must contain only"):
            self.verify()

    def test_non_amd64_elf_is_rejected(self):
        data = bytearray(elf())
        struct.pack_into("<H", data, 18, 183)  # EM_AARCH64
        self.write_archive(content=bytes(data))
        self.update_checksums()
        with self.assertRaisesRegex(EvidenceError, "linux-amd64 ELF"):
            self.verify()

    def test_fake_main_class_in_unrelated_attribute_is_rejected(self):
        self.write_jar(manifest=(
            b"Manifest-Version: 1.0\r\n"
            b"X-Entry-Note: Main-Class: icu.funkye.clever.CleverApplication\r\n\r\n"
        ))
        self.update_checksums()
        with self.assertRaisesRegex(EvidenceError, "executable entry point"):
            self.verify()

    def test_main_class_only_in_named_section_is_rejected(self):
        self.write_jar(manifest=(
            b"Manifest-Version: 1.0\r\n\r\n"
            b"Name: nested/entry\r\n"
            b"Main-Class: icu.funkye.clever.CleverApplication\r\n"
        ))
        self.update_checksums()
        with self.assertRaisesRegex(EvidenceError, "executable entry point"):
            self.verify()

    def test_folded_main_class_is_accepted(self):
        self.write_jar(manifest=(
            b"Manifest-Version: 1.0\r\n"
            b"Main-Class: icu.funkye.clever.\r\n CleverApplication\r\n\r\n"
        ))
        self.update_checksums()
        self.verify()

    def test_duplicate_main_class_attributes_are_rejected(self):
        self.write_jar(manifest=(
            b"Manifest-Version: 1.0\r\n"
            b"Main-Class: wrong.Main\r\n"
            b"main-class: icu.funkye.clever.CleverApplication\r\n\r\n"
        ))
        self.update_checksums()
        with self.assertRaisesRegex(EvidenceError, "duplicate JAR manifest"):
            self.verify()

    def test_duplicate_zip_manifests_are_rejected(self):
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", UserWarning)
            with zipfile.ZipFile(self.root / JAR, "a") as jar:
                jar.writestr(
                    "META-INF/MANIFEST.MF",
                    b"Manifest-Version: 1.0\n"
                    b"Main-Class: icu.funkye.clever.CleverApplication\n"
                )
        self.update_checksums()
        with self.assertRaisesRegex(EvidenceError, "one unambiguous manifest"):
            self.verify()

    def test_bad_shaded_jar_manifest_is_rejected(self):
        self.write_jar(manifest=b"Manifest-Version: 1.0\n")
        self.update_checksums()
        with self.assertRaisesRegex(EvidenceError, "executable entry point"):
            self.verify()

    def test_malformed_or_orphan_manifest_header_is_rejected(self):
        for manifest in (
            b" Manifest-Version: 1.0\n",
            b"Manifest-Version: 1.0\nMain-Class:invalid\n",
        ):
            with self.subTest(manifest=manifest):
                self.write_jar(manifest=manifest)
                self.update_checksums()
                with self.assertRaises(EvidenceError):
                    self.verify()

    def test_elf_version_and_header_layout_are_required(self):
        for offset, packing, value in (
            (6, "<B", 0),   # EI_VERSION
            (20, "<I", 0),  # ELF version
            (52, "<H", 0),  # missing ELF64 header size
            (54, "<H", 0),  # no ELF64 program header entries
            (56, "<H", 0),  # no program headers
            (32, "<Q", 121),  # header table outside the archive member
        ):
            with self.subTest(offset=offset):
                data = bytearray(elf())
                struct.pack_into(packing, data, offset, value)
                self.write_archive(content=bytes(data))
                self.update_checksums()
                with self.assertRaisesRegex(EvidenceError, "complete linux-amd64 ELF"):
                    self.verify()

    def test_elf_requires_nonempty_executable_load_segment(self):
        # A plausible ELF header alone is not an executable release artifact.
        for label, offset, packing, value, expected in (
            ("no load segment", 64, "<I", 0, "no nonempty executable PT_LOAD"),
            ("non-executable load", 68, "<I", 4, "no nonempty executable PT_LOAD"),
            ("empty executable load", 96, "<Q", 0, "no nonempty executable PT_LOAD"),
            ("load begins past EOF", 72, "<Q", 200, "outside the executable payload"),
            ("load extends past EOF", 96, "<Q", 32, "outside the executable payload"),
            ("load memory smaller than file", 104, "<Q", 2, "outside the executable payload"),
        ):
            with self.subTest(case=label):
                image = bytearray(elf())
                struct.pack_into(packing, image, offset, value)
                self.write_archive(content=bytes(image))
                self.update_checksums()
                with self.assertRaisesRegex(EvidenceError, expected):
                    self.verify()

    def test_elf_header_table_cannot_overlap_elf_header(self):
        image = bytearray(elf())
        struct.pack_into("<Q", image, 32, 8)
        self.write_archive(content=bytes(image))
        self.update_checksums()
        with self.assertRaisesRegex(EvidenceError, "complete linux-amd64 ELF"):
            self.verify()

    def test_elf_magic_without_program_headers_is_rejected(self):
        self.write_archive(content=elf()[:64])
        self.update_checksums()
        with self.assertRaisesRegex(EvidenceError, "complete linux-amd64 ELF"):
            self.verify()

    def test_missing_required_toolchain_identity_is_rejected(self):
        self.write_manifest(java="")
        self.update_checksums()
        with self.assertRaisesRegex(EvidenceError, "malformed release-candidate.txt"):
            self.verify()

    def test_manifest_without_main_class_bytecode_is_rejected(self):
        self.write_jar(main_class=None)
        self.update_checksums()
        with self.assertRaisesRegex(EvidenceError, "must include one main class file"):
            self.verify()

    def test_duplicate_main_class_zip_entry_is_rejected(self):
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", UserWarning)
            with zipfile.ZipFile(self.root / JAR, "a") as jar:
                jar.writestr("icu/funkye/clever/CleverApplication.class",
                             b"\xca\xfe\xba\xbe\x00\x00\x00\x45\x00\x01")
        self.update_checksums()
        with self.assertRaisesRegex(EvidenceError, "one main class file"):
            self.verify()

    def test_main_class_must_have_java_25_bytecode_header(self):
        for label, payload in (
            ("empty", b""),
            ("invalid magic", b"not a class"),
            ("truncated", b"\xca\xfe\xba\xbe\x00\x00\x00\x45"),
            ("Java 21", b"\xca\xfe\xba\xbe\x00\x00\x00\x41\x00\x01"),
            ("invalid constant pool", b"\xca\xfe\xba\xbe\x00\x00\x00\x45\x00\x00"),
        ):
            with self.subTest(case=label):
                self.write_jar(main_class=payload)
                self.update_checksums()
                with self.assertRaisesRegex(EvidenceError, "Java 25 bytecode"):
                    self.verify()

    def test_entrypoint_must_be_in_file_backed_executable_load_segment(self):
        self.verify()
        for label, entrypoint in (
            ("null", 0),
            ("before segment", 0x400077),
            ("at segment end", 0x400080),
            ("unmapped", 0xDEADBEEF),
        ):
            with self.subTest(case=label):
                data = bytearray(elf())
                struct.pack_into("<Q", data, 24, entrypoint)
                self.write_archive(content=bytes(data))
                self.update_checksums()
                with self.assertRaisesRegex(EvidenceError, "entry point is not backed"):
                    self.verify()

    def test_entrypoint_cannot_reside_in_bss_only_segment_bytes(self):
        data = bytearray(elf())
        struct.pack_into("<Q", data, 24, 0x400078 + 10)
        struct.pack_into("<Q", data, 104, 16)  # p_memsz > p_filesz
        self.write_archive(content=bytes(data))
        self.update_checksums()
        with self.assertRaisesRegex(EvidenceError, "entry point is not backed"):
            self.verify()

    def test_elf_load_alignment_and_offset_must_match(self):
        for label, offset, value in (
            ("non power of two", 112, 3),  # p_align
            ("virtual-offset incongruence", 80, 0x400079),  # p_vaddr
        ):
            with self.subTest(case=label):
                data = bytearray(elf())
                struct.pack_into("<Q", data, offset, value)
                self.write_archive(content=bytes(data))
                self.update_checksums()
                with self.assertRaisesRegex(EvidenceError, "invalid alignment"):
                    self.verify()

    def test_entrypoint_can_be_at_last_executable_file_byte(self):
        data = bytearray(elf())
        struct.pack_into("<Q", data, 24, 0x400078 + 7)
        self.write_archive(content=bytes(data))
        self.update_checksums()
        self.verify()

    def test_unexpected_extra_upload_file_is_rejected(self):
        (self.root / "extra-payload.txt").write_text("not part of the release")
        with self.assertRaisesRegex(EvidenceError, "unexpected entries"):
            self.verify()

    def test_unexpected_upload_directory_is_rejected(self):
        (self.root / "extra-directory").mkdir()
        with self.assertRaisesRegex(EvidenceError, "unexpected entries"):
            self.verify()

    def test_symlink_instead_of_required_file_is_rejected(self):
        other = tempfile.TemporaryDirectory()
        self.addCleanup(other.cleanup)
        target = Path(other.name) / "copy.jar"
        target.write_bytes((self.root / JAR).read_bytes())
        (self.root / JAR).unlink()
        (self.root / JAR).symlink_to(target)
        with self.assertRaisesRegex(EvidenceError, "non-symlink file"):
            self.verify()

    def test_snapshot_version_is_rejected(self):
        with self.assertRaisesRegex(EvidenceError, "non-release version"):
            verify_artifacts(self.root, sha=SHA, tree=TREE, version="0.3.41-SNAPSHOT",
                             netty_version=NETTY_VERSION)

    def test_malicious_version_filename_is_rejected(self):
        with self.assertRaisesRegex(EvidenceError, "invalid version"):
            verify_artifacts(self.root, sha=SHA, tree=TREE, version="../../outside",
                             netty_version=NETTY_VERSION)


if __name__ == "__main__":
    unittest.main()

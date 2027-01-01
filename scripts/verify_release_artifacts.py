#!/usr/bin/env python3
"""Check that exact-RC artifacts, checksums and provenance describe one build.

Stdlib-only and safe to run on a downloaded artifact directory; does not
extract a tarball or execute the bundled native program.
"""

from __future__ import annotations

import argparse
import hashlib
from pathlib import Path
import re
import struct
import sys
import tarfile
import zipfile


class EvidenceError(ValueError):
    """An RC artifact or its evidence is incomplete, malformed, or mismatched."""


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def read_manifest(path: Path) -> dict[str, str]:
    fields: dict[str, str] = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        key, separator, value = line.partition("=")
        if not separator or not re.fullmatch(r"[a-z][a-z0-9_]*", key) or not value:
            raise EvidenceError("malformed release-candidate.txt entry")
        if key in fields:
            raise EvidenceError(f"duplicate provenance field: {key}")
        fields[key] = value
    return fields


def jar_main_class(manifest: bytes) -> str | None:
    """Read the actual JAR main section, including spec-compliant folded fields.

    A byte substring in another attribute or a per-entry Name section does
    not make a JAR executable. Duplicate attributes are ambiguous and unsafe.
    """
    try:
        lines = manifest.decode("utf-8").splitlines()
    except UnicodeDecodeError as exc:
        raise EvidenceError("invalid JAR manifest encoding") from exc

    attributes: dict[str, str] = {}
    current_name: str | None = None
    current_value = ""

    def store() -> None:
        if current_name is not None:
            if current_name in attributes:
                raise EvidenceError(f"duplicate JAR manifest main attribute: {current_name}")
            attributes[current_name] = current_value

    for line in lines:
        if not line:
            break  # The main section ends at its first blank line.
        if line.startswith(" "):
            if current_name is None:
                raise EvidenceError("orphan JAR manifest continuation line")
            current_value += line[1:]
            continue
        store()
        name, sep, value = line.partition(": ")
        if not sep or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_-]*", name):
            raise EvidenceError("malformed JAR manifest main attribute")
        current_name, current_value = name.lower(), value
    store()
    return attributes.get("main-class")


def verify_elf64(stream, payload_size: int, *, platform: str = "linux-amd64") -> None:
    """Validate Linux ELF64 machine and load segments without executing the archive.

    Reading to the end also exposes truncated compressed tar members. This
    check complements, but never replaces, exact-candidate binary smoke.
    """
    machine = {"linux-amd64": 62, "linux-arm64": 183}.get(platform)
    invalid_header = f"Native payload is not a complete {platform} ELF executable"
    header = stream.read(64)
    if (len(header) != 64 or header[:7] != b"\x7fELF\x02\x01\x01"
            or struct.unpack_from("<H", header, 16)[0] not in (2, 3)
            or struct.unpack_from("<H", header, 18)[0] != machine
            or struct.unpack_from("<I", header, 20)[0] != 1
            or struct.unpack_from("<H", header, 52)[0] != 64
            or struct.unpack_from("<H", header, 54)[0] != 56
            or struct.unpack_from("<H", header, 56)[0] == 0):
        raise EvidenceError(invalid_header)
    table_offset = struct.unpack_from("<Q", header, 32)[0]
    table_bytes = struct.unpack_from("<H", header, 56)[0] * 56
    if table_offset < 64 or table_offset + table_bytes > payload_size:
        raise EvidenceError(invalid_header)

    skip = table_offset - 64
    while skip:
        chunk = stream.read(min(skip, 1024 * 1024))
        if not chunk:
            raise EvidenceError(invalid_header)
        skip -= len(chunk)
    program_headers = stream.read(table_bytes)
    if len(program_headers) != table_bytes:
        raise EvidenceError(invalid_header)

    entrypoint = struct.unpack_from("<Q", header, 24)[0]
    executable_load = False
    entrypoint_file_backed = False
    for offset in range(0, table_bytes, 56):
        kind, flags, file_offset, virtual_addr, _, file_size, memory_size, alignment = (
            struct.unpack_from("<IIQQQQQQ", program_headers, offset))
        if kind != 1:  # PT_LOAD
            continue
        if (file_offset > payload_size or file_size > payload_size - file_offset
                or memory_size < file_size):
            raise EvidenceError("Native ELF PT_LOAD segment is outside the executable payload")
        # ELF specifies p_align=0/1 as no alignment requirement; otherwise
        # p_align must be a power of two with congruent p_offset and p_vaddr.
        if alignment > 1 and (alignment & (alignment - 1)
                              or file_offset % alignment != virtual_addr % alignment):
            raise EvidenceError("Native ELF PT_LOAD segment has invalid alignment")
        if flags & 1 and file_size > 0:  # PF_X and nonempty segment
            executable_load = True
            if virtual_addr <= entrypoint < virtual_addr + file_size:
                entrypoint_file_backed = True
    if not executable_load:
        raise EvidenceError("Native ELF has no nonempty executable PT_LOAD segment")
    if not entrypoint_file_backed:
        raise EvidenceError("Native ELF entry point is not backed by an executable PT_LOAD segment")

    for _ in iter(lambda: stream.read(1024 * 1024), b""):
        pass


def verify_artifacts(directory: Path, *, sha: str, tree: str, version: str,
                     netty_version: str, distributions_dir: Path | None = None) -> None:
    if not re.fullmatch(r"4\.2\.\d+\.Final", netty_version):
        raise EvidenceError("invalid Netty release version")
    if not re.fullmatch(r"[0-9a-f]{40}", sha) or not re.fullmatch(r"[0-9a-f]{40}", tree):
        raise EvidenceError("expected SHA and tree must be 40 lowercase hex characters")
    if not re.fullmatch(r"[0-9A-Za-z][0-9A-Za-z.+-]{0,63}", version) or "SNAPSHOT" in version:
        raise EvidenceError("invalid version or non-release version for release artifact filenames")
    jar_name = f"clever-core-{version}.jar"
    native_name = f"clever-{version}-linux-amd64.tar.gz"
    manifest_name = "release-candidate.txt"
    checksum_name = "release-checksums.sha256"
    raw_files = {jar_name, native_name, manifest_name}
    distribution_files = (
        {f"clever-{version}-jvm.tar.gz",
         f"clever-{version}-aot-linux-amd64.tar.gz"}
        if distributions_dir is not None else set()
    )
    expected_files = raw_files | distribution_files
    required_entries = raw_files | {checksum_name}
    actual_entries = {entry.name for entry in directory.iterdir()}
    if actual_entries != required_entries:
        raise EvidenceError(
            f"release artifact directory contains missing/unexpected entries: "
            f"missing={sorted(required_entries - actual_entries)} "
            f"unexpected={sorted(actual_entries - required_entries)}"
        )
    for name in required_entries:
        path = directory / name
        if path.is_symlink() or not path.is_file():
            raise EvidenceError(f"release artifact must be a regular non-symlink file: {name}")

    # Native RC keeps raw evidence and installation tarballs in separate
    # staging directories. A single public checksum manifest nevertheless
    # covers the exact five payloads by basename, without requiring copying
    # large Native/JVM distributions or weakening the raw directory inventory.
    if distributions_dir is not None:
        if distributions_dir.is_symlink() or not distributions_dir.is_dir():
            raise EvidenceError("deployable distribution evidence directory is unsafe")
        for name in distribution_files:
            file = distributions_dir / name
            if file.is_symlink() or not file.is_file():
                raise EvidenceError(f"missing or symlinked deployment archive: {name}")

    recorded: dict[str, str] = {}
    for line in (directory / checksum_name).read_text(encoding="ascii").splitlines():
        match = re.fullmatch(r"([0-9a-f]{64})  ([^/\\\r\n]+)", line)
        if match is None:
            raise EvidenceError("malformed release-checksums.sha256 entry")
        digest, name = match.groups()
        if name in recorded:
            raise EvidenceError(f"duplicate checksum entry: {name}")
        recorded[name] = digest
    if set(recorded) != expected_files:
        if distributions_dir is not None:
            raise EvidenceError("checksum manifest must cover exactly raw evidence and both deployments")
        raise EvidenceError("checksum manifest must cover exactly JAR, Native archive and provenance")
    for name, expected_digest in recorded.items():
        file = distributions_dir / name if name in distribution_files else directory / name
        if sha256(file) != expected_digest:
            raise EvidenceError(f"SHA-256 mismatch: {name}")

    provenance = read_manifest(directory / manifest_name)
    required = {
        "sha": sha, "tree": tree, "version": version,
        "netty_version": netty_version,
        "platform": "linux-amd64", "http3_probe_aioquic": "1.3.0",
    }
    for key, value in required.items():
        if provenance.get(key) != value:
            raise EvidenceError(f"release provenance mismatch: {key}")
    for key in ("runner_image", "java", "native_image", "maven",
                "postgres_image", "mysql_image"):
        if not provenance.get(key):
            raise EvidenceError(f"missing toolchain/runtime provenance: {key}")

    try:
        with zipfile.ZipFile(directory / jar_name) as jar:
            if jar.testzip() is not None:
                raise EvidenceError("JAR ZIP entry checksum failure")
            manifest_entries = [
                info for info in jar.infolist()
                if info.filename.upper() == "META-INF/MANIFEST.MF"
            ]
            if (len(manifest_entries) != 1
                    or manifest_entries[0].filename != "META-INF/MANIFEST.MF"):
                raise EvidenceError("shaded JAR must contain one unambiguous manifest")
            manifest = jar.read(manifest_entries[0])
            if jar_main_class(manifest) != "icu.funkye.clever.CleverApplication":
                raise EvidenceError("shaded JAR has no expected executable entry point")
            main_class = "icu/funkye/clever/CleverApplication.class"
            class_entries = [info for info in jar.infolist() if info.filename == main_class]
            if len(class_entries) != 1 or class_entries[0].is_dir():
                raise EvidenceError("shaded JAR must include one main class file")
            with jar.open(class_entries[0]) as bytecode:
                header = bytecode.read(10)
            # The reactor is pinned to --release 25 (class major 69).
            # This is a structural check, not a replacement for JVM smoke.
            if (len(header) != 10 or header[:4] != b"\xca\xfe\xba\xbe"
                    or struct.unpack_from(">H", header, 6)[0] != 69
                    or struct.unpack_from(">H", header, 8)[0] < 1):
                raise EvidenceError("shaded JAR main class must have Java 25 bytecode")
    except (zipfile.BadZipFile, KeyError, EOFError) as exc:
        raise EvidenceError("JAR is not a readable executable ZIP archive") from exc

    try:
        with tarfile.open(directory / native_name, "r:gz") as archive:
            members = archive.getmembers()
            if (len(members) != 1 or members[0].name != "clever"
                    or not members[0].isfile() or members[0].mode & 0o111 == 0):
                raise EvidenceError("Native archive must contain only executable regular file 'clever'")
            stream = archive.extractfile(members[0])
            if stream is None:
                raise EvidenceError("Native executable is unreadable")
            with stream:
                verify_elf64(stream, members[0].size)
    except (tarfile.TarError, EOFError, OSError) as exc:
        raise EvidenceError("Native archive is corrupt or unreadable") from exc


def main() -> int:
    parser = argparse.ArgumentParser(description="Verify exact release candidate artifacts")
    parser.add_argument("--artifacts", type=Path, default=Path("release-artifacts"))
    parser.add_argument("--sha", required=True)
    parser.add_argument("--tree", required=True)
    parser.add_argument("--version", required=True)
    parser.add_argument("--netty-version", required=True)
    parser.add_argument("--distributions-dir", type=Path,
                        help="require both JVM and AOT deployment tarballs in the SHA-256 manifest")
    args = parser.parse_args()
    try:
        verify_artifacts(args.artifacts, sha=args.sha, tree=args.tree,
                         version=args.version, netty_version=args.netty_version,
                         distributions_dir=args.distributions_dir)
    except (EvidenceError, OSError, UnicodeError) as exc:
        print(f"Exact RC artifact verification FAILED: {exc}", file=sys.stderr)
        return 1
    print(f"Exact RC artifacts VERIFIED: sha={args.sha}, version={args.version}, platform=linux-amd64")
    return 0


if __name__ == "__main__":
    sys.exit(main())

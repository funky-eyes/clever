#!/usr/bin/env python3
"""Fail-closed checks for project LICENSE/NOTICE source-to-archive integrity.

The project maintainers select the conjunctive terms by committing the exact
LICENSE and NOTICE bytes plus both complete texts referenced by LICENSE. An independent external legal sign-off is not a
technical prerequisite. Third-party license/NOTICE compliance is separate.
Optional expected digests can still pin reviewed bytes when supplied.
"""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import stat
import sys
import tarfile
import zipfile

MAX_LEGAL_BYTES = 2 * 1024 * 1024
DOC_NAMES = ("LICENSE", "NOTICE")
AND_EXPRESSION = b"SPDX-License-Identifier: Apache-2.0 AND LicenseRef-Anti-996-1.0"
AND_FILES = ("LICENSES/Apache-2.0.txt", "LICENSES/Anti-996-1.0.txt")
SHA256_PATTERN = re.compile(r"^[0-9a-fA-F]{64}$")
OBVIOUS_PLACEHOLDER = re.compile(
    r"(?im)^\s*(?:TODO\b|TBD\b|PLACEHOLDER\b|INSERT\s+(?:LEGAL|LICENSE|NOTICE|COPYRIGHT)\b|"
    r"(?:\[|<)(?:your\s+)?(?:company\s+name|copyright\s+holder|notice\s+text)(?:\]|>))"
)


class VerificationError(Exception):
    """An independently actionable release verification failure."""


def digest(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def digest_file(path: Path) -> str:
    """Hash release archives without reading complete binaries into RAM."""
    hasher = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            hasher.update(block)
    return hasher.hexdigest()


def checked_document(data: bytes, name: str) -> None:
    if not data or len(data) > MAX_LEGAL_BYTES:
        raise VerificationError(f"{name}: empty or larger than {MAX_LEGAL_BYTES} bytes")
    if b"\0" in data:
        raise VerificationError(f"{name}: binary/NUL content")
    try:
        value = data.decode("utf-8-sig")
    except UnicodeDecodeError as error:
        raise VerificationError(f"{name}: not UTF-8") from error
    if len(value.strip()) < (100 if name == "LICENSE" else 16):
        raise VerificationError(f"{name}: implausibly short or empty")
    # Apache 2.0's verbatim appendix contains examples with placeholders;
    # check the header only for LICENSE, but all lines for NOTICE.
    check_text = value if name == "NOTICE" else "\n".join(value.splitlines()[:18])
    if OBVIOUS_PLACEHOLDER.search(check_text):
        raise VerificationError(f"{name}: contains an unresolved placeholder")


def checked_root_docs(root: Path) -> dict[str, bytes]:
    output: dict[str, bytes] = {}
    for name in DOC_NAMES:
        path = root / name
        if path.is_symlink() or not path.is_file():
            raise VerificationError(f"{name}: missing, symlink, or not a regular file")
        if path.stat().st_size > MAX_LEGAL_BYTES:
            raise VerificationError(f"{name}: too large")
        output[name] = path.read_bytes()
        checked_document(output[name], name)
    if AND_EXPRESSION in output["LICENSE"]:
        for name in AND_FILES:
            path = root / name
            if path.is_symlink() or not path.is_file():
                raise VerificationError(f"{name}: missing, symlink, or not a regular file")
            if path.stat().st_size > MAX_LEGAL_BYTES:
                raise VerificationError(f"{name}: too large")
            output[name] = path.read_bytes()
            checked_document(output[name], name)
    return output


def checked_relative_entry(name: str) -> tuple[str, ...]:
    if name.startswith("/") or "\\" in name or "\0" in name:
        raise VerificationError(f"Unsafe archive member: {name!r}")
    # Only canonical relative paths. A trailing slash is valid solely for a directory.
    raw = name[:-1] if name.endswith("/") else name
    parts = tuple(PurePosixPath(name).parts)
    if (not raw or any(part in ("", ".", "..") for part in raw.split("/"))
            or str(PurePosixPath(name)) != raw):
        raise VerificationError(f"Unsafe archive member: {name!r}")
    return parts


def legal_entry(parts: tuple[str, ...]) -> str | None:
    # Distribution docs may be at archive root or in a single package directory.
    if parts[-1] in DOC_NAMES and len(parts) in (1, 2):
        return parts[-1]
    if (len(parts) in (2, 3) and parts[-2] == "LICENSES"
            and "/".join(parts[-2:]) in AND_FILES):
        return "/".join(parts[-2:])
    return None


def docs_from_zip(path: Path) -> dict[str, bytes]:
    found: dict[str, bytes] = {}
    roots: dict[str, str] = {}
    seen: set[str] = set()
    with zipfile.ZipFile(path) as archive:
        for info in archive.infolist():
            parts = checked_relative_entry(info.filename)
            normalized = "/".join(parts)
            if normalized in seen:
                raise VerificationError(f"{path.name}: duplicate archive entry {info.filename}")
            seen.add(normalized)
            # File-type validation must precede the is_dir() fast path: a ZIP symlink
            # may deliberately have a directory-like trailing slash.
            mode = (info.external_attr >> 16) & 0xFFFF
            kind = stat.S_IFMT(mode)
            if kind not in (0, stat.S_IFREG, stat.S_IFDIR):
                raise VerificationError(f"{path.name}: non-regular archive entry {info.filename}")
            if info.is_dir():
                if kind not in (0, stat.S_IFDIR) or info.file_size != 0:
                    raise VerificationError(f"{path.name}: invalid directory entry {info.filename}")
                continue
            if kind == stat.S_IFDIR:
                raise VerificationError(f"{path.name}: directory without trailing slash {info.filename}")
            name = legal_entry(parts)
            if name is None:
                continue
            if name in found:
                raise VerificationError(f"{path.name}: duplicate {name}")
            roots[name] = parts[0] if (len(parts) == 3 or (len(parts) == 2 and name in DOC_NAMES)) else ""
            if info.file_size > MAX_LEGAL_BYTES:
                raise VerificationError(f"{path.name}: {name} exceeds max size")
            with archive.open(info) as stream:
                found[name] = stream.read(MAX_LEGAL_BYTES + 1)
    if len(set(roots.values())) > 1:
        raise VerificationError(f"{path.name}: LICENSE and NOTICE are in different archive roots")
    return found


def docs_from_tar(path: Path) -> dict[str, bytes]:
    found: dict[str, bytes] = {}
    roots: dict[str, str] = {}
    seen: set[str] = set()
    with tarfile.open(path, "r:*") as archive:
        for info in archive:
            parts = checked_relative_entry(info.name)
            normalized = "/".join(parts)
            if normalized in seen:
                raise VerificationError(f"{path.name}: duplicate archive entry {info.name}")
            seen.add(normalized)
            if info.isdir():
                if info.size != 0:
                    raise VerificationError(f"{path.name}: invalid directory entry {info.name}")
                continue
            # Reject links, devices and FIFOs even when unrelated to LICENSE/NOTICE.
            if not info.isfile():
                raise VerificationError(f"{path.name}: non-regular archive entry {info.name}")
            name = legal_entry(parts)
            if name is None:
                continue
            if name in found:
                raise VerificationError(f"{path.name}: duplicate {name}")
            roots[name] = parts[0] if (len(parts) == 3 or (len(parts) == 2 and name in DOC_NAMES)) else ""
            if info.size > MAX_LEGAL_BYTES:
                raise VerificationError(f"{path.name}: {name} exceeds max size")
            stream = archive.extractfile(info)
            if stream is None:
                raise VerificationError(f"{path.name}: unreadable {name}")
            with stream:
                found[name] = stream.read(MAX_LEGAL_BYTES + 1)
    if len(set(roots.values())) > 1:
        raise VerificationError(f"{path.name}: LICENSE and NOTICE are in different archive roots")
    return found


def docs_from_archive(path: Path) -> dict[str, bytes]:
    if not path.is_file() or path.is_symlink():
        raise VerificationError(f"Archive missing, symlink, or not regular: {path}")
    if zipfile.is_zipfile(path):
        return docs_from_zip(path)
    if tarfile.is_tarfile(path):
        return docs_from_tar(path)
    raise VerificationError(f"Unsupported archive format: {path}")


def verify(root: Path, archives: list[Path], approved: dict[str, str], release_grade: bool,
           expected_archive_count: int | None = None) -> dict:
    if release_grade and not archives:
        raise VerificationError("Release-grade requires at least one archive")
    if expected_archive_count is not None and (expected_archive_count < 1 or len(archives) != expected_archive_count):
        raise VerificationError("Archive count differs from required release manifest count")
    if approved and set(approved) != set(DOC_NAMES):
        raise VerificationError("Pin either both LICENSE and NOTICE digests, or neither")
    for name, value in approved.items():
        if name not in DOC_NAMES or not SHA256_PATTERN.fullmatch(value):
            raise VerificationError(f"Invalid pinned SHA-256 for {name}")
    docs = checked_root_docs(root)
    for name, required in approved.items():
        if digest(docs[name]) != required.lower():
            raise VerificationError(f"{name}: differs from pinned SHA-256")
    if len({str(p.resolve()) for p in archives}) != len(archives):
        raise VerificationError("Same archive specified more than once")
    results = []
    for archive in archives:
        packaged = docs_from_archive(archive)
        expected = set(docs)
        if set(packaged) != expected:
            raise VerificationError(f"{archive.name}: missing root-level legal docs or conjunctive terms: "
                                    f"{sorted(expected - set(packaged))}")
        for name in docs:
            checked_document(packaged[name], name)
            if packaged[name] != docs[name]:
                raise VerificationError(f"{archive.name}: {name} differs byte-for-byte from repository")
        results.append({"path": str(archive), "sha256": digest_file(archive), "legal_docs_match": True})
    return {"verdict": "PACKAGE_CONSISTENCY_PASS", "release_grade": release_grade,
            "legal_review": "source/archive integrity verified; third-party attribution audit is separate",
            "legal_sha256": {name: digest(docs[name]) for name in docs},
            "archives": results}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path("."))
    parser.add_argument("--archive", type=Path, action="append", default=[])
    parser.add_argument("--release-grade", action="store_true")
    parser.add_argument("--expected-archive-count", type=int)
    parser.add_argument("--approved-license-sha256")
    parser.add_argument("--approved-notice-sha256")
    args = parser.parse_args(argv)
    approved = {}
    if args.approved_license_sha256:
        approved["LICENSE"] = args.approved_license_sha256
    if args.approved_notice_sha256:
        approved["NOTICE"] = args.approved_notice_sha256
    try:
        result = verify(args.root, args.archive, approved, args.release_grade, args.expected_archive_count)
        print(json.dumps(result, ensure_ascii=False, indent=2, sort_keys=True))
        return 0
    except (VerificationError, OSError, tarfile.TarError, zipfile.BadZipFile) as error:
        print(json.dumps({"verdict": "FAIL", "error": str(error)}, ensure_ascii=False), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())

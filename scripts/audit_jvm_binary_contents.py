#!/usr/bin/env python3
"""Inventory evidence from the *shipped* shaded JVM JAR, not license approval.

A lockfile or Maven tree describes inputs; shading and frontend bundling change
which resources ship. This tool records exact packaged resources for review,
without claiming that included (or absent) LICENSE files satisfy obligations.
"""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import re
import stat
import sys
import zipfile

from verify_jvm_rc_identity import JVM_RELEASE_VERSION_PATTERN

MAX_ENTRIES = 120_000
MAX_AUDIT_RESOURCES = 4_000
MAX_LEGAL_RESOURCE_BYTES = 2 * 1024 * 1024
MAX_TOTAL_LEGAL_BYTES = 32 * 1024 * 1024
MAX_FINGERPRINT_RESOURCE_BYTES = 128 * 1024 * 1024
MAX_TOTAL_FINGERPRINT_BYTES = 512 * 1024 * 1024
FINGERPRINT_CHUNK_BYTES = 1024 * 1024
MAX_INPUT_BYTES = 8 * 1024 * 1024
LEGAL_NAME = re.compile(r"^(?:license|notice|copying|copyright)(?:[._-].*)?$", re.I)
MAVEN_POM_PROPS = re.compile(r"^META-INF/maven/[^/]+/[^/]+/pom[.]properties$")
NATIVE_NAME = re.compile(r"[.](?:so(?:[.][0-9]+)*|dll|dylib|jnilib|node)$", re.I)
VERSION_FROM_NAME = re.compile(rf"^clever-core-({JVM_RELEASE_VERSION_PATTERN})\.jar$")


class EvidenceError(ValueError):
    """Missing, unsafe, or contradictory shipped-binary audit input."""


def file_digest(path: Path) -> str:
    result = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            result.update(chunk)
    return result.hexdigest()


def read_inventory(path: Path, expected_version: str) -> dict:
    if path.is_symlink() or not path.is_file() or path.stat().st_size > MAX_INPUT_BYTES:
        raise EvidenceError("Missing or oversized frozen third-party inventory")
    try:
        inventory = json.loads(path.read_text(encoding="utf-8"))
    except (UnicodeError, ValueError) as exc:
        raise EvidenceError("Malformed frozen third-party inventory") from exc
    if not isinstance(inventory, dict):
        raise EvidenceError("Third-party inventory must be a JSON object")
    if (inventory.get("format_version") != 1
            or inventory.get("verdict") != "INVENTORY_ONLY_NOT_LEGAL_APPROVAL"
            or inventory.get("project") != "icu.funkye.clever:clever-core:" + expected_version):
        raise EvidenceError("Third-party inventory does not match exact JVM candidate version")
    counts = inventory.get("counts")
    if (not isinstance(counts, dict)
            or type(counts.get("npm_lock_packages")) is not int or counts["npm_lock_packages"] < 1
            or type(counts.get("maven_runtime_resolved")) is not int
            or counts["maven_runtime_resolved"] < 1):
        raise EvidenceError("Third-party inventory lacks resolved Maven/npm evidence")
    return counts


def entry_name(name: str, is_directory: bool) -> str:
    # Neither ZIP extraction nor path normalization should be necessary for review.
    if (not name or name.startswith("/") or chr(92) in name or chr(0) in name
            or any(part in ("", ".", "..") for part in
                   (name[:-1] if is_directory and name.endswith("/") else name).split("/"))):
        raise EvidenceError("Unsafe or noncanonical shaded JAR entry: " + repr(name))
    if is_directory and not name.endswith("/"):
        raise EvidenceError("JAR directory must end in /: " + repr(name))
    if not is_directory and name.endswith("/"):
        raise EvidenceError("JAR file cannot end in /: " + repr(name))
    return name[:-1] if is_directory else name


def audit(jar: Path, inventory: Path) -> dict:
    if jar.is_symlink() or not jar.is_file():
        raise EvidenceError("Shaded JVM JAR missing or a symlink")
    matched = VERSION_FROM_NAME.fullmatch(jar.name)
    if matched is None:
        raise EvidenceError("Shaded JVM JAR filename must bind exact semver")
    version = matched.group(1)
    counts = read_inventory(inventory, version)
    entries_seen: set[str] = set()
    license_resources: list[dict] = []
    maven_properties: list[dict] = []
    native_libraries: list[dict] = []
    frontend_assets: list[dict] = []
    class_count = 0
    frontend_count = 0
    total_legal_bytes = 0
    total_fingerprint_bytes = 0
    try:
        with zipfile.ZipFile(jar) as archive:
            entries = archive.infolist()
            if not entries or len(entries) > MAX_ENTRIES:
                raise EvidenceError("Shaded JVM JAR missing or oversized entry catalog")
            for info in entries:
                filename = entry_name(info.filename, info.is_dir())
                if filename in entries_seen:
                    raise EvidenceError("Duplicate shaded JAR entry: " + filename)
                entries_seen.add(filename)
                kind = stat.S_IFMT((info.external_attr >> 16) & 0xFFFF)
                if kind not in (0, stat.S_IFREG, stat.S_IFDIR):
                    raise EvidenceError("Non-regular shaded JAR resource: " + filename)
                if (info.is_dir() and kind == stat.S_IFREG) or (
                        not info.is_dir() and kind == stat.S_IFDIR):
                    raise EvidenceError("JAR entry type mismatch: " + filename)
                if info.is_dir():
                    continue
                if info.file_size < 0:
                    raise EvidenceError("Negative JAR entry size")
                if filename.endswith(".class"):
                    class_count += 1

                # Record every shipped frontend asset, not just JS/CSS. Fonts,
                # SVGs, WASM, index.html and related files are binary inputs too.
                is_frontend = filename.startswith("static/")
                is_maven = bool(MAVEN_POM_PROPS.fullmatch(filename))
                is_native = filename.startswith("META-INF/native/") or bool(
                    NATIVE_NAME.search(filename))
                name = filename.rsplit("/", 1)[-1]
                is_license = bool(LEGAL_NAME.fullmatch(name)) or (
                    filename.lower().startswith(("meta-inf/license/", "meta-inf/licenses/"))
                )
                if is_frontend:
                    frontend_count += 1
                if is_license:
                    if info.file_size > MAX_LEGAL_RESOURCE_BYTES:
                        raise EvidenceError("Oversized embedded license-like resource: " + filename)
                    total_legal_bytes += info.file_size
                    if total_legal_bytes > MAX_TOTAL_LEGAL_BYTES:
                        raise EvidenceError("Excessive embedded license evidence bytes")

                # A full-JAR SHA ties down the archive, but legal reviewers
                # also need portable per-resource hashes to match native
                # binaries, Maven metadata and bundled fonts/assets to origins.
                # Stream and bound ZIP expansion instead of eager decompression.
                if is_frontend or is_maven or is_native or is_license:
                    if info.file_size > MAX_FINGERPRINT_RESOURCE_BYTES:
                        raise EvidenceError("Oversized reviewable JAR resource: " + filename)
                    total_fingerprint_bytes += info.file_size
                    if total_fingerprint_bytes > MAX_TOTAL_FINGERPRINT_BYTES:
                        raise EvidenceError("Excessive reviewable JAR resource bytes")
                    digest = hashlib.sha256()
                    consumed = 0
                    with archive.open(info) as stream:
                        for chunk in iter(lambda: stream.read(FINGERPRINT_CHUNK_BYTES), b""):
                            consumed += len(chunk)
                            if consumed > info.file_size:
                                raise EvidenceError("Expanded JAR resource exceeds ZIP size: " + filename)
                            digest.update(chunk)
                    if consumed != info.file_size:
                        raise EvidenceError("Reviewable JAR resource has wrong size: " + filename)
                    record = {"path": filename, "bytes": info.file_size,
                              "sha256": digest.hexdigest()}
                    if is_frontend:
                        frontend_assets.append(record)
                    if is_maven:
                        maven_properties.append(record)
                    if is_native:
                        native_libraries.append(record)
                    if is_license:
                        license_resources.append(record)
                if (len(license_resources) > MAX_AUDIT_RESOURCES
                        or len(native_libraries) > MAX_AUDIT_RESOURCES
                        or len(maven_properties) > MAX_AUDIT_RESOURCES
                        or len(frontend_assets) > MAX_AUDIT_RESOURCES):
                    raise EvidenceError("Too many reviewable shaded JAR resources")
    except (zipfile.BadZipFile, OSError, EOFError) as exc:
        raise EvidenceError("Shaded JVM JAR is unreadable or corrupt") from exc
    if ("static/index.html" not in entries_seen or class_count < 1):
        raise EvidenceError("Shaded JVM JAR missing executable classes or frontend")
    return {
        "format_version": 1,
        "verdict": "BINARY_CONTENT_EVIDENCE_ONLY_NOT_LEGAL_APPROVAL",
        "candidate_version": version,
        "shaded_jar": {"filename": jar.name, "sha256": file_digest(jar),
                       "bytes": jar.stat().st_size, "entries": len(entries_seen),
                       "class_count": class_count, "frontend_file_count": frontend_count},
        "frozen_maven_npm_inventory": {"sha256": file_digest(inventory),
                                       "maven_runtime_resolved": counts["maven_runtime_resolved"],
                                       "npm_lock_packages": counts["npm_lock_packages"]},
        "embedded_license_like_resources": sorted(license_resources, key=lambda x: x["path"]),
        "embedded_maven_properties": sorted(maven_properties, key=lambda x: x["path"]),
        "embedded_native_libraries": sorted(native_libraries, key=lambda x: x["path"]),
        "frontend_bundled_assets": sorted(frontend_assets, key=lambda x: x["path"]),
        "review_limits": [
            "The shaded ZIP overwrites/drops colliding metadata; absence of a license is not proof of no obligation.",
            "Maven pom.properties entries do not enumerate all shaded code or transitive dependencies.",
            "Per-file hashes cover every packaged static asset, Maven POM property and native/JNI resource.",
            "Frontend assets do not identify all npm source packages included by Vite.",
            "Human review of actual license texts, JNI libraries, notices and redistribution duties is required.",
        ],
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--inventory", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args(argv)
    try:
        result = audit(args.jar, args.inventory)
        if args.output.is_symlink() or args.output.exists() or not args.output.parent.is_dir():
            raise EvidenceError("Refusing to overwrite existing binary audit evidence")
        encoded = (json.dumps(result, sort_keys=True, indent=2, ensure_ascii=False) + "\n").encode("utf-8")
        with args.output.open("xb") as stream:
            stream.write(encoded)
        print("Shaded JVM content audit ONLY, not license approval: "
              + hashlib.sha256(encoded).hexdigest() + " (" + str(len(encoded)) + " bytes)")
        return 0
    except (EvidenceError, OSError, UnicodeError) as exc:
        print("Shaded JVM content audit FAILED: " + str(exc), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())

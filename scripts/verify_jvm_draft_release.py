#!/usr/bin/env python3
"""Verify SHA-bound JVM RC Draft Release assets independently of Actions storage."""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import re
import sys

from verify_jvm_rc_identity import JVM_RELEASE_VERSION_PATTERN
from verify_jvm_release_artifacts import JVM_DISTRIBUTION_PLATFORMS


class DraftReleaseError(ValueError):
    """Published, incorrectly tagged, missing, or corrupt RC draft evidence."""


def verify_draft_release(release: dict, tag_ref: dict, directory: Path,
                         *, sha: str, version: str,
                         expect_distribution: bool = False,
                         distribution_platform: str = "linux-amd64") -> None:
    if not re.fullmatch(r"[0-9a-f]{40}", sha):
        raise DraftReleaseError("invalid canonical SHA")
    if not re.fullmatch(JVM_RELEASE_VERSION_PATTERN, version):
        raise DraftReleaseError("invalid frozen Maven version")
    expected_tag = f"candidate-jvm-{version}-{sha}"
    if release.get("tag_name") != expected_tag:
        raise DraftReleaseError("draft release tag mismatch")
    if release.get("draft") is not True or release.get("prerelease") is not True:
        raise DraftReleaseError("JVM RC must remain an unpublished draft prerelease")
    obj = tag_ref.get("object")
    if (tag_ref.get("ref") != f"refs/tags/{expected_tag}"
            or not isinstance(obj, dict)
            or obj.get("type") != "commit" or obj.get("sha") != sha):
        raise DraftReleaseError("draft tag does not point to the exact canonical commit")

    expected = {f"clever-core-{version}.jar", "jvm-candidate.txt", "jvm-checksums.sha256"}
    if expect_distribution:
        if distribution_platform not in JVM_DISTRIBUTION_PLATFORMS:
            raise DraftReleaseError("unsupported JVM distribution platform")
        sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
        from distribution.package import archive_name
        expected.add(archive_name(version, "jvm", distribution_platform))
    if not directory.is_dir():
        raise DraftReleaseError("draft asset directory is missing")
    disk_files = {entry.name for entry in directory.iterdir()}
    if disk_files != expected:
        raise DraftReleaseError("draft asset set differs from the exact JVM RC manifest")
    assets = release.get("assets")
    if not isinstance(assets, list) or len(assets) != len(expected):
        raise DraftReleaseError("draft release asset inventory mismatch")
    matched: set[str] = set()
    for asset in assets:
        if not isinstance(asset, dict):
            raise DraftReleaseError("invalid draft release asset metadata")
        name = asset.get("name")
        if not isinstance(name, str) or name not in expected or name in matched:
            raise DraftReleaseError("unexpected or duplicate draft release asset")
        matched.add(name)
        file = directory / name
        if file.is_symlink() or not file.is_file():
            raise DraftReleaseError(f"draft release asset must be a regular file: {name}")
        if asset.get("state") != "uploaded" or asset.get("size") != file.stat().st_size:
            raise DraftReleaseError(f"draft release asset state or size mismatch: {name}")
        with file.open("rb") as stream:
            actual_digest = hashlib.file_digest(stream, "sha256").hexdigest()
        if asset.get("digest") != f"sha256:{actual_digest}":
            raise DraftReleaseError(f"draft release SHA-256 mismatch: {name}")
    if matched != expected:
        raise DraftReleaseError("draft release is missing expected JVM RC files")


def no_duplicate_fields(pairs: list[tuple[str, object]]) -> dict:
    result = {}
    for name, value in pairs:
        if name in result:
            raise DraftReleaseError(f"duplicate release metadata key: {name}")
        result[name] = value
    return result


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--release-json", type=Path, required=True)
    parser.add_argument("--tag-ref-json", type=Path, required=True)
    parser.add_argument("--artifacts", type=Path, required=True)
    parser.add_argument("--sha", required=True)
    parser.add_argument("--version", required=True)
    parser.add_argument("--expect-distribution", action="store_true")
    parser.add_argument("--distribution-platform", choices=JVM_DISTRIBUTION_PLATFORMS,
                        default="linux-amd64")
    args = parser.parse_args()
    try:
        release = json.loads(args.release_json.read_text(), object_pairs_hook=no_duplicate_fields)
        tag_ref = json.loads(args.tag_ref_json.read_text(), object_pairs_hook=no_duplicate_fields)
        if not isinstance(release, dict) or not isinstance(tag_ref, dict):
            raise DraftReleaseError("invalid draft release API response")
        verify_draft_release(release, tag_ref, args.artifacts,
                             sha=args.sha, version=args.version,
                             expect_distribution=args.expect_distribution,
                             distribution_platform=args.distribution_platform)
    except (DraftReleaseError, OSError, ValueError) as exc:
        print(f"JVM draft Release verification FAILED: {exc}", file=sys.stderr)
        return 1
    print(f"JVM draft Release verification PASSED: {args.sha}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

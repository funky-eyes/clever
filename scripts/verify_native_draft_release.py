#!/usr/bin/env python3
"""Verify immutable Native RC draft release inventory and SHA-256 assets."""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import re
import sys

from verify_jvm_draft_release import no_duplicate_fields


class NativeDraftError(ValueError):
    """Native and JVM packages do not match one unpublished exact candidate."""


def verify_native_draft(release: dict, tag_ref: dict, directory: Path,
                        *, version: str, sha: str) -> None:
    if not re.fullmatch(r"[0-9a-f]{40}", sha):
        raise NativeDraftError("invalid candidate SHA")
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version):
        raise NativeDraftError("invalid candidate version")
    tag = f"candidate-aot-{version}-{sha}"
    if release.get("tag_name") != tag:
        raise NativeDraftError("native draft release has wrong tag")
    if release.get("draft") is not True or release.get("prerelease") is not True:
        raise NativeDraftError("native candidate must remain unpublished DRAFT prerelease")
    obj = tag_ref.get("object")
    if (tag_ref.get("ref") != "refs/tags/" + tag or not isinstance(obj, dict)
            or obj.get("type") != "commit" or obj.get("sha") != sha):
        raise NativeDraftError("native candidate tag is not the exact Git commit")

    files = {
        f"clever-core-{version}.jar",
        f"clever-{version}-linux-amd64.tar.gz",
        "release-candidate.txt",
        "release-checksums.sha256",
        f"clever-{version}-jvm-linux-amd64.tar.gz",
        f"clever-{version}-aot-linux-amd64.tar.gz",
    }
    if not directory.is_dir() or {p.name for p in directory.iterdir()} != files:
        raise NativeDraftError("native candidate local asset inventory mismatch")
    assets = release.get("assets")
    if not isinstance(assets, list) or len(assets) != len(files):
        raise NativeDraftError("native candidate must have exactly six uploaded assets")
    found = set()
    for asset in assets:
        if not isinstance(asset, dict):
            raise NativeDraftError("invalid native release asset metadata")
        name = asset.get("name")
        if not isinstance(name, str) or name not in files or name in found:
            raise NativeDraftError("duplicate, unexpected or invalid native candidate asset")
        found.add(name)
        path = directory / name
        if path.is_symlink() or not path.is_file():
            raise NativeDraftError("native candidate asset must be a regular file")
        if asset.get("state") != "uploaded" or asset.get("size") != path.stat().st_size:
            raise NativeDraftError(f"native candidate asset state/size mismatch: {name}")
        with path.open("rb") as stream:
            actual = hashlib.file_digest(stream, "sha256").hexdigest()
        if asset.get("digest") != "sha256:" + actual:
            raise NativeDraftError(f"native candidate asset SHA-256 mismatch: {name}")
    if found != files:
        raise NativeDraftError("native candidate missing required assets")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--release-json", type=Path, required=True)
    parser.add_argument("--tag-ref-json", type=Path, required=True)
    parser.add_argument("--artifacts", type=Path, required=True)
    parser.add_argument("--sha", required=True)
    parser.add_argument("--version", required=True)
    args = parser.parse_args()
    try:
        release = json.loads(args.release_json.read_text(), object_pairs_hook=no_duplicate_fields)
        ref = json.loads(args.tag_ref_json.read_text(), object_pairs_hook=no_duplicate_fields)
        if not isinstance(release, dict) or not isinstance(ref, dict):
            raise NativeDraftError("invalid GitHub release/ref JSON")
        verify_native_draft(release, ref, args.artifacts,
                            sha=args.sha, version=args.version)
    except (NativeDraftError, OSError, ValueError) as exc:
        print(f"Native RC draft verification FAILED: {exc}", file=sys.stderr)
        return 1
    print(f"Native RC draft verification PASSED: {args.sha}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

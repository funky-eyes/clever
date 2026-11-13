#!/usr/bin/env python3
"""Turn actual Maven Shade resource-collision warnings into review evidence.

The scanner records build-log WARNINGS, not a complete inventory of source
JAR resources: Maven Shade may abbreviate listings with '- N more...'.
A collision, including a byte-identical file, must be reviewed separately.
This report is NEVER a license/NOTICE approval or a reason to publish GA.
"""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import re
import sys
import zipfile

MAX_LOG_BYTES = 24 * 1024 * 1024
MAX_GROUPS = 400
MAX_RESOURCE_COUNT = 20_000
MAX_SOURCE_COUNT = 300
MAX_PATH_LENGTH = 1024
MAX_JAR_ENTRIES = 120_000
MAX_LEGAL_ENTRY_BYTES = 2 * 1024 * 1024
MAX_LEGAL_REVIEW_BYTES = 32 * 1024 * 1024
SHA_PATTERN = re.compile(r"^[0-9a-f]{40}$")
JAR_PATTERN = re.compile(r"^clever-core-[0-9]+\.[0-9]+\.[0-9]+\.jar$")
SHADE_START = re.compile(r"--- shade:[0-9][^\s]*:shade\b[^\n]* @ clever-core ---\s*$")
ANY_SHADE_START = re.compile(r"--- shade:[0-9][^\s]*:shade\b")
SHADE_FINISHED = "Replacing original artifact with shaded artifact"
HEADER = re.compile(r"^(.*?) define ([1-9][0-9]*) overlapping resources?:\s*$")
ITEM = re.compile(r"^-\s+(.+?)\s*$")
MORE = re.compile(r"^([1-9][0-9]*) more\.\.\.$")
LEGAL_RESOURCE = re.compile(r"(?:^|/)(?:license|notice|copying|copyright)(?:$|[._/-])", re.I)


class ShadeEvidenceError(ValueError):
    """The package output cannot support a trustworthy Shade audit."""


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as reader:
        for block in iter(lambda: reader.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def checked_log(log: Path) -> str:
    if log.is_symlink() or not log.is_file() or log.stat().st_size > MAX_LOG_BYTES:
        raise ShadeEvidenceError("Missing, symlinked or oversized Maven package log")
    try:
        return log.read_text(encoding="utf-8")
    except UnicodeError as exc:
        raise ShadeEvidenceError("Maven package log must be UTF-8") from exc


def warning_message(line: str) -> str | None:
    # Accept raw 'mvn -B' output and GitHub's timestamp-prefixed job logs.
    marker = "[WARNING]"
    pos = line.find(marker)
    if pos < 0:
        return None
    return line[pos + len(marker):].strip()


def parse_warnings(log: str) -> list[dict]:
    lines = log.splitlines()
    # The full Maven reactor log can contain unrelated plugin/module warnings.
    # Only the singular clever-core shade execution corresponds to the JAR
    # passed to audit(). Never attach another module's license collision to it.
    starts = [i for i, line in enumerate(lines) if SHADE_START.search(line)]
    if not starts:
        raise ShadeEvidenceError("Maven Shade did not complete an executable shaded JAR")
    if len(starts) != 1:
        raise ShadeEvidenceError("Expected exactly one clever-core Maven Shade execution")
    start = starts[0]
    end = next((i for i in range(start + 1, len(lines))
                if SHADE_FINISHED in lines[i]), None)
    if end is None or any(ANY_SHADE_START.search(line) for line in lines[start + 1:end]):
        raise ShadeEvidenceError("Maven Shade did not complete an executable shaded JAR")
    results: list[dict] = []
    current: dict | None = None

    def finish() -> None:
        nonlocal current
        if current is None:
            return
        actual = len(current["listed_paths"]) + current["unlisted_count"]
        if actual != current["reported_path_count"]:
            raise ShadeEvidenceError("Truncated or inconsistent Maven Shade overlap group")
        if len(results) >= MAX_GROUPS:
            raise ShadeEvidenceError("Too many Maven Shade overlap groups")
        current["listed_paths"].sort()
        current["sources"].sort()
        current["legal_notice_collision"] = any(
            LEGAL_RESOURCE.search(name) for name in current["listed_paths"]
        )
        current["listing_incomplete"] = current["unlisted_count"] > 0
        results.append(current)
        current = None

    for line in lines[start + 1:end]:
        message = warning_message(line)
        if message is None:
            finish()
            continue
        header = HEADER.fullmatch(message)
        if header is None and "overlapping resource" in message:
            raise ShadeEvidenceError("Unrecognized Maven Shade resource-collision warning")
        if header:
            finish()
            raw_sources, count = header.groups()
            sources = [x.strip() for x in raw_sources.split(", ")]
            if (len(sources) < 2 or len(sources) > MAX_SOURCE_COUNT
                    or len(sources) != len(set(sources))
                    or any(not s.endswith(".jar") or "/" in s or chr(92) in s
                           or len(s) > 256 for s in sources)):
                raise ShadeEvidenceError("Invalid overlapping Maven artifact origins")
            quantity = int(count)
            if quantity > MAX_RESOURCE_COUNT:
                raise ShadeEvidenceError("Excessively large Maven Shade overlap group")
            current = {"sources": sources, "reported_path_count": quantity,
                       "listed_paths": [], "unlisted_count": 0}
            continue
        if current is None:
            continue
        item = ITEM.fullmatch(message)
        if item is None:
            finish()
            continue
        value = item.group(1)
        extra = MORE.fullmatch(value)
        if extra is not None:
            if current["unlisted_count"] != 0:
                raise ShadeEvidenceError("Duplicate Maven Shade abbreviation")
            current["unlisted_count"] = int(extra.group(1))
            continue
        if (not value or len(value) > MAX_PATH_LENGTH or value.startswith("/")
                or chr(92) in value or chr(0) in value
                or any(part in ("", ".", "..") for part in value.split("/"))
                or value in current["listed_paths"]):
            raise ShadeEvidenceError("Unsafe or duplicate Maven Shade resource path")
        current["listed_paths"].append(value)
    finish()
    return sorted(results, key=lambda obj: (obj["listed_paths"], obj["sources"]))


def observe_shaded_resources(jar: Path, groups: list[dict]) -> dict[str, int]:
    """Link each *visible* collision path to its survivor in the shaded JAR.

    Presence does NOT establish the original owning dependency or the
    sufficiency of a retained LICENSE/NOTICE. Omitted log paths remain unknown.
    The surviving content hash is recorded only for legal-notice-like resources.
    """
    observed: dict[str, dict] = {}
    total_legal_bytes = 0
    try:
        with zipfile.ZipFile(jar) as archive:
            entries = archive.infolist()
            if not entries or len(entries) > MAX_JAR_ENTRIES:
                raise ShadeEvidenceError("Invalid shaded JAR resource inventory")
            entry_by_name = {}
            for info in entries:
                if info.filename in entry_by_name:
                    raise ShadeEvidenceError("Duplicate resource in shaded JAR: " + info.filename)
                entry_by_name[info.filename] = info

            for group in groups:
                group_observations = []
                for path in group["listed_paths"]:
                    if path not in observed:
                        info = entry_by_name.get(path)
                        if info is not None and info.is_dir():
                            raise ShadeEvidenceError("Collision resource maps to a JAR directory: " + path)
                        is_legal = bool(LEGAL_RESOURCE.search(path))
                        record = {
                            "path": path,
                            "legal_notice_like": is_legal,
                            "present_in_shaded_jar": info is not None,
                        }
                        if info is not None and is_legal:
                            if info.file_size > MAX_LEGAL_ENTRY_BYTES:
                                raise ShadeEvidenceError("Oversized surviving legal resource: " + path)
                            total_legal_bytes += info.file_size
                            if total_legal_bytes > MAX_LEGAL_REVIEW_BYTES:
                                raise ShadeEvidenceError("Excessive surviving legal resource bytes")
                            with archive.open(info) as stream:
                                content = stream.read(MAX_LEGAL_ENTRY_BYTES + 1)
                            if len(content) != info.file_size:
                                raise ShadeEvidenceError("Surviving legal resource is truncated: " + path)
                            record["surviving_sha256"] = hashlib.sha256(content).hexdigest()
                        observed[path] = record
                    group_observations.append(observed[path].copy())
                group["shaded_jar_observations"] = group_observations
    except (zipfile.BadZipFile, OSError, EOFError, RuntimeError) as exc:
        raise ShadeEvidenceError("Cannot inspect shaded JAR collision survivors") from exc

    per_group = [p for group in groups for p in group["shaded_jar_observations"]]
    return {
        "visible_paths_present_in_shaded_jar": sum(p["present_in_shaded_jar"] for p in per_group),
        "visible_paths_missing_from_shaded_jar": sum(not p["present_in_shaded_jar"] for p in per_group),
        "visible_legal_paths_present_in_shaded_jar": sum(
            p["legal_notice_like"] and p["present_in_shaded_jar"] for p in per_group
        ),
        "visible_legal_paths_missing_from_shaded_jar": sum(
            p["legal_notice_like"] and not p["present_in_shaded_jar"] for p in per_group
        ),
        "groups_with_missing_visible_legal_paths": sum(
            any(p["legal_notice_like"] and not p["present_in_shaded_jar"]
                for p in group["shaded_jar_observations"]) for group in groups
        ),
    }


def audit(log: Path, jar: Path, candidate_sha: str) -> dict:
    if not SHA_PATTERN.fullmatch(candidate_sha):
        raise ShadeEvidenceError("Missing exact lowercase candidate SHA")
    if jar.is_symlink() or not jar.is_file() or not JAR_PATTERN.fullmatch(jar.name):
        raise ShadeEvidenceError("Expected exact-version shaded JVM artifact")
    raw = checked_log(log)
    groups = parse_warnings(raw)
    total_listed = sum(len(g["listed_paths"]) for g in groups)
    total_missing = sum(g["unlisted_count"] for g in groups)
    legal_groups = sum(bool(g["legal_notice_collision"]) for g in groups)
    survivor_summary = observe_shaded_resources(jar, groups)
    return {
        "format_version": 1,
        "verdict": "SHADE_RESOURCE_COLLISIONS_REVIEW_REQUIRED_NOT_LEGAL_APPROVAL",
        "candidate_sha": candidate_sha,
        "shaded_jar": {"filename": jar.name, "sha256": sha256_file(jar)},
        "maven_package_log_sha256": sha256_file(log),
        "summary": {
            "overlap_groups": len(groups),
            "listed_resource_paths": total_listed,
            "unlisted_paths_due_to_maven_abbreviation": total_missing,
            "groups_with_visible_legal_notice_paths": legal_groups,
            "groups_with_incomplete_listings": sum(g["listing_incomplete"] for g in groups),
            **survivor_summary,
        },
        "groups": groups,
        "limitations": [
            "Maven Shade abbreviates some resource listings; unlisted paths are not assumed safe.",
            "This is a warning-derived collision inventory, not a list of every packaged dependency.",
            "Identically named licenses/notices may contain distinct legal terms or acknowledgements.",
            "A retained resource is not attributed to any specific original source JAR.",
            "Missing paths reflect the final JAR only; omitted Shade warning paths remain unknown.",
            "Survivor counts are per collision-group listing, not unique resource paths.",
            "The submitted build log is not redistributed; reviewers need original dependency license files.",
            "A successful scan is not proof of license compliance or permission to publish.",
        ],
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--build-log", type=Path, required=True)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--candidate-sha", required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args(argv)
    try:
        result = audit(args.build_log, args.jar, args.candidate_sha)
        if args.output.is_symlink() or args.output.exists() or not args.output.parent.is_dir():
            raise ShadeEvidenceError("Refusing to overwrite Maven Shade review evidence")
        output = (json.dumps(result, sort_keys=True, indent=2, ensure_ascii=False)
                  + "\n").encode("utf-8")
        with args.output.open("xb") as writer:
            writer.write(output)
        print("Maven Shade overlap evidence ONLY, not license approval: "
              + hashlib.sha256(output).hexdigest()
              + f"; visible legal collision groups={result['summary']['groups_with_visible_legal_notice_paths']}"
              + f"; omitted paths={result['summary']['unlisted_paths_due_to_maven_abbreviation']}")
        return 0
    except (OSError, UnicodeError, ShadeEvidenceError) as exc:
        print("Maven Shade overlap audit FAILED: " + str(exc), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())

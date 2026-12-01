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

from verify_jvm_rc_identity import JVM_RELEASE_VERSION_PATTERN, STABLE_RELEASE_VERSION_PATTERN

MAX_LOG_BYTES = 24 * 1024 * 1024
MAX_INVENTORY_BYTES = 8 * 1024 * 1024
MAX_GROUPS = 400
MAX_RESOURCE_COUNT = 20_000
MAX_SOURCE_COUNT = 300
MAX_PATH_LENGTH = 1024
MAX_JAR_ENTRIES = 120_000
MAX_LEGAL_ENTRY_BYTES = 2 * 1024 * 1024
MAX_LEGAL_REVIEW_BYTES = 32 * 1024 * 1024
SHA_PATTERN = re.compile(r"^[0-9a-f]{40}$")
JAR_PATTERN = re.compile(
    rf"^clever-core-(?:{JVM_RELEASE_VERSION_PATTERN}|{STABLE_RELEASE_VERSION_PATTERN}-SNAPSHOT)\.jar$"
)
SHADE_START = re.compile(r"--- shade:[0-9][^\s]*:shade\b[^\n]* @ clever-core ---\s*$")
ANY_SHADE_START = re.compile(r"--- shade:[0-9][^\s]*:shade\b")
SHADE_FINISHED = "Replacing original artifact with shaded artifact"
HEADER = re.compile(r"^(.*?) define ([1-9][0-9]*) overlapping resources?:\s*$")
ITEM = re.compile(r"^-\s+(.+?)\s*$")
MORE = re.compile(r"^([1-9][0-9]*) more\.\.\.$")
LEGAL_RESOURCE = re.compile(r"(?:^|/)(?:license|notice|copying|copyright|dependencies|third[-_]party)(?:$|[._/-])|^META-INF/licenses?/", re.I)
DIGEST_PATTERN = re.compile(r"^[0-9a-f]{64}$")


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


def reconcile_original_license_sources(groups: list[dict], inventory: Path,
                                       candidate_version: str) -> dict[str, int]:
    """Compare visible collision survivors with EACH original Maven input JAR.

    A path surviving Shade may preserve one source and discard another. The
    result lists both outcomes; it never claims that retained bytes satisfy
    redistribution duties or that truncated Shade warnings are complete.
    """
    if (inventory.is_symlink() or not inventory.is_file()
            or inventory.stat().st_size > MAX_INVENTORY_BYTES):
        raise ShadeEvidenceError("Missing, symlinked, or oversized original Maven license inventory")
    try:
        data = json.loads(inventory.read_text(encoding="utf-8"))
    except (UnicodeError, ValueError) as exc:
        raise ShadeEvidenceError("Malformed original Maven license inventory") from exc
    if (not isinstance(data, dict) or data.get("format_version") != 1
            or data.get("project") != "icu.funkye.clever:clever-core:" + candidate_version
            or data.get("verdict") != "INVENTORY_ONLY_NOT_LEGAL_APPROVAL"
            or not isinstance(data.get("maven"), dict)):
        raise ShadeEvidenceError("Original Maven license inventory is not this JVM candidate")
    origins = data["maven"].get("original_license_sources")
    if not isinstance(origins, list) or not origins or len(origins) > 4000:
        raise ShadeEvidenceError("Missing original Maven runtime source records")
    jars: dict[str, list[dict]] = {}
    for source in origins:
        if not isinstance(source, dict):
            raise ShadeEvidenceError("Invalid original Maven runtime source record")
        group, name, version = (source.get("group"), source.get("name"), source.get("version"))
        classifier = source.get("classifier")
        if (not all(isinstance(v, str) and v and re.fullmatch(r"[A-Za-z0-9_.+-]+", v)
                    for v in (group, name, version))
                or not isinstance(classifier, str)
                or (classifier and not re.fullmatch(r"[A-Za-z0-9_.-]+", classifier))):
            raise ShadeEvidenceError("Invalid original Maven runtime source identity")
        if source.get("type") != "jar":
            continue
        metadata = source.get("jar")
        paths = source.get("original_legal_resources")
        if (not isinstance(metadata, dict)
                or not DIGEST_PATTERN.fullmatch(str(metadata.get("sha256")))
                or not isinstance(paths, list) or len(paths) > MAX_RESOURCE_COUNT):
            raise ShadeEvidenceError("Missing original runtime JAR legal fingerprints")
        by_path = {}
        for item in paths:
            if not isinstance(item, dict):
                raise ShadeEvidenceError("Malformed original runtime JAR legal resource")
            path, fingerprint, size = item.get("path"), item.get("sha256"), item.get("bytes")
            if (not isinstance(path, str) or not LEGAL_RESOURCE.search(path)
                    or not path or path.startswith("/") or chr(92) in path
                    or any(p in ("", ".", "..") for p in path.split("/"))
                    or path in by_path or not DIGEST_PATTERN.fullmatch(str(fingerprint))
                    or type(size) is not int or size < 0 or size > MAX_LEGAL_ENTRY_BYTES):
                raise ShadeEvidenceError("Invalid original runtime JAR legal fingerprint")
            by_path[path] = (fingerprint, size)
        filename = name + "-" + version + ("-" + classifier if classifier else "") + ".jar"
        jars.setdefault(filename, []).append({
            "coordinate": group + ":" + name + ":" + version
                          + (":" + classifier if classifier else ""),
            "paths": by_path,
        })

    counts = {"original_exact": 0, "original_changed": 0, "original_missing": 0,
              "original_unmapped": 0, "original_path_unrecorded": 0}
    for collision in groups:
        for observation in collision["shaded_jar_observations"]:
            if not observation["legal_notice_like"]:
                continue
            comparisons = []
            for source_name in collision["sources"]:
                candidates = jars.get(source_name, [])
                if len(candidates) != 1:
                    state = "ambiguous_source_jar" if candidates else "unmapped_source_jar"
                    comparisons.append({"source_jar": source_name, "state": state})
                    counts["original_unmapped"] += 1
                    continue
                origin = candidates[0]
                fingerprint = origin["paths"].get(observation["path"])
                if fingerprint is None:
                    comparisons.append({
                        "source_jar": source_name, "coordinate": origin["coordinate"],
                        "state": "path_not_recorded_in_source"})
                    counts["original_path_unrecorded"] += 1
                    continue
                source_sha, source_size = fingerprint
                if not observation["present_in_shaded_jar"]:
                    state = "missing_from_shaded_jar"
                    counts["original_missing"] += 1
                elif observation["surviving_sha256"] == source_sha:
                    state = "retained_exact_original"
                    counts["original_exact"] += 1
                else:
                    state = "different_from_surviving_bytes"
                    counts["original_changed"] += 1
                comparisons.append({
                    "source_jar": source_name, "coordinate": origin["coordinate"],
                    "state": state, "original_sha256": source_sha,
                    "original_bytes": source_size,
                })
            observation["original_source_comparisons"] = comparisons
    return counts


def audit(log: Path, jar: Path, candidate_sha: str,
          original_inventory: Path | None = None) -> dict:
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
    original_summary = None
    if original_inventory is not None:
        version = jar.name.removeprefix("clever-core-").removesuffix(".jar")
        original_summary = reconcile_original_license_sources(
            groups, original_inventory, version)
    report = {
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
            **(original_summary or {}),
        },
        "groups": groups,
        "limitations": [
            "Maven Shade abbreviates some resource listings; unlisted paths are not assumed safe.",
            "This is a warning-derived collision inventory, not a list of every packaged dependency.",
            "Identically named licenses/notices may contain distinct legal terms or acknowledgements.",
            "A matching source SHA indicates equal bytes only, not completed notice obligations.",
            "A surviving path may retain one source while replacing another source with different text.",
            "Missing paths reflect the final JAR only; omitted Shade warning paths remain unknown.",
            "Survivor counts are per collision-group listing, not unique resource paths.",
            "The submitted build log is not redistributed; reviewers need original dependency license files.",
            "A successful scan is not proof of license compliance or permission to publish.",
        ],
    }
    if original_inventory is not None:
        report["original_maven_inventory_sha256"] = sha256_file(original_inventory)
    return report


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--build-log", type=Path, required=True)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--candidate-sha", required=True)
    parser.add_argument("--inventory", type=Path,
                        help="Resolved original Maven POM/JAR license fingerprints")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args(argv)
    try:
        result = audit(args.build_log, args.jar, args.candidate_sha, args.inventory)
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
        if args.inventory is not None:
            # Actual upstream legal inputs require concrete review; the archived
            # full report remains authoritative. Only print bounded path-level
            # findings in CI to drive attribution work, never full legal texts.
            counts = {key: result["summary"][key] for key in
                      ("original_exact", "original_changed", "original_missing",
                       "original_unmapped", "original_path_unrecorded")}
            print("SHADE_LEGAL_ORIGIN_SUMMARY " + json.dumps(
                counts, sort_keys=True, ensure_ascii=True))
            findings = set()
            for group in result["groups"]:
                for observation in group["shaded_jar_observations"]:
                    for source in observation.get("original_source_comparisons", []):
                        if source["state"] != "retained_exact_original":
                            findings.add((observation["path"], source["source_jar"],
                                          source["state"]))
            ordered = sorted(findings)
            for path, jar_name, state in ordered[:40]:
                print("SHADE_LEGAL_REVIEW " + json.dumps(
                    {"path": path, "source_jar": jar_name, "state": state},
                    sort_keys=True, ensure_ascii=True))
            if len(ordered) > 40:
                print(f"SHADE_LEGAL_REVIEW omitted_additional_findings={len(ordered) - 40}; "
                      "see the exact-SHA JSON audit report")
        return 0
    except (OSError, UnicodeError, ShadeEvidenceError) as exc:
        print("Maven Shade overlap audit FAILED: " + str(exc), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())

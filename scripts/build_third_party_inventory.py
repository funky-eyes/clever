#!/usr/bin/env python3
"""Reproducible dependency inventory for review, NOT a legal license approval.

The npm lockfile covers all installed frontend packages (including build tools),
not an assertion that every package is emitted into the browser bundle. Maven
POM declarations are not a complete transitive graph. Pass the optional JSON
output of maven-dependency-plugin:tree to inventory resolved runtime artifacts.
Even with that tree, legal attribution and embedded code review remain manual.
"""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import re
import sys
import zipfile
import stat
from urllib.parse import urlsplit
import xml.etree.ElementTree as ET

MAX_SOURCE_BYTES = 8 * 1024 * 1024
MAVEN_NAME = re.compile(r"^[A-Za-z0-9_.-]+$")
MAVEN_VERSION = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.+-]*$")
ORIGINAL_LEGAL = re.compile(r"(?:^|/)(?:LICENSE|NOTICE|COPYING|COPYRIGHT|DEPENDENCIES|THIRD[-_]PARTY)(?:$|[._/-])|^META-INF/LICENSES?/", re.I)
MAX_ORIGINAL_JAR_ENTRIES = 120_000
MAX_ORIGINAL_JAR_BYTES = 256 * 1024 * 1024
MAX_ORIGINAL_LEGAL_BYTES = 2 * 1024 * 1024
MAX_TOTAL_ORIGINAL_LEGAL_BYTES = 64 * 1024 * 1024
LOCK_INTEGRITY = re.compile(r"^sha(?:512|384|256)-[A-Za-z0-9+/]+={0,2}$")
NS = {"m": "http://maven.apache.org/POM/4.0.0"}


class InventoryError(ValueError):
    """Untrustworthy, incomplete or unexpectedly changed dependency evidence."""


def load_bytes(path: Path) -> bytes:
    if path.is_symlink() or not path.is_file() or path.stat().st_size > MAX_SOURCE_BYTES:
        raise InventoryError(f"Missing, symlink or oversized evidence source: {path.name}")
    return path.read_bytes()


def unique_mapping(pairs: list[tuple[str, object]]) -> dict:
    result = {}
    for key, value in pairs:
        if key in result:
            raise InventoryError("Duplicate JSON field in dependency evidence: " + key)
        result[key] = value
    return result


def read_json(path: Path):
    def reject_constant(value: str):
        raise InventoryError("Non-finite number in dependency evidence: " + value)

    try:
        return json.loads(load_bytes(path).decode("utf-8"), object_pairs_hook=unique_mapping,
                          parse_constant=reject_constant)
    except (ValueError, UnicodeError) as exc:
        if isinstance(exc, InventoryError):
            raise
        raise InventoryError("Invalid JSON dependency evidence: " + path.name) from exc


def read_pom(path: Path, *, allow_unqualified: bool = False):
    content = load_bytes(path)
    if b"<!DOCTYPE" in content.upper() or b"<!ENTITY" in content.upper():
        raise InventoryError("External entities are not permitted in Maven evidence")
    try:
        root = ET.fromstring(content)
    except ET.ParseError as exc:
        raise InventoryError("Invalid Maven POM: " + path.name) from exc
    if root.tag != "{" + NS["m"] + "}project" and not (allow_unqualified and root.tag == "project"):
        raise InventoryError("Invalid Maven namespace: " + path.name)
    return root


def get_text(node, tag: str, *, required: bool = False) -> str | None:
    value = node.findtext("m:" + tag, namespaces=NS)
    if value is not None:
        value = value.strip()
    if required and not value:
        raise InventoryError("Missing Maven field: " + tag)
    return value or None


def maven_declarations(root: Path) -> tuple[str, list[dict], dict[str, str]]:
    parent = read_pom(root / "pom.xml")
    properties = {}
    props = parent.find("m:properties", NS)
    if props is None:
        raise InventoryError("Maven release properties missing")
    for item in props:
        key = item.tag.removeprefix("{" + NS["m"] + "}")
        if key in properties:
            raise InventoryError("Conflicting Maven property " + key)
        properties[key] = (item.text or "").strip()

    def resolve(raw: str | None) -> str:
        if not raw:
            raise InventoryError("Unresolved Maven version")
        match = re.fullmatch(r"\$\{([A-Za-z0-9_.-]+)\}", raw)
        value = properties.get(match.group(1)) if match else raw
        if not value or not MAVEN_VERSION.fullmatch(value):
            raise InventoryError("Unresolved Maven version " + raw)
        return value

    version = resolve(get_text(parent, "version", required=True))
    if "project.version" in properties:
        raise InventoryError("Conflicting Maven property project.version")
    properties["project.version"] = version

    bom = read_pom(root / "dependencies/pom.xml")
    managed = {}
    for dep in bom.findall("m:dependencyManagement/m:dependencies/m:dependency", NS):
        group, artifact = get_text(dep, "groupId", required=True), get_text(dep, "artifactId", required=True)
        key = (group, artifact)
        if key in managed:
            raise InventoryError("Duplicate BOM coordinate " + ":".join(key))
        managed[key] = resolve(get_text(dep, "version", required=True))

    core = read_pom(root / "core/pom.xml")
    core_parent = core.find("m:parent", NS)
    core_revision = core.findtext("m:properties/m:revision", namespaces=NS)
    if (get_text(core, "artifactId") != "clever-core"
            or (core_revision is not None and resolve(core_revision.strip()) != version)
            or resolve(get_text(core_parent, "version", required=True)) != version):
        raise InventoryError("Core POM does not belong to frozen release")
    deps = list(core.findall("m:dependencies/m:dependency", NS))
    linux = core.find("m:profiles/m:profile[m:id='linux-native-transports']", NS)
    if linux is None:
        raise InventoryError("Linux runtime native-transport dependencies missing")
    deps.extend(linux.findall("m:dependencies/m:dependency", NS))
    declared = {}
    for dep in deps:
        group = get_text(dep, "groupId", required=True)
        artifact = get_text(dep, "artifactId", required=True)
        scope = get_text(dep, "scope") or "compile"
        if scope in ("provided", "test"):
            continue
        if scope not in ("compile", "runtime"):
            raise InventoryError("Unexpected runtime Maven dependency scope: " + scope)
        classifier = get_text(dep, "classifier") or ""
        if not MAVEN_NAME.fullmatch(group) or not MAVEN_NAME.fullmatch(artifact) or (classifier and not MAVEN_NAME.fullmatch(classifier)):
            raise InventoryError("Malformed Maven runtime dependency identity")
        resolved = resolve(get_text(dep, "version") or managed.get((group, artifact)))
        key = (group, artifact, "jar", classifier)
        if key in declared:
            raise InventoryError("Duplicate Maven direct runtime dependency")
        declared[key] = {"group": group, "name": artifact, "version": resolved,
                         "type": "jar", "classifier": classifier, "scope": scope}
    return version, sorted(declared.values(), key=lambda p: (p["group"], p["name"], p["classifier"])), properties


def npm_inventory(root: Path) -> tuple[list[dict], dict]:
    package = read_json(root / "console/src/main/frontend/package.json")
    lock = read_json(root / "console/src/main/frontend/package-lock.json")
    if not isinstance(package, dict) or not isinstance(lock, dict) or lock.get("lockfileVersion") != 3:
        raise InventoryError("Expected a v3 npm lockfile")
    packages = lock.get("packages")
    if not isinstance(packages, dict) or not isinstance(packages.get(""), dict):
        raise InventoryError("npm packages root entry missing")
    base = packages[""]
    for field in ("name", "version", "dependencies", "devDependencies"):
        if base.get(field, {} if field.endswith("Dependencies") else None) != package.get(field, {} if field.endswith("Dependencies") else None):
            raise InventoryError("package.json and package-lock disagree on " + field)
    direct = {**package.get("dependencies", {}), **package.get("devDependencies", {})}
    for name, pinned_version in direct.items():
        dependency = packages.get("node_modules/" + name)
        if not isinstance(dependency, dict) or dependency.get("version") != pinned_version:
            raise InventoryError("Missing or unpinned root npm dependency: " + name)
    result = []
    for path, meta in packages.items():
        if not path:
            continue
        if (not isinstance(meta, dict) or not path.startswith("node_modules/") and "/node_modules/" not in path
                or any(part in ("", ".", "..") for part in path.split("/"))):
            raise InventoryError("Malformed npm lockfile package path")
        name = path.rsplit("node_modules/", 1)[-1]
        if not name or name.count("/") > 1 or name.startswith("/"):
            raise InventoryError("Malformed npm package name: " + path)
        version, license_value = meta.get("version"), meta.get("license")
        if (not isinstance(version, str) or not version or not isinstance(license_value, str)
                or not license_value.strip() or "\n" in license_value):
            raise InventoryError("npm package has missing version/license metadata: " + path)
        resolved = meta.get("resolved")
        if not isinstance(resolved, str):
            raise InventoryError("npm package missing resolved URL: " + path)
        parsed = urlsplit(resolved)
        if (parsed.scheme != "https" or parsed.netloc != "registry.npmjs.org"
                or parsed.username is not None or parsed.query or parsed.fragment):
            raise InventoryError("npm tarball origin requires review: " + path)
        if not isinstance(meta.get("integrity"), str) or not LOCK_INTEGRITY.fullmatch(meta["integrity"]):
            raise InventoryError("npm package missing strong integrity: " + path)
        for flag in ("dev", "optional", "devOptional", "link"):
            if flag in meta and type(meta[flag]) is not bool:
                raise InventoryError("npm package has invalid " + flag + " flag: " + path)
        if meta.get("link") is True:
            raise InventoryError("Linked npm packages require manual review")
        result.append({"name": name, "lock_path": path, "version": version,
                       "declared_license": license_value,
                       "dev": meta.get("dev") is True, "optional": meta.get("optional") is True,
                       "integrity": meta["integrity"]})
    if not result:
        raise InventoryError("Empty npm third-party inventory")
    return sorted(result, key=lambda item: item["lock_path"]), {"lockfile_version": 3, "root_direct": len(direct)}


def tree_inventory(path: Path, *, project_version: str, direct: list[dict]) -> list[dict]:
    tree = read_json(path)
    if (not isinstance(tree, dict) or tree.get("groupId") != "icu.funkye.clever"
            or tree.get("artifactId") != "clever-core" or tree.get("version") != project_version):
        raise InventoryError("Maven runtime dependency tree is not the exact Clever release")
    children = tree.get("children")
    if not isinstance(children, list) or not children:
        raise InventoryError("Maven runtime dependency tree has no children")
    result = {}
    stack = list(children)
    if len(stack) > 4000:
        raise InventoryError("Maven runtime dependency tree too large")
    steps = 0
    while stack:
        node = stack.pop()
        steps += 1
        if steps > 4000 or not isinstance(node, dict):
            raise InventoryError("Malformed or oversized Maven tree node")
        group, name = node.get("groupId"), node.get("artifactId")
        version, kind = node.get("version"), node.get("type", "jar")
        classifier, scope = node.get("classifier", ""), node.get("scope", "compile")
        if (not all(isinstance(v, str) and v for v in (group, name, version, kind, scope))
                or not isinstance(classifier, str) or scope not in ("compile", "runtime")
                or any(not MAVEN_NAME.fullmatch(v) for v in (group, name, kind))
                or (classifier and not MAVEN_NAME.fullmatch(classifier))
                or not MAVEN_VERSION.fullmatch(version)):
            raise InventoryError("Invalid resolved Maven runtime coordinate")
        sub = node.get("children", [])
        if not isinstance(sub, list):
            raise InventoryError("Malformed Maven dependency children")
        stack.extend(sub)
        key = (group, name, kind, classifier)
        entry = {"group": group, "name": name, "type": kind, "classifier": classifier,
                 "version": version, "scope": scope}
        if key in result and result[key]["version"] != version:
            raise InventoryError("Conflicting Maven transitive versions: " + ":".join(key[:2]))
        result[key] = entry
    for dep in direct:
        key = (dep["group"], dep["name"], dep["type"], dep["classifier"])
        actual = result.get(key)
        if actual is None or actual["version"] != dep["version"]:
            raise InventoryError("Missing/mismatched directly declared Maven runtime dependency: " + ":".join(key[:2]))
    return sorted(result.values(), key=lambda item: (item["group"], item["name"], item["type"], item["classifier"]))


def original_maven_evidence(repository: Path, runtime: list[dict], *, project_version: str) -> tuple[list[dict], dict]:
    """Read actual resolved input POM claims and original JAR legal-resource hashes.

    Maven POM <licenses> may be inherited and an input JAR may not be shaded.
    This evidence cannot by itself establish redistribution compliance.
    """
    if repository.is_symlink() or not repository.is_dir():
        raise InventoryError("Missing or symlinked Maven local repository")
    reports = []
    legal_bytes = 0
    jar_count = 0
    legal_count = 0
    for dep in runtime:
        group, name, version = dep["group"], dep["name"], dep["version"]
        kind, classifier = dep["type"], dep["classifier"]
        if (group, name, version, kind, classifier) == (
                "icu.funkye.clever", "clever-console", project_version, "jar", ""):
            # The reactor builds the project's own Console. Its npm licenses
            # are audited from the lockfile and the embedded frontend report.
            continue
        stem = name + "-" + version
        folder = repository.joinpath(*group.split("."), name, version)
        pom = folder / (stem + ".pom")
        parsed = read_pom(pom, allow_unqualified=True)
        licenses = []
        unqualified = parsed.tag == "project"
        license_path = "licenses/license" if unqualified else "m:licenses/m:license"
        for license_node in parsed.findall(license_path, NS):
            if unqualified:
                license_info = {key: (license_node.findtext(key) or "").strip() or None
                                for key in ("name", "url", "distribution")}
            else:
                license_info = {key: get_text(license_node, key) for key in ("name", "url", "distribution")}
            if any(license_info.values()):
                licenses.append(license_info)
        report = {
            "group": group, "name": name, "version": version,
            "type": kind, "classifier": classifier,
            "pom_sha256": hashlib.sha256(load_bytes(pom)).hexdigest(),
            "pom_direct_licenses": licenses,
            "jar": None, "original_legal_resources": [],
        }
        if kind == "jar":
            jar_count += 1
            jar = folder / (stem + ("-" + classifier if classifier else "") + ".jar")
            if (jar.is_symlink() or not jar.is_file()
                    or jar.stat().st_size > MAX_ORIGINAL_JAR_BYTES):
                raise InventoryError("Missing or oversized original Maven JAR: " + stem)
            jar_hash = hashlib.sha256()
            with jar.open("rb") as reader:
                for chunk in iter(lambda: reader.read(1024 * 1024), b""):
                    jar_hash.update(chunk)
            report["jar"] = {"bytes": jar.stat().st_size, "sha256": jar_hash.hexdigest()}
            try:
                with zipfile.ZipFile(jar) as archive:
                    entries = archive.infolist()
                    if not entries or len(entries) > MAX_ORIGINAL_JAR_ENTRIES:
                        raise InventoryError("Invalid original Maven JAR entries: " + stem)
                    legal_paths = set()
                    for item in entries:
                        if item.is_dir() or not ORIGINAL_LEGAL.search(item.filename):
                            continue
                        name_in_jar = item.filename
                        if (name_in_jar in legal_paths or name_in_jar.startswith("/")
                                or chr(92) in name_in_jar or chr(0) in name_in_jar
                                or any(p in ("", ".", "..") for p in name_in_jar.split("/"))):
                            raise InventoryError("Ambiguous original Maven license path: " + stem)
                        legal_paths.add(name_in_jar)
                        kind = stat.S_IFMT((item.external_attr >> 16) & 0xFFFF)
                        if kind not in (0, stat.S_IFREG):
                            raise InventoryError("Non-regular original Maven legal resource: " + stem)
                        if item.file_size > MAX_ORIGINAL_LEGAL_BYTES:
                            raise InventoryError("Oversized original Maven legal resource: " + stem)
                        legal_bytes += item.file_size
                        if legal_bytes > MAX_TOTAL_ORIGINAL_LEGAL_BYTES:
                            raise InventoryError("Excessive original Maven legal resources")
                        digest = hashlib.sha256()
                        consumed = 0
                        with archive.open(item) as stream:
                            for chunk in iter(lambda: stream.read(1024 * 1024), b""):
                                consumed += len(chunk)
                                if consumed > item.file_size:
                                    raise InventoryError("Original Maven ZIP resource size mismatch")
                                digest.update(chunk)
                        if consumed != item.file_size:
                            raise InventoryError("Truncated original Maven legal resource")
                        report["original_legal_resources"].append({
                            "path": name_in_jar, "bytes": consumed,
                            "sha256": digest.hexdigest()})
                        legal_count += 1
            except (OSError, EOFError, zipfile.BadZipFile) as exc:
                raise InventoryError("Unreadable original Maven JAR: " + stem) from exc
            report["original_legal_resources"].sort(key=lambda item: item["path"])
        reports.append(report)
    return reports, {
        "resolved_poms": len(reports),
        "resolved_jars": jar_count,
        "poms_with_direct_license_declarations": sum(bool(r["pom_direct_licenses"]) for r in reports),
        "poms_without_direct_license_declarations": sum(not r["pom_direct_licenses"] for r in reports),
        "original_jar_legal_resources": legal_count,
    }


def generate(root: Path, *, maven_tree: Path | None = None, require_runtime_tree: bool = False,
             maven_repository: Path | None = None) -> dict:
    root = root.resolve()
    version, direct, _ = maven_declarations(root)
    npm, metadata = npm_inventory(root)
    if require_runtime_tree and maven_tree is None:
        raise InventoryError("Release evidence requires a resolved Maven runtime dependency tree")
    runtime = tree_inventory(maven_tree, project_version=version, direct=direct) if maven_tree else None
    if maven_repository is not None and runtime is None:
        raise InventoryError("Original Maven license evidence requires a resolved runtime tree")
    original, original_counts = (original_maven_evidence(maven_repository, runtime, project_version=version)
                                 if maven_repository is not None else (None, None))
    inputs = ["pom.xml", "core/pom.xml", "dependencies/pom.xml",
              "console/src/main/frontend/package.json", "console/src/main/frontend/package-lock.json"]
    checksums = {name: hashlib.sha256(load_bytes(root / name)).hexdigest() for name in inputs}
    if maven_tree:
        checksums["maven_runtime_tree"] = hashlib.sha256(load_bytes(maven_tree)).hexdigest()
    report = {"format_version": 1, "project": "icu.funkye.clever:clever-core:" + version,
            "verdict": "INVENTORY_ONLY_NOT_LEGAL_APPROVAL",
            "coverage": {"frontend": "complete npm lock (includes build tools, not bundled-proof)",
                         "java": "resolved runtime Maven tree" if runtime is not None else "declared direct dependencies only",
                         "legal": "pending human review of actual license and notice obligations"},
            "sources_sha256": checksums,
            "counts": {"npm_lock_packages": len(npm), "maven_direct": len(direct),
                       "maven_runtime_resolved": len(runtime) if runtime is not None else None},
            "npm": {"metadata": metadata, "packages": npm},
            "maven": {"declared_direct": direct, "resolved_runtime": runtime}}
    if original is not None:
        report["maven"]["original_license_sources"] = original
        report["maven"]["original_license_source_counts"] = original_counts
        report["coverage"]["java_original_sources"] = (
            "Third-party direct POM license claims and original JAR resource hashes, not inherited license resolution, "
            "proof of shipped code, or redistribution approval")
    return report


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[1])
    parser.add_argument("--maven-tree", type=Path)
    parser.add_argument("--require-runtime-tree", action="store_true")
    parser.add_argument("--maven-repository", type=Path,
                        help="Include original resolved Maven POM and JAR legal evidence")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    try:
        report = generate(args.root, maven_tree=args.maven_tree,
                          require_runtime_tree=args.require_runtime_tree,
                          maven_repository=args.maven_repository)
        out = args.output
        if out.is_symlink() or out.exists() or not out.parent.is_dir():
            raise InventoryError("Refusing to replace inventory report or use missing output directory")
        encoded = (json.dumps(report, ensure_ascii=False, sort_keys=True,
                              indent=2) + "\n").encode("utf-8")
        with out.open("xb") as stream:
            stream.write(encoded)
        print("Third-party inventory ONLY (not license approval): "
              + hashlib.sha256(encoded).hexdigest() + " (" + str(len(encoded)) + " bytes)")
        return 0
    except (InventoryError, OSError) as exc:
        print("Third-party inventory FAILED: " + str(exc), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())

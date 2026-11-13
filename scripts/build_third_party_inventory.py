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
from urllib.parse import urlsplit
import xml.etree.ElementTree as ET

MAX_SOURCE_BYTES = 8 * 1024 * 1024
MAVEN_NAME = re.compile(r"^[A-Za-z0-9_.-]+$")
MAVEN_VERSION = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.+-]*$")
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


def read_pom(path: Path):
    content = load_bytes(path)
    if b"<!DOCTYPE" in content.upper() or b"<!ENTITY" in content.upper():
        raise InventoryError("External entities are not permitted in Maven evidence")
    try:
        root = ET.fromstring(content)
    except ET.ParseError as exc:
        raise InventoryError("Invalid Maven POM: " + path.name) from exc
    if root.tag != "{" + NS["m"] + "}project":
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
    version = get_text(parent, "version", required=True)
    if not MAVEN_VERSION.fullmatch(version):
        raise InventoryError("Malformed Maven project version")
    properties = {"project.version": version}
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

    bom = read_pom(root / "dependencies/pom.xml")
    managed = {}
    for dep in bom.findall("m:dependencyManagement/m:dependencies/m:dependency", NS):
        group, artifact = get_text(dep, "groupId", required=True), get_text(dep, "artifactId", required=True)
        key = (group, artifact)
        if key in managed:
            raise InventoryError("Duplicate BOM coordinate " + ":".join(key))
        managed[key] = resolve(get_text(dep, "version", required=True))

    core = read_pom(root / "core/pom.xml")
    if get_text(core, "artifactId") != "clever-core" or get_text(core.find("m:parent", NS), "version") != version:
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


def generate(root: Path, *, maven_tree: Path | None = None, require_runtime_tree: bool = False) -> dict:
    root = root.resolve()
    version, direct, _ = maven_declarations(root)
    npm, metadata = npm_inventory(root)
    if require_runtime_tree and maven_tree is None:
        raise InventoryError("Release evidence requires a resolved Maven runtime dependency tree")
    runtime = tree_inventory(maven_tree, project_version=version, direct=direct) if maven_tree else None
    inputs = ["pom.xml", "core/pom.xml", "dependencies/pom.xml",
              "console/src/main/frontend/package.json", "console/src/main/frontend/package-lock.json"]
    checksums = {name: hashlib.sha256(load_bytes(root / name)).hexdigest() for name in inputs}
    if maven_tree:
        checksums["maven_runtime_tree"] = hashlib.sha256(load_bytes(maven_tree)).hexdigest()
    return {"format_version": 1, "project": "icu.funkye.clever:clever-core:" + version,
            "verdict": "INVENTORY_ONLY_NOT_LEGAL_APPROVAL",
            "coverage": {"frontend": "complete npm lock (includes build tools, not bundled-proof)",
                         "java": "resolved runtime Maven tree" if runtime is not None else "declared direct dependencies only",
                         "legal": "pending human review of actual license and notice obligations"},
            "sources_sha256": checksums,
            "counts": {"npm_lock_packages": len(npm), "maven_direct": len(direct),
                       "maven_runtime_resolved": len(runtime) if runtime is not None else None},
            "npm": {"metadata": metadata, "packages": npm},
            "maven": {"declared_direct": direct, "resolved_runtime": runtime}}


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[1])
    parser.add_argument("--maven-tree", type=Path)
    parser.add_argument("--require-runtime-tree", action="store_true")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    try:
        report = generate(args.root, maven_tree=args.maven_tree,
                          require_runtime_tree=args.require_runtime_tree)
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

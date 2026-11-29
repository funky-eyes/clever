#!/usr/bin/env python3
"""Fail-closed JVM RC identity preflight without network-dependent Maven plugins."""
from __future__ import annotations

import os
from pathlib import Path
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

NS = {"m": "http://maven.apache.org/POM/4.0.0"}
MODULES = ("dependencies", "console", "core", "benchmark", "examples/mcp-benchmark-server")


class IdentityError(ValueError):
    """Candidate identity or source version is inconsistent."""


def required(node: ET.Element, path: str, label: str) -> str:
    value = node.findtext(path, namespaces=NS)
    if value is None or not value.strip() or value != value.strip():
        raise IdentityError(f"missing or invalid {label}")
    return value


def read_pom(path: Path) -> ET.Element:
    try:
        source = path.read_bytes()
        if b"-SNAPSHOT" in source:
            raise IdentityError(f"release POM still contains SNAPSHOT: {path}")
        return ET.fromstring(source)
    except (OSError, ET.ParseError) as exc:
        raise IdentityError(f"unreadable release POM: {path}") from exc


def resolve_version(
    pom: ET.Element, value: str, label: str, *, inherited: ET.Element | None = None
) -> str:
    match = re.fullmatch(r"\$\{([A-Za-z0-9_.-]+)\}", value)
    if match is None:
        return value
    path = "m:properties/m:" + match.group(1)
    if pom.find(path, NS) is not None:
        return required(pom, path, label)
    if inherited is not None:
        return required(inherited, path, label)
    return required(pom, path, label)


def verify_identity(root: Path, *, sha: str, event: str,
                    ref_type: str = "", ref_name: str = "",
                    requested_sha: str = "", requested_version: str = "",
                    candidate_kind: str = "jvm") -> dict[str, str]:
    if candidate_kind not in ("jvm", "native"):
        raise IdentityError("unsupported release-candidate kind")
    if re.fullmatch(r"[0-9a-f]{40}", sha) is None:
        raise IdentityError("candidate SHA must be exactly 40 lowercase hex characters")
    parent = read_pom(root / "pom.xml")
    if (required(parent, "m:groupId", "parent groupId") != "icu.funkye.clever"
            or required(parent, "m:artifactId", "parent artifactId") != "clever-parent"
            or required(parent, "m:packaging", "parent packaging") != "pom"):
        raise IdentityError("unexpected JVM release reactor identity")
    version = resolve_version(
        parent, required(parent, "m:version", "parent version"), "revision property"
    )
    if re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version) is None:
        raise IdentityError(f"JVM RC requires frozen three-part release version: {version}")
    netty = required(parent, "m:properties/m:netty.version", "Netty version")
    if re.fullmatch(r"4\.2\.[0-9]+\.Final", netty) is None:
        raise IdentityError(f"JVM RC requires pinned Netty 4.2 version: {netty}")
    modules = tuple(n.text for n in parent.findall("m:modules/m:module", NS))
    if modules != MODULES:
        raise IdentityError(f"unexpected JVM reactor module list: {modules}")
    for module in MODULES:
        child = read_pom(root / module / "pom.xml")
        for name, expected in (("groupId", "icu.funkye.clever"),
                               ("artifactId", "clever-parent")):
            if required(child, "m:parent/m:" + name, f"{module} parent {name}") != expected:
                raise IdentityError(f"{module}: {name} does not match release parent")
        parent_version = resolve_version(
            child,
            required(child, "m:parent/m:version", f"{module} parent version"),
            "revision property",
            inherited=parent,
        )
        if parent_version != version:
            raise IdentityError(f"{module}: version does not match release parent")
        child_version = child.findtext("m:version", namespaces=NS)
        if (child_version is not None
                and resolve_version(child, child_version, "revision property",
                                    inherited=parent) != version):
            raise IdentityError(f"{module}: explicit version conflicts with release parent")
    if event == "push":
        if candidate_kind == "native":
            # Native must never build for a movable branch ref, only SHA-tagged RC.
            if ref_type != "tag":
                raise IdentityError("Native RC push requires an exact candidate tag")
            expected_ref = f"rc-{version}-{sha}"
        else:
            if ref_type not in ("branch", "tag"):
                raise IdentityError(f"unsupported JVM RC ref type: {ref_type}")
            expected_ref = f"jvm-rc-{version}-{sha}"
        if ref_name != expected_ref:
            raise IdentityError(f"RC ref identity mismatch: expected={expected_ref} actual={ref_name}")
    elif event == "workflow_dispatch":
        if requested_sha != sha or requested_version != version:
            raise IdentityError("manually requested SHA/version does not match checkout and reactor")
    else:
        raise IdentityError(f"unsupported JVM RC event: {event}")
    return {"sha": sha, "version": version, "netty_version": netty}


def main() -> int:
    root = Path(__file__).resolve().parents[1]
    try:
        sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip()
        result = verify_identity(
            root, sha=sha, event=os.environ.get("GITHUB_EVENT_NAME", ""),
            ref_type=os.environ.get("GITHUB_REF_TYPE", ""),
            ref_name=os.environ.get("GITHUB_REF_NAME", ""),
            requested_sha=os.environ.get("REQUESTED_SHA", ""),
            requested_version=os.environ.get("REQUESTED_VERSION", ""),
            candidate_kind=os.environ.get("CLEVER_RC_CANDIDATE_KIND", "jvm"),
        )
        with Path(os.environ["GITHUB_OUTPUT"]).open("a", encoding="utf-8") as output:
            for key, value in result.items():
                output.write(f"{key}={value}\n")
    except (IdentityError, OSError, subprocess.CalledProcessError, KeyError) as exc:
        print(f"JVM RC identity preflight FAILED: {exc}", file=sys.stderr)
        return 1
    print(f"JVM RC identity verified: SHA={result['sha']} version={result['version']}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

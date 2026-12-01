#!/usr/bin/env python3
"""Guard always-on OS activation and exact Netty QUIC JNI runtime dependencies.

Maven ANDs profile activation conditions. A profile that matches Linux but
also requires a property/JDK/file can silently omit QUIC JNI in Native builds.
"""

from pathlib import Path
import re
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
POM = ROOT / "core" / "pom.xml"
ROOT_POM = ROOT / "pom.xml"
BOM_POM = ROOT / "dependencies" / "pom.xml"
NS = "{http://maven.apache.org/POM/4.0.0}"
MINIMUM_NETTY_PATCH = 21


def find(parent: ET.Element, name: str) -> ET.Element | None:
    return parent.find(NS + name)


def value(parent: ET.Element, name: str) -> str | None:
    child = find(parent, name)
    return None if child is None else child.text


def check_netty_alignment(core: ET.Element, root_pom_path: Path, bom_pom_path: Path) -> str:
    parent = ET.parse(root_pom_path).getroot()
    properties = find(parent, "properties")
    netty_version = value(properties, "netty.version") if properties is not None else None
    # Keep the reviewed minimum at the exact 4.2.21.Final release line in use.
    match = re.fullmatch(r"4\.2\.(\d+)\.Final", netty_version or "")
    if match is None or int(match.group(1)) < MINIMUM_NETTY_PATCH:
        raise SystemExit("Netty version must be 4.2.21.Final or newer in reviewed 4.2.x")

    bom = ET.parse(bom_pom_path).getroot()
    management = find(bom, "dependencyManagement")
    managed_dependencies = find(management, "dependencies") if management is not None else None
    if managed_dependencies is None:
        raise SystemExit("Netty BOM management is missing")
    managed: set[str] = set()
    for dep in managed_dependencies.findall(NS + "dependency"):
        if value(dep, "groupId") != "io.netty":
            continue
        artifact = value(dep, "artifactId")
        if not artifact or artifact in managed:
            raise SystemExit(f"duplicate or invalid managed Netty artifact: {artifact}")
        if value(dep, "version") != "${netty.version}":
            raise SystemExit(f"Netty BOM {artifact} must use the root netty.version property")
        managed.add(artifact)

    dependencies = find(core, "dependencies")
    if dependencies is None:
        raise SystemExit("core/pom.xml is missing direct Netty dependencies")
    direct: set[str] = set()
    for dep in dependencies.findall(NS + "dependency"):
        if value(dep, "groupId") != "io.netty":
            continue
        artifact = value(dep, "artifactId")
        if not artifact or artifact in direct:
            raise SystemExit(f"duplicate or invalid direct Netty artifact: {artifact}")
        if artifact not in managed:
            raise SystemExit(f"unmanaged core Netty artifact: {artifact}")
        if (value(dep, "version") is not None
                or value(dep, "scope") not in (None, "compile")
                or (value(dep, "optional") or "").strip().lower() == "true"
                or find(dep, "exclusions") is not None):
            raise SystemExit(f"core Netty {artifact} must use the BOM-managed compile dependency")
        direct.add(artifact)
    essential = {"netty-codec-http3", "netty-codec-classes-quic",
                 "netty-transport-classes-epoll", "netty-transport-classes-io_uring"}
    if not essential.issubset(direct):
        raise SystemExit(f"missing Netty HTTP/3/QUIC base dependencies: {sorted(essential - direct)}")
    return netty_version


def check(pom_path: Path = POM, root_pom_path: Path = ROOT_POM,
          bom_pom_path: Path = BOM_POM) -> None:
    root = ET.parse(pom_path).getroot()
    version = check_netty_alignment(root, root_pom_path, bom_pom_path)
    container = find(root, "profiles")
    if container is None:
        raise SystemExit("core/pom.xml is missing Maven profiles")
    profiles: dict[str, ET.Element] = {}
    for profile in container.findall(NS + "profile"):
        profile_id = value(profile, "id")
        if not profile_id or profile_id in profiles:
            raise SystemExit(f"missing or duplicate Maven profile ID: {profile_id}")
        profiles[profile_id] = profile

    def expect(profile_id: str, os_condition: tuple[str, str] | None,
               required: dict[str, set[str]]) -> None:
        profile = profiles.get(profile_id)
        if profile is None:
            raise SystemExit(f"missing native transport profile: {profile_id}")
        activation = find(profile, "activation")
        if os_condition is None:
            if activation is not None:
                raise SystemExit(f"{profile_id}: expected explicit profile activation")
        else:
            # A second Maven activation condition can silently omit JNI.
            if activation is None or [child.tag for child in activation] != [NS + "os"]:
                raise SystemExit(f"{profile_id}: expected OS-only profile activation")
            os_key, os_value = os_condition
            os_node = find(activation, "os")
            if (os_node is None or len(os_node) != 1
                    or os_node[0].tag != NS + os_key or os_node[0].text != os_value):
                raise SystemExit(f"{profile_id}: expected only OS condition {os_key}={os_value}")
        deps = find(profile, "dependencies")
        if deps is None:
            raise SystemExit(f"{profile_id}: missing native runtime dependencies")
        actual: dict[str, set[str]] = {}
        for dep in deps.findall(NS + "dependency"):
            artifact = value(dep, "artifactId")
            if value(dep, "groupId") != "io.netty" or artifact not in required:
                continue
            if (value(dep, "version") != "${netty.version}"
                    or value(dep, "scope") != "runtime"
                    or value(dep, "type") not in (None, "jar")
                    or (value(dep, "optional") or "").strip().lower() == "true"
                    or find(dep, "exclusions") is not None
                    or find(dep, "systemPath") is not None):
                raise SystemExit(f"{profile_id}: {artifact} must be a non-optional Netty runtime JAR")
            classifier = value(dep, "classifier")
            classifiers = actual.setdefault(artifact, set())
            if classifier in classifiers:
                raise SystemExit(f"{profile_id}: duplicate {artifact} classifier {classifier}")
            classifiers.add(classifier)
        for artifact, classifiers in required.items():
            if actual.get(artifact) != classifiers:
                raise SystemExit(
                    f"{profile_id}: {artifact} classifiers={sorted(actual.get(artifact, set()))}, "
                    f"expected={sorted(classifiers)}"
                )

    linux_artifacts = ("netty-transport-native-io_uring", "netty-transport-native-epoll",
                       "netty-codec-native-quic")
    linux_classifiers = {"linux-x86_64", "linux-aarch_64"}
    macos_classifiers = {"osx-x86_64", "osx-aarch_64"}
    linux_transports = {artifact: linux_classifiers for artifact in linux_artifacts}
    expect("linux-native-transports", ("name", "Linux"), linux_transports)
    expect("release", None, {
        **linux_transports,
        "netty-codec-native-quic": linux_classifiers | macos_classifiers,
    })
    expect("macos-quic", ("family", "mac"), {
        "netty-codec-native-quic": macos_classifiers,
    })
    for profile in container.findall(NS + "profile"):
        deps = find(profile, "dependencies")
        if deps is None:
            continue
        if any(value(dep, "artifactId") == "netty-codec-native-quic" for dep in deps.findall(NS + "dependency")):
            if value(profile, "id") not in {"linux-native-transports", "macos-quic", "release"}:
                raise SystemExit("Netty QUIC codec native dependency must use a reviewed OS profile "
                                 "or the explicit release profile")
    print(f"Netty QUIC runtime dependency activation: OK (Linux + macOS + release; Netty {version})")


if __name__ == "__main__":
    check()

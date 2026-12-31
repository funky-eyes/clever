#!/usr/bin/env python3
"""Independent JVM-only GA artifact verification; never builds Native Image."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import re
import struct
import sys
import zipfile

from verify_release_artifacts import EvidenceError, jar_main_class, read_manifest, sha256
from verify_console_assets import AssetError, extract_assets

EXPECTED_ANTD = "6.6.5"
PROJECT_LEGAL_ENTRIES = ("LICENSE", "NOTICE", "LICENSES/Apache-2.0.txt", "LICENSES/Anti-996-1.0.txt")
THIRD_PARTY_LEGAL_ENTRIES = (
    "LICENSES/third-party/postgresql-42.7.13.txt",
    "LICENSES/third-party/checker-qual-3.55.1.txt",
    "LICENSES/third-party/slf4j-api-2.0.17.txt",
    "LICENSES/third-party/fastdoubleparser-2.0.1-LICENSE.txt",
    "LICENSES/third-party/jackson-core-3.3.0-FastDoubleParser-LICENSE.txt",
    "LICENSES/third-party/jackson-core-3.3.0-FastDoubleParser-ThirdParty-LICENSE.txt",
    "LICENSES/third-party/jackson-core-3.3.0-jsoniter-scala-LICENSE.txt",
    "LICENSES/third-party/jackson-core-3.3.0-xjb-LICENSE.txt",
    "LICENSES/third-party/reactive-streams-1.0.4-LICENSE.txt",
    "LICENSES/third-party/re2j-1.9-LICENSE.txt",
    "LICENSES/third-party/jspecify-1.0.1-LICENSE.txt",
    "LICENSES/third-party/grpc-java-1.83.1-NOTICE.txt",
    "LICENSES/third-party/netty-4.2.22.Final-NOTICE.txt",
    "LICENSES/third-party/netty-4.2.22.Final-quiche-LICENSE.txt",
    "LICENSES/third-party/netty-4.2.22.Final-quic-rust.txt",
    "LICENSES/third-party/netty-4.2.22.Final-boringssl-LICENSE.txt",
    "LICENSES/third-party/joni-2.2.6-LICENSE.txt",
    "LICENSES/third-party/jcodings-1.0.63-LICENSE.txt",
    "LICENSES/third-party/animal-sniffer-annotations-1.27-LICENSE.txt",
    "LICENSES/third-party/protobuf-java-3.25.9-LICENSE.txt",
    "LICENSES/third-party/h2-2.4.240-LICENSE.txt",
    "LICENSES/third-party/logback-1.5.18-LICENSE.txt",
    "LICENSES/third-party/lgpl-2.1.txt",
    "LICENSES/third-party/rolldown-1.2.13-LICENSE.txt",
    "LICENSES/third-party/rolldown-1.2.13-THIRD-PARTY-LICENSE.txt",
    "LICENSES/third-party/vite-8.2.2-LICENSE.txt",
    "LICENSES/third-party/rolldown-1.2.13-es-module-shims-LICENSE.txt",
    "LICENSES/third-party/animal-sniffer-annotations-1.27-IgnoreJRERequirement.txt",
    "LICENSES/third-party/jackson-jq-2.0.0-alpha1-COPYING.txt",
    "LICENSES/third-party/netty-4.2.22.Final-Utf8Validator.txt",
    "LICENSES/third-party/netty-4.2.22.Final-io_uring.txt",
    "LICENSES/third-party/netty-4.2.22.Final-logging.txt",
    "LICENSES/third-party/h2-2.4.240-CompressLZF.txt",
    "LICENSES/third-party/h2-2.4.240-JdbcConnectionPool.txt",
    "LICENSES/third-party/rc-async-validator-6.0.0-url-regex-LICENSE.txt",
    "LICENSES/third-party/rc-async-validator-6.0.0-ip-regex-LICENSE.txt",
    "LICENSES/third-party/rc-input-1.3.1-react-textarea-autosize-LICENSE.txt",
    "LICENSES/third-party/rc-util-1.14.1-mui-LICENSE.txt",
    "LICENSES/third-party/emotion-hash-0.8.0-murmurhash-js-LICENSE.txt",
)
MAX_PROJECT_LEGAL_BYTES = 2 * 1024 * 1024
FRONTEND_LICENSE_REPORT = "static/assets/third-party-licenses.json"
FRONTEND_RUNTIME_LICENSES = {
    ("vite", "8.2.2"): ("vite-8.2.2-LICENSE.txt",),
    ("rolldown", "1.2.13"): (
        "rolldown-1.2.13-LICENSE.txt",
        "rolldown-1.2.13-THIRD-PARTY-LICENSE.txt",
        "rolldown-1.2.13-es-module-shims-LICENSE.txt",
    ),
}

FRONTEND_LICENSE_FALLBACKS = {
    ("@ant-design/icons-svg", "4.6.0"): "ant-design-icons-svg-4.6.0-LICENSE.txt",
    ("is-mobile", "5.0.0"): "is-mobile-5.0.0-LICENSE.txt",
}


def verify_embedded_project_legal(jar: zipfile.ZipFile, root: Path) -> None:
    """The independently downloadable shaded JAR must carry Clever legal bytes."""
    entries = jar.infolist()
    for name in (*PROJECT_LEGAL_ENTRIES, *THIRD_PARTY_LEGAL_ENTRIES):
        qualifier = "third-party" if name in THIRD_PARTY_LEGAL_ENTRIES else "project"
        source = root / name
        if source.is_symlink() or not source.is_file() or source.stat().st_size > MAX_PROJECT_LEGAL_BYTES:
            raise EvidenceError("Missing or unsafe " + qualifier + " legal source: " + name)
        target = "META-INF/clever/" + name
        matches = [info for info in entries if info.filename == target and not info.is_dir()]
        if len(matches) != 1 or matches[0].file_size > MAX_PROJECT_LEGAL_BYTES:
            raise EvidenceError("JVM shaded JAR missing or ambiguous " + qualifier + " " + name)
        if jar.read(matches[0]) != source.read_bytes():
            raise EvidenceError("JVM shaded JAR " + qualifier + " " + name + " differs from source")


def verify_embedded_frontend_licenses(jar: zipfile.ZipFile, root: Path) -> int:
    """Check the actual bundled JS license texts, not every npm build tool."""
    matches = [entry for entry in jar.infolist()
               if entry.filename == FRONTEND_LICENSE_REPORT and not entry.is_dir()]
    if len(matches) != 1 or matches[0].file_size > MAX_PROJECT_LEGAL_BYTES:
        raise EvidenceError("JVM JAR missing, ambiguous or oversized frontend license report")
    try:
        entries = json.loads(jar.read(matches[0]).decode("utf-8"))
        packages = json.loads((root / "console/src/main/frontend/package-lock.json")
                              .read_text(encoding="utf-8"))["packages"]
    except (UnicodeError, json.JSONDecodeError) as exc:
        raise EvidenceError("Invalid frontend license JSON") from exc
    if not isinstance(entries, list) or not entries:
        raise EvidenceError("Empty or invalid frontend license report")
    locked = {(metadata.get("name") or path.rsplit("node_modules/", 1)[1],
               metadata["version"]): metadata
              for path, metadata in packages.items() if "node_modules/" in path}
    seen = set()
    for entry in entries:
        if not isinstance(entry, dict) or any(
                not isinstance(entry.get(field), str) or not entry[field].strip()
                for field in ("name", "version", "identifier", "text")):
            raise EvidenceError("Frontend dependency is missing license metadata or text")
        key = entry["name"], entry["version"]
        if key in seen:
            raise EvidenceError("Duplicate frontend dependency license")
        seen.add(key)
        if key not in locked or entry["identifier"] != locked[key].get("license"):
            raise EvidenceError("Frontend license disagrees with npm lockfile: " + "@".join(key))
        sources = FRONTEND_RUNTIME_LICENSES.get(key, ())
        if key in FRONTEND_LICENSE_FALLBACKS:
            sources = (FRONTEND_LICENSE_FALLBACKS[key],)
        if sources:
            texts = []
            for filename in sources:
                source = root / "LICENSES/third-party" / filename
                if (source.is_symlink() or not source.is_file()
                        or source.stat().st_size > MAX_PROJECT_LEGAL_BYTES):
                    raise EvidenceError("Missing or unsafe frontend license source: " + filename)
                texts.append(source.read_text(encoding="utf-8").strip())
            if not all(texts) or entry["text"] != "\n\n".join(texts):
                raise EvidenceError("Frontend license differs from pinned upstream text: " + "@".join(key))
    required = {(name, packages["node_modules/" + name]["version"])
                for name in ("antd", "react", "react-dom")}
    required.update(FRONTEND_RUNTIME_LICENSES)
    required.update(FRONTEND_LICENSE_FALLBACKS)
    if not required.issubset(seen):
        raise EvidenceError("Frontend license report omits a required console dependency")
    return len(entries)


def verify_jvm_artifacts(directory: Path, *, sha: str, tree: str, version: str,
                         netty_version: str, antd_version: str = EXPECTED_ANTD,
                         with_distribution: bool = False) -> None:
    if not re.fullmatch(r"[0-9a-f]{40}", sha) or not re.fullmatch(r"[0-9a-f]{40}", tree):
        raise EvidenceError("JVM RC SHA/tree must be exact lowercase 40-character hexadecimal")
    if not re.fullmatch(r"[0-9A-Za-z][0-9A-Za-z.+-]{0,63}", version) or "SNAPSHOT" in version:
        raise EvidenceError("JVM RC version must be frozen and path-safe")
    if not re.fullmatch(r"4\.2\.\d+\.Final", netty_version):
        raise EvidenceError("invalid Netty 4.2 release version")
    if antd_version != EXPECTED_ANTD:
        raise EvidenceError("JVM GA requires Ant Design 6.6.5")
    jar_name = f"clever-core-{version}.jar"
    manifest_name = "jvm-candidate.txt"
    checksum_name = "jvm-checksums.sha256"
    distro_name = f"clever-{version}-jvm-linux-amd64.tar.gz"
    expected_files = {jar_name, manifest_name}
    if with_distribution:
        expected_files.add(distro_name)
    required = expected_files | {checksum_name}
    actual = {entry.name for entry in directory.iterdir()}
    if actual != required:
        raise EvidenceError(f"JVM artifact directory mismatch: missing={sorted(required - actual)} "
                            f"unexpected={sorted(actual - required)}")
    for name in required:
        file = directory / name
        if file.is_symlink() or not file.is_file():
            raise EvidenceError(f"JVM artifact must be a regular non-symlink file: {name}")

    recorded: dict[str, str] = {}
    for line in (directory / checksum_name).read_text(encoding="ascii").splitlines():
        match = re.fullmatch(r"([0-9a-f]{64})  ([^/\\\r\n]+)", line)
        if match is None:
            raise EvidenceError("malformed JVM SHA-256 entry")
        digest, name = match.groups()
        if name in recorded:
            raise EvidenceError("duplicate JVM checksum entry")
        recorded[name] = digest
    if set(recorded) != expected_files:
        raise EvidenceError("JVM checksum inventory disagrees with exact candidate files")
    for name, digest in recorded.items():
        if sha256(directory / name) != digest:
            raise EvidenceError(f"JVM SHA-256 mismatch: {name}")

    provenance = read_manifest(directory / manifest_name)
    identity = {
        "sha": sha, "tree": tree, "version": version,
        "runtime": "graalvm-25-jvm",
        "netty_version": netty_version, "antd_version": antd_version,
        "http3_probe_aioquic": "1.3.0",
    }
    for key, value in identity.items():
        if provenance.get(key) != value:
            raise EvidenceError(f"JVM release provenance mismatch: {key}")
    for key in ("java", "maven", "runner_image", "postgres_image", "mysql_image"):
        if not provenance.get(key):
            raise EvidenceError(f"missing JVM release provenance: {key}")

    try:
        with zipfile.ZipFile(directory / jar_name) as archive:
            if archive.testzip() is not None:
                raise EvidenceError("JVM JAR CRC failure")
            infos = archive.infolist()
            manifest_entries = [entry for entry in infos
                                if entry.filename.upper() == "META-INF/MANIFEST.MF"]
            if (len(manifest_entries) != 1
                    or manifest_entries[0].filename != "META-INF/MANIFEST.MF"):
                raise EvidenceError("JVM JAR has ambiguous executable manifest")
            if jar_main_class(archive.read(manifest_entries[0])) != "icu.funkye.clever.CleverApplication":
                raise EvidenceError("JVM JAR has wrong Main-Class")
            main_class = "icu/funkye/clever/CleverApplication.class"
            classes = [entry for entry in infos if entry.filename == main_class and not entry.is_dir()]
            if len(classes) != 1:
                raise EvidenceError("JVM JAR is missing one main class")
            with archive.open(classes[0]) as stream:
                bytecode = stream.read(10)
            if (len(bytecode) != 10 or bytecode[:4] != b"\xca\xfe\xba\xbe"
                    or struct.unpack_from(">H", bytecode, 6)[0] != 69):
                raise EvidenceError("JVM JAR main class is not Java 25 bytecode")
            html = [entry for entry in infos if entry.filename == "static/index.html" and not entry.is_dir()]
            if len(html) != 1:
                raise EvidenceError("JVM JAR must embed the built management console")
            source = archive.read(html[0])
            if not source.startswith(b"<!doctype html>"):
                raise EvidenceError("JVM JAR must embed the built management console")
            try:
                referenced = extract_assets(source)
            except AssetError as exc:
                raise EvidenceError("JVM JAR console asset manifest is invalid") from exc
            for url in referenced:
                filename = "static/" + url.removeprefix("/console/")
                matches = [entry for entry in infos
                           if entry.filename == filename and not entry.is_dir()]
                if len(matches) != 1:
                    raise EvidenceError(f"JVM JAR referenced frontend asset missing: {filename}")
            verify_embedded_project_legal(archive, Path(__file__).resolve().parents[1])
            verify_embedded_frontend_licenses(archive, Path(__file__).resolve().parents[1])
    except (zipfile.BadZipFile, KeyError, EOFError) as exc:
        raise EvidenceError("JVM JAR is not a readable executable ZIP") from exc

    if with_distribution:
        sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
        from distribution.package import DistributionError, verify as verify_distribution
        try:
            verify_distribution(directory / distro_name, directory / jar_name,
                                runtime="jvm", platform="linux-amd64",
                                version=version, sha=sha, tree=tree)
        except DistributionError as exc:
            raise EvidenceError(f"invalid JVM deployable distribution: {exc}") from exc


def main() -> int:
    parser = argparse.ArgumentParser(description="Verify standalone JVM RC artifacts")
    parser.add_argument("--artifacts", type=Path, required=True)
    parser.add_argument("--sha", required=True)
    parser.add_argument("--tree", required=True)
    parser.add_argument("--version", required=True)
    parser.add_argument("--netty-version", required=True)
    parser.add_argument("--with-distribution", action="store_true")
    args = parser.parse_args()
    try:
        verify_jvm_artifacts(args.artifacts, sha=args.sha, tree=args.tree,
                             version=args.version, netty_version=args.netty_version,
                             with_distribution=args.with_distribution)
    except (OSError, UnicodeError, EvidenceError) as exc:
        print(f"JVM RC artifact verification FAILED: {exc}", file=sys.stderr)
        return 1
    print("JVM RC artifact verification PASSED: " + args.sha)
    return 0


if __name__ == "__main__":
    sys.exit(main())

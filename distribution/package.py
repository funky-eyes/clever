#!/usr/bin/env python3
"""Build and verify reproducible Seata-style JVM/AOT deployment archives.

Only already-built, verified executable inputs are packaged. This program
never invokes Maven or GraalVM Native Image and never extracts untrusted tar.
"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import io
import os
from pathlib import Path
import re
import struct
import subprocess
import sys
import tarfile
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
from verify_release_artifacts import EvidenceError, jar_main_class, verify_elf64

PAYLOADS = {"jvm": "lib/clever-core.jar", "aot": "bin/clever-server"}
LINUX_AMD64_TRANSPORTS = {
    "META-INF/native/libnetty_quiche42_linux_x86_64.so",
    "META-INF/native/libnetty_transport_native_epoll_x86_64.so",
    "META-INF/native/libnetty_transport_native_io_uring42_x86_64.so",
}
PORTABLE_JVM_TRANSPORTS = LINUX_AMD64_TRANSPORTS | {
    *(name.replace("x86_64", "aarch_64") for name in LINUX_AMD64_TRANSPORTS),
    "META-INF/native/libnetty_quiche42_osx_x86_64.jnilib",
    "META-INF/native/libnetty_quiche42_osx_aarch_64.jnilib",
    "META-INF/native/netty_quiche42_windows_x86_64.dll",
}
TARGETS = {"jvm": ("portable",), "aot": ("linux-amd64", "linux-arm64", "darwin-arm64")}
LANGUAGES = ("en-US", "zh-CN", "ja-JP", "ko-KR", "zh-TW")
# Only reviewed walkthrough assets belong in the offline installer.
CONSOLE_VIEWS = (
    "start", "llm", "llm-models", "llm-routing", "llm-client", "llm-callers",
    "llm-quotas", "llm-budget", "llm-usage", "llm-explain", "openapi-preview",
    "gateways", "gateway-register", "discovery", "servers", "server-create",
    "overview", "a2a", "grpc", "catalog", "catalog-resources", "catalog-prompts",
    "registry", "tokens", "workloads", "roots", "plugins", "import-export",
    "password", "audit", "identity", "identity-users", "sessions",
)
GUIDE_FILES = (
    "docs/guide/README.md",
    *(f"docs/guide/{language}/README.md" for language in LANGUAGES),
    *(f"docs/guide/{language}/console.md" for language in LANGUAGES),
    *(f"docs/guide/images/{view}{suffix}.png" for view in CONSOLE_VIEWS for suffix in ("", "-en")),
    "docs/releases/0.4.0.md",
    "docs/jvm-ga.md",
    "docs/release-candidate.md",
    "docs/COMPATIBILITY.md",
    "distribution/README.md",
)
DIRECTORIES = (
    "bin", "conf", "lib", "libs", "meta", "data", "logs", "run",
    "docs", "docs/guide", *(f"docs/guide/{language}" for language in LANGUAGES),
    "docs/guide/images", "docs/releases", "distribution", "LICENSES", "LICENSES/third-party",
)


class DistributionError(ValueError):
    """The candidate archive or binary is inconsistent or unsafe."""


def digest(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def validate_identity(runtime: str, platform: str, version: str, sha: str, tree: str,
                      *, snapshot: bool = False, release_grade: bool = False,
                      worktree: bool = False) -> None:
    if platform not in TARGETS.get(runtime, ()):
        raise DistributionError(f"unsupported {runtime} platform: {platform}")
    if worktree and (snapshot or release_grade):
        raise DistributionError("worktree mode cannot be combined with snapshot or release-grade packaging")
    if snapshot and (runtime != "jvm" or release_grade):
        raise DistributionError("snapshot mode requires a JVM archive outside release-grade packaging")
    version_pattern = r"[0-9]+\.[0-9]+\.[0-9]+" + (r"-SNAPSHOT" if snapshot else "")
    if worktree:
        version_pattern += r"(?:-SNAPSHOT)?"
    if re.fullmatch(version_pattern, version) is None:
        raise DistributionError("invalid JVM snapshot version" if snapshot else "invalid frozen release version")
    for value in (sha, tree):
        if re.fullmatch(r"[0-9a-f]{40}", value) is None:
            raise DistributionError("SHA and tree must be exact lowercase 40-character Git IDs")


def verify_darwin_arm64(payload: bytes) -> None:
    """Require a thin, little-endian macOS arm64 Mach-O executable with a file-backed entry."""
    invalid = "invalid darwin-arm64 Mach-O payload"
    if len(payload) < 32:
        raise EvidenceError(invalid)
    magic, cpu, _, kind, count, size, _, _ = struct.unpack_from("<8I", payload)
    end = 32 + size
    if ((magic, cpu, kind) != (0xfeedfacf, 0x0100000c, 2) or end > len(payload)
            or count > size // 8):
        raise EvidenceError(invalid)
    pos = 32
    entry = None
    macos = False
    text_end = 0
    for _ in range(count):
        if pos + 8 > end:
            raise EvidenceError(invalid)
        cmd, length = struct.unpack_from("<II", payload, pos)
        if length < 8 or length % 8 or pos + length > end:
            raise EvidenceError(invalid)
        if cmd == 0x19:  # LC_SEGMENT_64
            if length < 72:
                raise EvidenceError(invalid)
            name, _, memsize, offset, filesz, _, prot, sections, _ = struct.unpack_from(
                "<16sQQQQIIII", payload, pos + 8)
            if length != 72 + 80 * sections or offset + filesz > len(payload) or filesz > memsize:
                raise EvidenceError(invalid)
            if name.rstrip(b"\0") == b"__TEXT" and offset == 0 and prot & 4:
                text_end = filesz
        elif cmd == 0x80000028:  # LC_MAIN
            if length != 24 or entry is not None:
                raise EvidenceError(invalid)
            entry = struct.unpack_from("<Q", payload, pos + 8)[0]
        elif cmd == 0x32:  # LC_BUILD_VERSION, PLATFORM_MACOS
            if length < 24 or macos or struct.unpack_from("<I", payload, pos + 8)[0] != 1:
                raise EvidenceError(invalid)
            macos = True
        pos += length
    if pos != end or not macos or entry is None or not end <= entry < text_end:
        raise EvidenceError(invalid)


def validate_payload(runtime: str, payload: bytes, platform: str) -> None:
    try:
        if runtime == "jvm":
            with zipfile.ZipFile(io.BytesIO(payload)) as jar:
                entries = jar.infolist()
                # Case-variant manifest entries are ambiguous: consumers may
                # disagree on which main section to load. Match case-insensitively
                # but require exactly one canonical META-INF/MANIFEST.MF member.
                manifests = [i for i in entries
                             if i.filename.upper() == "META-INF/MANIFEST.MF"]
                classes = [i for i in entries
                           if i.filename == "icu/funkye/clever/CleverApplication.class"]
                if (len(manifests) != 1
                        or manifests[0].filename != "META-INF/MANIFEST.MF"
                        or manifests[0].is_dir()
                        or len(classes) != 1 or classes[0].is_dir()):
                    raise DistributionError("JVM candidate is not a Clever executable JAR")
                if jar_main_class(jar.read(manifests[0])) != "icu.funkye.clever.CleverApplication":
                    raise DistributionError("JVM candidate contains the wrong Main-Class")
                code = jar.read(classes[0])
                if (len(code) < 8 or code[:4] != b"\xca\xfe\xba\xbe"
                        or struct.unpack_from(">H", code, 6)[0] != 69):
                    raise DistributionError("JVM candidate is not Java 25 bytecode")
                if jar.testzip() is not None:
                    raise DistributionError("JVM candidate has a corrupt ZIP member")
                native = [i.filename for i in entries if i.file_size and not i.is_dir()]
                invalid = {name for name in PORTABLE_JVM_TRANSPORTS if native.count(name) != 1}
                if invalid:
                    raise DistributionError("missing or ambiguous required portable JVM transports: "
                                            + ", ".join(sorted(invalid)))
        elif platform == "darwin-arm64":
            verify_darwin_arm64(payload)
        else:
            verify_elf64(io.BytesIO(payload), len(payload), platform=platform)
    except (OSError, EOFError, zipfile.BadZipFile, KeyError, EvidenceError) as exc:
        raise DistributionError(f"invalid {runtime} runtime payload") from exc


def archive_name(version: str, runtime: str, platform: str, *, worktree: bool = False) -> str:
    suffix = "-worktree" if worktree else ""
    target = "jvm" if runtime == "jvm" else f"aot-{platform}"
    return f"clever-{version}-{target}{suffix}.tar.gz"


def expected_files(runtime: str, version: str, platform: str, sha: str, tree: str,
                   payload: bytes, *, snapshot: bool = False,
                   worktree: bool = False) -> dict[str, tuple[bytes, int]]:
    validate_identity(runtime, platform, version, sha, tree, snapshot=snapshot, worktree=worktree)
    validate_payload(runtime, payload, platform)
    files: dict[str, bytes] = {
        "bin/clever": (ROOT / "distribution/bin/clever").read_bytes(),
        "conf/clever.env.example": (ROOT / "distribution/conf/clever.env.example").read_bytes(),
        "conf/clever.properties.example": (ROOT / "distribution/conf/clever.properties.example").read_bytes(),
        "README.md": (
            "# Clever JVM/AOT distribution\n\n"
            "Usage guides / 使用文档 / 利用ガイド / 사용 가이드 / 使用文件:\n\n"
            "- [English](docs/guide/en-US/README.md)\n"
            "- [简体中文](docs/guide/zh-CN/README.md)\n"
            "- [日本語](docs/guide/ja-JP/README.md)\n"
            "- [한국어](docs/guide/ko-KR/README.md)\n"
            "- [繁體中文](docs/guide/zh-TW/README.md)\n\n"
            "Operator instructions: [distribution/README.md](distribution/README.md)\n"
        ).encode("utf-8"),
        "meta/runtime": (runtime + "\n").encode("ascii"),
        PAYLOADS[runtime]: payload,
    }
    if runtime == "jvm":
        for name in ("bin/clever.cmd", "bin/clever.ps1"):
            files[name] = (ROOT / "distribution" / name).read_bytes()
    # Users must be able to read all five guides after extracting the binary.
    # These members are verified byte-for-byte just like the runtime payload.
    for name in GUIDE_FILES:
        document = ROOT / name
        if not document.is_file() or document.resolve() != document:
            raise DistributionError(f"missing or unsafe multilingual guide: {name}")
        files[name] = document.read_bytes()
    # NEVER borrow Seata's NOTICE or license. Include only Clever-owned sources.
    for legal in ("LICENSE", "NOTICE"):
        path = ROOT / legal
        if path.is_file() and not path.is_symlink():
            files[legal] = path.read_bytes()
    # The root LICENSE is conjunctive. Include and verify both full texts.
    for name in ("Apache-2.0.txt", "Anti-996-1.0.txt"):
        legal = ROOT / "LICENSES" / name
        if legal.is_symlink() or not legal.is_file():
            raise DistributionError(f"missing or unsafe conjunctive license: {name}")
        files[f"LICENSES/{name}"] = legal.read_bytes()
    # The libs/ directory is empty in every immutable release archive; deployers
    # install externally licensed drivers after extracting the verified archive.
    # Never add any libs/*.jar to expected_files() or their checksums here.
    # Preserve independent third-party binary redistribution terms. This does
    # not make them part of Clever's cumulative project-owned license.
    for name in ("postgresql-42.7.13.txt", "checker-qual-3.55.1.txt",
                 "slf4j-api-2.0.17.txt", "fastdoubleparser-2.0.1-LICENSE.txt",
                 "jackson-core-3.3.0-FastDoubleParser-LICENSE.txt",
                 "jackson-core-3.3.0-FastDoubleParser-ThirdParty-LICENSE.txt",
                 "jackson-core-3.3.0-jsoniter-scala-LICENSE.txt",
                 "jackson-core-3.3.0-xjb-LICENSE.txt",
                 "reactive-streams-1.0.4-LICENSE.txt", "re2j-1.9-LICENSE.txt",
                 "jspecify-1.0.1-LICENSE.txt",
                 "grpc-java-1.83.1-NOTICE.txt",
                 "netty-4.2.22.Final-NOTICE.txt",
                 "netty-4.2.22.Final-quiche-LICENSE.txt",
                 "netty-4.2.22.Final-quic-rust.txt",
                 "joni-2.2.6-LICENSE.txt",
                 "jcodings-1.0.63-LICENSE.txt",
                 "animal-sniffer-annotations-1.27-LICENSE.txt",
                 "protobuf-java-3.25.9-LICENSE.txt",
                 "h2-2.4.240-LICENSE.txt",
                 "logback-1.5.18-LICENSE.txt",
                 "lgpl-2.1.txt",
                 "rolldown-1.2.13-LICENSE.txt",
                 "rolldown-1.2.13-THIRD-PARTY-LICENSE.txt",
                 "vite-8.2.2-LICENSE.txt",
                 "rolldown-1.2.13-es-module-shims-LICENSE.txt",
                 "animal-sniffer-annotations-1.27-IgnoreJRERequirement.txt",
                 "jackson-jq-2.0.0-alpha1-COPYING.txt",
                 "netty-4.2.22.Final-Utf8Validator.txt",
                 "netty-4.2.22.Final-io_uring.txt",
                 "netty-4.2.22.Final-logging.txt",
                 "h2-2.4.240-CompressLZF.txt",
                 "h2-2.4.240-JdbcConnectionPool.txt",
                 "rc-async-validator-6.0.0-url-regex-LICENSE.txt",
                 "rc-async-validator-6.0.0-ip-regex-LICENSE.txt",
                 "rc-input-1.3.1-react-textarea-autosize-LICENSE.txt",
                 "rc-util-1.14.1-mui-LICENSE.txt",
                 "emotion-hash-0.8.0-murmurhash-js-LICENSE.txt",
                 "netty-4.2.22.Final-boringssl-LICENSE.txt"):
        source_name = "LICENSES/third-party/" + name
        legal = ROOT / source_name
        if legal.is_symlink() or not legal.is_file():
            raise DistributionError("missing or unsafe third-party redistribution license: " + name)
        files[source_name] = legal.read_bytes()
    identity = {
        "version": version, "runtime": runtime, "platform": platform,
        "payload_sha256": digest(payload),
    }
    if worktree:
        identity.update(source="worktree", base_sha=sha, base_tree=tree)
    else:
        identity.update(sha=sha, tree=tree)
    files["meta/manifest.properties"] = "".join(
        f"{key}={value}\n" for key, value in sorted(identity.items())
    ).encode("ascii")
    return {name: (data, 0o755 if name in ("bin/clever", "bin/clever-server") else 0o644)
            for name, data in files.items()}


def build(output: Path, payload_file: Path, *, runtime: str, platform: str,
          version: str, sha: str, tree: str, release_grade: bool = False,
          snapshot: bool = False, worktree: bool = False) -> Path:
    validate_identity(runtime, platform, version, sha, tree, snapshot=snapshot,
                      release_grade=release_grade, worktree=worktree)
    if payload_file.is_symlink() or not payload_file.is_file():
        raise DistributionError("candidate payload must be a regular non-symlink file")
    if release_grade and not all((ROOT / name).is_file() and not (ROOT / name).is_symlink()
                                 for name in ("LICENSE", "NOTICE")):
        raise DistributionError("release-grade distribution requires committed LICENSE and NOTICE")
    files = expected_files(runtime, version, platform, sha, tree, payload_file.read_bytes(),
                           snapshot=snapshot, worktree=worktree)
    if output.is_symlink():
        raise DistributionError("distribution output directory must not be a symlink")
    output.mkdir(parents=True, exist_ok=True)
    name = archive_name(version, runtime, platform, worktree=worktree)
    dest = output / name
    if dest.exists() or dest.is_symlink():
        raise DistributionError("refusing to replace an existing distribution archive")
    prefix = name.removesuffix(".tar.gz")
    fd, temp = tempfile.mkstemp(dir=output, prefix=".clever-distribution-")
    try:
        with os.fdopen(fd, "wb") as stream:
            with gzip.GzipFile(fileobj=stream, mode="wb", filename="", mtime=0) as zipped:
                with tarfile.open(fileobj=zipped, mode="w", format=tarfile.PAX_FORMAT) as archive:
                    contents: list[tuple[str, bytes | None, int]] = [(prefix, None, 0o755)]
                    contents.extend((f"{prefix}/{d}", None,
                                     0o750 if d in ("data", "logs", "run") else 0o755)
                                    for d in DIRECTORIES)
                    contents.extend((f"{prefix}/{path}", data, mode)
                                    for path, (data, mode) in sorted(files.items()))
                    for path, data, mode in contents:
                        info = tarfile.TarInfo(path)
                        info.uid = info.gid = info.mtime = 0
                        info.uname = info.gname = ""
                        info.mode = mode
                        if data is None:
                            info.type, info.size = tarfile.DIRTYPE, 0
                            archive.addfile(info)
                        else:
                            info.type, info.size = tarfile.REGTYPE, len(data)
                            archive.addfile(info, io.BytesIO(data))
        os.replace(temp, dest)
    finally:
        if os.path.exists(temp):
            os.unlink(temp)
    return dest


def verify(archive_file: Path, payload_file: Path, *, runtime: str, platform: str,
           version: str, sha: str, tree: str, release_grade: bool = False,
           snapshot: bool = False, worktree: bool = False) -> None:
    validate_identity(runtime, platform, version, sha, tree, snapshot=snapshot,
                      release_grade=release_grade, worktree=worktree)
    if archive_file.is_symlink() or not archive_file.is_file():
        raise DistributionError("distribution archive must be a regular non-symlink file")
    if archive_file.name != archive_name(version, runtime, platform, worktree=worktree):
        raise DistributionError("distribution filename does not match candidate identity")
    if payload_file.is_symlink() or not payload_file.is_file():
        raise DistributionError("candidate payload must be a regular non-symlink file")
    expected_payload = payload_file.read_bytes()
    files = expected_files(runtime, version, platform, sha, tree, expected_payload,
                           snapshot=snapshot, worktree=worktree)
    if release_grade and not {"LICENSE", "NOTICE"}.issubset(files):
        raise DistributionError("release-grade distribution requires committed LICENSE and NOTICE")
    prefix = archive_file.name.removesuffix(".tar.gz")
    expected_names = {prefix, *(f"{prefix}/{d}" for d in DIRECTORIES)}
    expected_names.update(f"{prefix}/{p}" for p in files)
    try:
        with tarfile.open(archive_file, "r:gz") as archive:
            members = archive.getmembers()
            names = [member.name for member in members]
            if len(set(names)) != len(names) or set(names) != expected_names:
                raise DistributionError("archive contains missing, duplicate or unexpected files")
            for member in members:
                if member.uid or member.gid or member.mtime:
                    raise DistributionError("nondeterministic owner or timestamp metadata")
                relative = member.name[len(prefix) + 1:] if member.name != prefix else ""
                if relative == "" or relative in DIRECTORIES:
                    mode = 0o750 if relative in ("data", "logs", "run") else 0o755
                    if not member.isdir() or member.mode != mode:
                        raise DistributionError("unsafe archive directory type or permissions")
                    continue
                data, mode = files[relative]
                if not member.isfile() or member.mode != mode or member.size != len(data):
                    raise DistributionError(f"unsafe archive member type, size or mode: {relative}")
                extracted = archive.extractfile(member)
                if extracted is None:
                    raise DistributionError("archive member is unreadable")
                with extracted:
                    if extracted.read() != data:
                        raise DistributionError(f"archive bytes mismatch: {relative}")
    except (OSError, EOFError, tarfile.TarError) as exc:
        raise DistributionError("corrupt or unreadable distribution archive") from exc


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("build", "verify"))
    parser.add_argument("--runtime", required=True, choices=tuple(PAYLOADS))
    parser.add_argument("--platform", help="JVM: portable (default). AOT: linux-amd64 (default), linux-arm64 or darwin-arm64")
    parser.add_argument("--version", required=True)
    parser.add_argument("--sha")
    parser.add_argument("--tree")
    parser.add_argument("--payload", type=Path, required=True)
    parser.add_argument("--out-dir", type=Path, default=Path("dist-artifacts"))
    parser.add_argument("--archive", type=Path)
    parser.add_argument("--release-grade", action="store_true")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--snapshot", action="store_true",
                      help="build or verify a development JVM x.y.z-SNAPSHOT archive")
    mode.add_argument("--worktree", action="store_true",
                      help="use the checkout's HEAD as the base for a local distribution")
    args = parser.parse_args()
    if args.platform is None:
        args.platform = TARGETS[args.runtime][0]
    if args.worktree:
        if args.sha is not None or args.tree is not None or args.release_grade:
            parser.error("--worktree is incompatible with --sha, --tree and --release-grade")
    elif args.sha is None or args.tree is None:
        parser.error("--sha and --tree are required outside worktree mode")
    try:
        if args.worktree:
            args.sha, args.tree = subprocess.check_output(
                ["git", "rev-parse", "HEAD", "HEAD^{tree}"], cwd=ROOT, text=True
            ).splitlines()
        identity = dict(runtime=args.runtime, platform=args.platform, version=args.version,
                        sha=args.sha, tree=args.tree, release_grade=args.release_grade,
                        snapshot=args.snapshot, worktree=args.worktree)
        if args.action == "build":
            if args.archive:
                raise DistributionError("--archive only applies to verification")
            output = build(args.out_dir, args.payload, **identity)
            print(f"Built distribution: {output}")
            if args.worktree:
                verify(output, args.payload, **identity)
                print(f"Verified worktree distribution: {output}")
        else:
            if args.archive is None:
                raise DistributionError("--archive must be provided when verifying")
            verify(args.archive, args.payload, **identity)
            print(f"Verified distribution: {args.archive}")
    except (DistributionError, OSError, UnicodeError, subprocess.CalledProcessError) as exc:
        print(f"Distribution FAILED: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())

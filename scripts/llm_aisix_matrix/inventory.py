"""Check pinned Git objects before reading the OSS router, schemas and Clever sources."""

from collections import Counter
import csv
import hashlib
from pathlib import Path
import re
import tarfile


A_REV = "3061a56f4bd1bdd81d026d8065b777a2e18deec3"
C_REV = "af56118ea7a54a755a61e9b55a198e7df5c5da14"
A_REPO = "https://github.com/api7/aisix"
C_REPO = "https://github.com/funky-eyes/clever"
A = f"{A_REPO}/blob/{A_REV}/"
C = f"{C_REPO}/blob/{C_REV}/"
PROXY = "crates/aisix-proxy/src/"
CASES = "tests/e2e/src/cases/"
JAVA = "core/src/main/java/icu/funkye/clever/"
TEST = JAVA.replace("/main/", "/test/")

# Use full tree listings for both revisions. Verify the bytes in these scopes.
AISIX_FILES = {
    PROXY + "lib.rs",
    "crates/aisix-core/src/models/provider_key.rs",
}
SCHEMAS = ("schemas/resources/", "schemas/resources-lenient/")
CLEVER_PATHS = (
    "core/src/",
    "console/src/main/frontend/src/",
    "docs/",
    "scripts/",
    ".github/workflows/",
)


def tree(directory, revision):
    data = (directory / f"{revision}.ls-tree").read_bytes()
    if not data.endswith(b"\0"):
        raise ValueError("Incomplete tree listing for " + revision)
    result = {}
    for entry in data[:-1].split(b"\0"):
        obj, path = entry.decode("utf-8").split("\t", 1)
        mode, kind, oid = obj.split()
        if kind != "blob" or not re.fullmatch("[0-9a-f]{40}", oid) or path in result:
            raise ValueError("Unexpected object for " + path)
        parts = path.split("/")
        if not all(part and part not in (".", "..") for part in parts) or "\\" in path:
            raise ValueError("Unexpected path " + path)
        result[path] = (mode, oid)
    return result


def verify(manifest, path, content):
    mode, expected = manifest[path]
    if mode not in ("100644", "100755"):
        raise ValueError("Expected a regular source file for " + path)
    blob = b"blob " + str(len(content)).encode() + b"\0" + content
    if hashlib.sha1(blob, usedforsecurity=False).hexdigest() != expected:
        raise ValueError("Source differs from selected Git tree for " + path)


def reference(archive, manifest):
    needed = AISIX_FILES | {name for name in manifest if name.startswith(SCHEMAS)}
    files = {}
    with tarfile.open(archive, "r:gz") as source:
        for item in source:
            if item.isdir():
                continue
            if not item.isfile() or item.name not in needed or item.name in files:
                raise ValueError("Unexpected source entry " + item.name)
            data = source.extractfile(item).read()
            verify(manifest, item.name, data)
            files[item.name] = data.decode("utf-8")
    if files.keys() != needed:
        raise ValueError("Reference archive does not contain every selected AISIX file")
    return files


def initialize(trees, archive, clever, scratch):
    """Bind a single verified input pair for the renderer in this process."""
    global HERE, OUT, a_tree, c_tree, a_files
    HERE = clever.resolve(strict=True)
    OUT = scratch
    a_tree = tree(trees, A_REV)
    a_files = reference(archive, a_tree)
    c_tree = {
        path: item for path, item in tree(trees, C_REV).items()
        if path.startswith(CLEVER_PATHS)
    }
    for path in c_tree:
        source = HERE / path
        if source.resolve(strict=True) != source or not source.is_file():
            raise ValueError("Unexpected source path " + path)
        verify(c_tree, path, source.read_bytes())
    print(f"Checked {len(a_files)} AISIX files in a tree of {len(a_tree)} paths")
    print(f"Checked {len(c_tree)} Clever source files in the selected scopes")


def source_records(name):
    for line in Path(__file__).with_name(name).read_text(encoding="utf-8").splitlines():
        if line and not line.startswith("#"):
            yield line.split("|")


def tsv(name, header, rows):
    with (OUT / name).open("w", newline="", encoding="utf-8") as f:
        writer = csv.writer(f, delimiter="\t", lineterminator="\n")
        writer.writerow(header)
        for row in rows:
            if len(row) != len(header):
                raise ValueError(f"{name}: {row}")
            writer.writerow(row)


def md(name, lines):
    (OUT / name).write_text("\n".join(lines) + "\n", encoding="utf-8")


def classify(path):
    if path.startswith(CASES):
        return "E2E case" if path.endswith(".test.ts") else "E2E support"
    if path.startswith("tests/"):
        return "Other tests and fixtures"
    if path.startswith("schemas/"):
        return "Resource and configuration schemas"
    if path.startswith("crates/"):
        return path.split("/")[1]
    if path.startswith("config."):
        return "Gateway configuration"
    return "Build, docs or repository support"


def inventory():
    rows = [(path, classify(path), mode, obj, A + path) for path, (mode, obj) in a_tree.items()]
    tsv("aisix-files.tsv", ["Tracked path", "Family", "Mode", "Git blob", "Pinned URL"], rows)
    lines = ["# Pinned AISIX OSS inventory", "", "Every tracked path is in [aisix-files.tsv](aisix-files.tsv). The census covers repository support files and non-LLM surfaces as well as product code. A test file counts once regardless of its number of cases. Inclusion records source provenance only. See [the matrix](README.md) for scoped conclusions.", "", "| Family | Paths |", "| --- | ---: |"]
    counts = Counter(r[1] for r in rows)
    lines.extend(f"| {name} | {count} |" for name, count in sorted(counts.items()))
    lines.extend([f"| **Total** | **{len(rows)}** |", ""])

    return lines

"""Check the intermediate reports before splitting them into the published chapters."""

from collections import Counter
import csv
from functools import cache
import hashlib
import json
from pathlib import Path
import re
from urllib.parse import unquote

from inventory import A, C, A_REV, C_REV, A_REPO, C_REPO, HERE, OUT, a_files, a_tree, c_tree


def require(condition, scope):
    if not condition:
        raise ValueError(scope)


def table(path):
    with (OUT / path).open(newline="", encoding="utf-8") as source:
        rows = list(csv.reader(source, delimiter="\t"))
    require(rows and all(len(row) == len(rows[0]) for row in rows), path + " column count")
    return rows[1:]


@cache
def source_line_count(aisix, path):
    data = a_files[path] if aisix else (HERE / path).read_text(encoding="utf-8")
    return len(data.splitlines())


def validate_url(url, allowed, pages):
    if url.startswith((A, C)):
        aisix = url.startswith(A)
        path, sep, fragment = url[len(A if aisix else C):].partition("#")
        if sep and path.endswith(".md?plain=1"):
            path = path.removesuffix("?plain=1")
        path = unquote(path)
        require(path in (a_tree if aisix else c_tree), url)
        if sep:
            require(re.fullmatch("L[1-9][0-9]*", fragment), url)
            require(int(fragment[1:]) <= source_line_count(aisix, path), url)
    elif url.startswith("https://"):
        require(url in allowed, url)
    else:
        path, sep, fragment = url.partition("#")
        require(path in pages, url)
        if sep:
            require(fragment in pages[path], url)


def check_rows():
    data = json.loads((OUT / "matrix.json").read_text(encoding="utf-8"))
    require(data["aisix"]["revision"] == A_REV and data["clever"]["revision"] == C_REV, "revision mismatch")
    checks = data["checks"]
    ids = [item["id"] for item in checks]
    require(len(set(ids)) == len(ids), "duplicate ID")
    rows = table("matrix.tsv")
    require(len(rows) == len(checks), "table count")
    for item, row in zip(checks, rows):
        fields = (item["id"], item["priority"], item["status"], item["scope"])
        require((row[0], row[3], row[4], row[6]) == fields, "table row")
        require(row[-2:] == [A_REV, C_REV] and row[-3] == "Unverified", "version and live verification markers")
        require(item["status"] in ("Verified", "Difference", "Unverified"), "unsupported status")
        require(item["priority"] in ("P0", "P1", "P2"), "unsupported priority")
        require(all(item[key] for key in ("issue", "fixtures", "guide", "aisix", "clever")), "missing references")
    require(len(table("previous.tsv")) == 65, "historical row count")
    require({row[0] for row in table("aisix-files.tsv")} == set(a_tree), "incomplete file inventory")
    tests = {path for path in a_tree if path.startswith("tests/")}
    require({row[0] for row in table("aisix-tests.tsv")} == tests, "incomplete test inventory")
    schemas = {Path(path).name.split(".")[0] for path in a_tree if path.startswith("schemas/resources/")}
    require({row[0] for row in table("schema-fields.tsv")} == schemas, "incomplete schema inventory")
    return checks


def external_references(checks, runs, prs):
    issues = {442, 443, 448} | {issue for item in checks for issue in item["issue"]}
    allowed = {f"{A_REPO}/tree/{A_REV}", f"{C_REPO}/tree/{C_REV}"}
    for kind, values in (("tree", runs), ("actions/runs", runs.values()), ("pull", prs), ("issues", issues)):
        allowed.update(f"{C_REPO}/{kind}/{value}" for value in values)
    for sha, oid, path in table("changes.tsv"):
        if sha in runs and re.fullmatch("[0-9a-f]{40}", oid):
            allowed.add(f"{C_REPO}/blob/{sha}/{path}")
    return allowed


def collect_links(files, checks):
    pages = {}
    links = []
    for path in files:
        data = path.read_text(encoding="utf-8")
        pages[path.name] = set()
        if path.suffix == ".md":
            headings = re.findall(r"^### ([A-Z][0-9]{2,3})$", data, re.M)
            pages[path.name] = {key.lower() for key in headings}
            if path.name == "checks.md":
                require(headings == [row["id"] for row in checks], "check headings")
            urls = re.findall(r"\]\(([^\n)]+)\)", data)
            require(len(urls) == data.count("]("), path.name + " malformed link")
            links.extend(urls)
        elif path.suffix == ".tsv":
            table(path.name)
            links.extend(re.findall(r'https://[^\s"]+', data))
    return links, pages


def validate(runs, prs):
    checks = check_rows()
    allowed = external_references(checks, runs, prs)
    files = sorted(
        path for path in OUT.iterdir()
        if path.suffix in (".md", ".tsv", ".json") and path.name != "verification.json"
    )
    urls, pages = collect_links(files, checks)
    for url in set(urls):
        validate_url(url, allowed, pages)
    invalid = [
        "../other.md", "checks.md#z000000", "https://example.invalid/foo", C + "nonexistent", A + "missing",
        C + "docs/llm-registry.md#L0", C + "docs/llm-registry.md#L9999999", C_REPO + "/issues/9999999",
        C_REPO + "/actions/runs/99999999999999", C_REPO + "/tree/" + "0" * 40,
    ]
    for url in invalid:
        try:
            validate_url(url, allowed, pages)
        except ValueError:
            continue
        raise ValueError("Unexpected acceptance " + url)
    manifest = {
        "method": (
            "Offline structural checks against the two pinned git trees. "
            "CI and issue links are checked against declared identifiers only. No remote links were fetched."
        ),
        "source_counts": {"aisix_paths": len(a_tree), "aisix_contents": len(a_files), "clever_contents": len(c_tree)},
        "checks": len(checks),
        "verdicts": dict(Counter(row["status"] for row in checks)),
        "links": len(urls),
        "unique_links": len(set(urls)),
        "negative_controls": len(invalid),
        "file_sha256": {path.name: hashlib.sha256(path.read_bytes()).hexdigest() for path in files},
    }
    (OUT / "verification.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(f"Verified {len(files)} reports, {len(urls)} links, {len(set(urls))} unique destinations, "
          f"{len(invalid)} negative controls")

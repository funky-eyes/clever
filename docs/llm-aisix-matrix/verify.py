"""Check the published #443 reference without accessing external services."""

import argparse
import csv
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
from collections import Counter, defaultdict
from urllib.parse import unquote

ROOT = Path(__file__).resolve().parent
AISIX = "https://github.com/api7/aisix"
CLEVER = "https://github.com/funky-eyes/clever"
SHA = re.compile("[0-9a-f]{40}")
ROW = re.compile("[A-Z][0-9]{2,3}")


def require(value, message):
    if not value:
        raise ValueError(message)


def table(name):
    with (ROOT / name).open(encoding="utf-8", newline="") as source:
        rows = list(csv.reader(source, delimiter="\t"))
    require(len(rows) > 1 and all(len(row) == len(rows[0]) for row in rows), name)
    return rows[1:]


def facts():
    aisix, clever = (line[1] for line in table("versions.tsv"))
    require(SHA.fullmatch(aisix) and SHA.fullmatch(clever), "Expected full Git commit IDs")
    files = defaultdict(dict)
    for path, family, mode, blob in table("aisix-files.tsv"):
        require(path not in files[aisix] and SHA.fullmatch(blob), path)
        files[aisix][path] = blob
    for name in ("clever-tests.tsv", "clever-evidence.tsv"):
        for row in table(name):
            path, blob = row[0], row[4 if name == "clever-tests.tsv" else 1]
            require(SHA.fullmatch(blob) and files[clever].get(path, blob) == blob, path)
            files[clever][path] = blob
    for commit, blob, path in table("changes.tsv"):
        require(SHA.fullmatch(commit) and SHA.fullmatch(blob), path)
        require(files[commit].get(path, blob) == blob, path)
        files[commit][path] = blob
    issues = {"442", "443", "448"}
    rows = {}
    for fields in table("matrix.tsv"):
        ident, _, subject, priority, status, issue = fields[:6]
        require(ROW.fullmatch(ident) and ident not in rows, ident)
        require(priority in ("P0", "P1", "P2"), ident)
        require(status in ("Verified", "Difference", "Unverified"), ident)
        require(issue and all(i.isdigit() for i in issue.split()), ident)
        require(all(fields), "Incomplete evidence for " + ident)
        issues.update(issue.split())
        rows[ident] = (subject, status, priority, issue, *fields[6:], fields[1])

    def owners_for(refs):
        keys = refs.split()
        require(set(keys) <= rows.keys(), refs)
        return {issue for key in keys for issue in rows[key][3].split()}

    expected = {p for p in files[aisix] if p.startswith("tests/")}
    assigned = set()
    for path, _, refs, _, blob in table("aisix-tests.tsv"):
        require(path not in assigned and files[aisix].get(path) == blob, path)
        require(set(refs.split()) <= rows.keys(), path)
        assigned.add(path)
    require(expected == assigned, "Test inventory differs from the pinned file table")
    case_files = {p for p in expected if p.startswith(("tests/e2e/src/cases/", "tests/e2e/src/real-provider/"))}
    for path, relation, _, refs, owners in table("case-index.tsv"):
        require(path in case_files and set(refs.split()) <= rows.keys(), path)
        if owners == "—":
            owners = ""
        require(set(owners.split()) == owners_for(refs), path)
        if relation not in ("Other protocols", "Adjacent infrastructure"):
            require(refs and owners, path)
        case_files.remove(path)
    require(not case_files, "Missing end-to-end cases")
    resources = {Path(p).name.split(".")[0] for p in files[aisix] if p.startswith("schemas/resources/")}
    properties = table("schema-fields.tsv")
    require({row[0] for row in properties} == resources, "Missing schema resources")
    for row in properties:
        require(set(row[7].split()) == {"#" + issue for issue in owners_for(row[8])}, row[2])
    return aisix, clever, files, rows, issues


def inspect_links(aisix, clever, files, rows, issues):
    pages = {p.name for p in ROOT.iterdir() if p.suffix in {".md", ".tsv", ".py", ".json"}}
    anchors = {}
    entries = []
    for doc in sorted(ROOT.glob("checks-*.md")):
        text = doc.read_text(encoding="utf-8")
        area = None
        for line in text.splitlines():
            if line.startswith("## "):
                area = line[3:]
            elif line.startswith("### "):
                require(area and line[4:] in rows and rows[line[4:]][-1] == area, line)
        blocks = re.split(r"^### ([A-Z][0-9]{2,3})\n", text, flags=re.M)
        anchors[doc.name] = {ident.lower() for ident in blocks[1::2]}
        entries.extend(zip(blocks[1::2], blocks[2::2]))
    require([ident for ident, _ in entries] == list(rows), "Check headings and matrix ordering disagree")
    observed = defaultdict(set)
    for ident, body in entries:
        title, status, priority, owners, recommendation, scope, updates, _ = rows[ident]
        work = " · ".join(f"[#{issue}]({CLEVER}/issues/{issue})" for issue in owners.split())
        require(body.startswith(f"\n**{title}** · {status} · {priority} · {work}\n"), ident)
        require(f"\n{scope}\n" in body and f"**0.4.0 review · {recommendation}.**" in body, ident)
        linked = set(re.findall(r"^- \[PR ([0-9]+) · ", body, re.M))
        require(linked == (set() if updates == "—" else set(updates.split())), ident)
        require(f"{AISIX}/blob/{aisix}/" in body and f"{CLEVER}/blob/{clever}/" in body, ident)
        require("Operator guide" in body and "Controlled fixtures" in body, ident)
        for url in re.findall(r"\]\(([^\n)]+)\)", body):
            for repo, sha in ((CLEVER, clever), (AISIX, aisix)):
                prefix = f"{repo}/blob/{sha}/"
                if url.startswith(prefix):
                    name = url[len(prefix):].partition("#")[0].removesuffix("?plain=1")
                    observed[sha, unquote(name)].add(ident)
    # Reconstruct baseline references from the actual check bodies. Later revisions have their own tables.
    for name, sha in (("clever-tests.tsv", clever), ("clever-evidence.tsv", clever), ("aisix-tests.tsv", aisix)):
        for row in table(name):
            path, refs = row[0], row[2]
            ids = set() if refs == "—" else set(refs.split())
            require(ids == observed[sha, path], f"{name} disagrees with checks for {path}")
            if name.endswith("-tests.tsv"):
                require(row[3] == ("Referenced in review" if ids else "Inventory only"), path)
    require(len(re.findall(r"^\| \[[A-Z][0-9]{2}\]", (ROOT / "previous.md").read_text(encoding="utf-8"), re.M)) == 65, "Historical mapping")
    revisions, runs, prs = set(), set(), set()
    for sha, run, pr in table("ci.tsv"):
        require(SHA.fullmatch(sha) and run.isdigit() and pr.isdigit(), sha)
        revisions.add(sha)
        runs.add(run)
        prs.add(pr)
    history = (ROOT / "evidence.md").read_text(encoding="utf-8")
    evidence = re.findall(
        r"^\| \[[a-f0-9]+\]\(" + re.escape(CLEVER) + r"/tree/([a-f0-9]{40})\) \| (?:main )?PR ([0-9]+) \| "
        r"\[[a-z_]+\]\(" + re.escape(CLEVER) + r"/actions/runs/([0-9]+)\)",
        history, re.M,
    )
    require([[sha, run, pr] for sha, pr, run in evidence] == table("ci.tsv"), "CI log and run table disagree")
    require(revisions == set(files) - {aisix}, "One or more CI revisions lack corresponding source evidence")
    permitted = {f"{AISIX}/tree/{aisix}", f"{CLEVER}/tree/{clever}"}
    for kind, values in (("issues", issues), ("tree", revisions), ("actions/runs", runs), ("pull", prs)):
        permitted.update(f"{CLEVER}/{kind}/{item}" for item in values)
    limits = {(sha, path): int(n) for sha, path, n in table("line-counts.tsv")}

    def valid(url):
        if url in permitted or url in pages:
            return True
        page, _, anchor = url.partition("#")
        if page in anchors:
            return anchor in anchors[page]
        for repo in (AISIX, CLEVER):
            prefix = repo + "/blob/"
            if not url.startswith(prefix):
                continue
            sha, _, rest = url[len(prefix):].partition("/")
            path, separator, fragment = rest.partition("#")
            if separator and path.endswith(".md?plain=1"):
                path = path.removesuffix("?plain=1")
            path = unquote(path)
            if (repo == AISIX) != (sha == aisix) or path not in files.get(sha, {}):
                return False
            return not separator or bool(
                re.fullmatch("L[1-9][0-9]*", fragment) and int(fragment[1:]) <= limits.get((sha, path), 0)
            )
        return False

    urls = []
    for path in sorted(ROOT.glob("*.md")):
        data = path.read_text(encoding="utf-8")
        current = re.findall(r"\]\(([^\n)]+)\)", data)
        require(len(current) == data.count("]("), path.name)
        urls.extend(current)
    for url in set(urls):
        require(valid(url), url)
    for value in ("../escape.md", "checks.md#never", "checks-1-baseline.md#e35", "https://example.invalid/", CLEVER + "/issues/0",
                  f"{AISIX}/blob/{aisix}/absent", f"{CLEVER}/blob/{clever}/docs/llm-registry.md#L99999999"):
        require(not valid(value), "Invalid URL accepted")
    return len(urls), len(set(urls))


def check_tree(data, sha, expected, complete):
    require(data.endswith(b"\0"), "Incomplete tree listing for " + sha)
    actual = {}
    for entry in data[:-1].split(b"\0"):
        field, path = entry.decode("utf-8").split("\t", 1)
        mode, kind, blob = field.split()
        require(path and path not in actual and SHA.fullmatch(blob), "Invalid tree record in " + sha)
        require((mode, kind) in {("100644", "blob"), ("100755", "blob"), ("120000", "blob"),
                                 ("160000", "commit")}, "Unsupported tree entry for " + path)
        actual[path] = blob
    require(not complete or actual == expected, "AISIX tree mismatch")
    for path, blob in expected.items():
        require(actual.get(path) == blob, f"{sha} {path}")


def check_repository(repo, sha, expected, complete):
    # Require a local source. A partial clone must not contact a promisor remote.
    args = ["git", "-C", str(repo), "ls-tree", "-rz", sha]
    environment = dict(os.environ, GIT_NO_LAZY_FETCH="1", GIT_ALLOW_PROTOCOL="", GIT_NO_REPLACE_OBJECTS="1")
    check_tree(subprocess.check_output(args, env=environment), sha, expected, complete)


def check(refresh=False, aisix_repo=None, clever_repo=None, trees=None):
    aisix, clever, files, rows, issues = facts()
    count, distinct = inspect_links(aisix, clever, files, rows, issues)
    for revision, expected in files.items():
        if trees is not None:
            check_tree((trees / f"{revision}.ls-tree").read_bytes(), revision, expected, revision == aisix)
        repo = aisix_repo if revision == aisix else clever_repo
        if repo:
            check_repository(repo, revision, expected, revision == aisix)
    if trees is not None:
        print(f"Checked {sum(map(len, files.values()))} file references against {len(files)} Git tree listings")
    result = {
        "checks": len(rows),
        "verdicts": dict(Counter(r[1] for r in rows.values())),
        "links": count,
        "distinct": distinct,
        "file_sha256": {
            p.name: hashlib.sha256(p.read_bytes()).hexdigest()
            for p in sorted(ROOT.iterdir()) if p.suffix in {".md", ".tsv", ".py"}
        },
    }
    destination = ROOT / "verification.json"
    if refresh:
        destination.write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    else:
        require(result == json.loads(destination.read_text(encoding="utf-8")), "Published file checksums or totals changed")
    print(f"Verified {len(rows)} checks and {count} document links to {distinct} destinations")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--aisix", type=Path, help="Local AISIX Git clone containing the pinned commit")
    parser.add_argument("--clever", type=Path, help="Local Clever Git clone containing all cited revisions")
    parser.add_argument("--trees", type=Path, help="Directory of NUL-delimited <revision>.ls-tree files")
    parser.add_argument("--refresh", action="store_true", help="Record updated file checksums after review")
    options = parser.parse_args()
    check(options.refresh, options.aisix, options.clever, options.trees)

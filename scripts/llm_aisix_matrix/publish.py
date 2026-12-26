"""Render a compact stand-alone reference without duplicating URLs in each index."""

import csv
import json
from pathlib import Path
import re
import shutil
from urllib.parse import unquote

from inventory import A, A_REV, C, C_REPO, C_REV, HERE, OUT, a_files, c_tree, source_records

PROVENANCE = """
## Recheck this snapshot

Run `python3 verify.py` from this directory with Python 3.10 or later. It checks the two [version pins](versions.tsv), review IDs, source inventories, document links, line numbers and file hashes offline. The [CI index](ci.tsv) and [changes table](changes.tsv) pin the later revisions used in the [evidence notes](evidence.md). Checksums detect accidental edits and do not authenticate the sources.

For a fresh Git comparison, add `--aisix PATH` and `--clever PATH` to select local clones containing the listed commits. This optional check uses Git with lazy fetching disabled. It compares all AISIX paths and every cited Clever blob with the corresponding local commit. No remote link, CI or live service is queried.

If the reviewing machine has no Git repository, prepare a directory of tree listings on a trusted machine and use `python3 verify.py --trees DIRECTORY`. Set `directory` to the absolute path of an empty output directory. For each source revision in the [version pins](versions.tsv) and [changes table](changes.tsv), set `revision` to the full commit ID. In the matching repository run `git ls-tree -rz "$revision" > "$directory/$revision.ls-tree"`. These listings contain paths and object IDs. Obtain them separately from the published hashes when checking provenance. The offline comparison cannot authenticate who prepared the listings.

Regenerate the tables and checks together after a deliberate correction. See `scripts/llm_aisix_matrix/README.md` in the Clever repository for inputs and commands. Preserve prior evidence in its original scope when adding another revision.
"""


def read_table(name):
    with (OUT / name).open(encoding="utf-8", newline="") as source:
        return list(csv.reader(source, delimiter="\t"))


CHAPTERS = [
    ("Historical topics", "baseline", "PCRT"),
    ("Providers, credentials and Chat", "providers", "BH"),
    ("Responses, vectors, media and jobs", "protocols", "FVMJW"),
    ("Inspection, extensions, caching and routing", "policies", "GXKD"),
    ("Identity, accounting and operations", "operations", "QAL"),
    ("Typed HTTP and WebSocket routes", "routes", "E"),
]


def followups():
    rows = {}
    for sha, pr, selected, _, path, scope in source_records("changes.psv"):
        if sha == C_REV:
            continue
        source = f"[PR {pr} · {Path(path).name}]({C_REPO}/blob/{sha}/{path})"
        for ident in selected.split():
            rows.setdefault(ident, []).append((pr, source + " " + scope))
    return rows


def split_checks(text, records, changes):
    """Keep each chapter small and preserve table order and the permanent row IDs."""
    heading, *sections = re.split(r"(?=^## )", text, flags=re.M)
    pages, links = {}, {}
    index = [heading.rstrip(), "", "| Topic | Checks |", "| --- | ---: |"]
    for number, (title, slug, initials) in enumerate(CHAPTERS, 1):
        page = f"checks-{number}-{slug}.md"
        selected = [row for row in records if row["id"][0] in initials]
        groups = dict.fromkeys(row["group"] for row in selected)
        body = [f"# {title}", "", "[All checks](checks.md) · [Review criteria](README.md)", ""]
        for group in groups:
            section = sections.pop(0)
            if not section.startswith(f"## {group}\n"):
                raise ValueError("Unexpected section for " + group)
            def note(match):
                updated = changes.get(match[1], ())
                if not updated:
                    return match[0]
                text = "\n".join("- " + scope for _, scope in updated)
                return match[0] + "\n\n**[Later evidence](evidence.md)**\n\n" + text + "\n\n**Pinned comparison**"

            section = re.sub(r"^### ([A-Z][0-9]{2,3})\n\n[^\n]+", note, section, flags=re.M)
            body.append(section.rstrip() + "\n")
        pages[page] = "\n".join(body)
        index.append(f"| [{title}]({page}) | {len(selected)} |")
        for row in selected:
            links[row["id"].lower()] = page
    if sections or len(links) != len(records):
        raise ValueError("Incomplete navigation")
    pages["checks.md"] = "\n".join(index) + "\n"
    return pages, links


def publish(folder, verifier):
    def compact(name, rows):
        with (folder / name).open("w", newline="", encoding="utf-8") as out:
            writer = csv.writer(out, delimiter="\t", lineterminator="\n")
            for row in rows:
                # A visible marker distinguishes an unassigned final field from a truncated row.
                writer.writerow([*row[:-1], row[-1] or "—"])

    for name, skip in (
        ("aisix-files.tsv", 1), ("aisix-tests.tsv", 1), ("clever-tests.tsv", 1),
        ("schema-fields.tsv", 2), ("case-index.tsv", 1),
    ):
        compact(name, [row[:-skip] for row in read_table(name)])
    compact("versions.tsv", [
        ["Repository", "Revision"],
        ["api7/aisix", A_REV],
        ["funky-eyes/clever", C_REV],
    ])
    compact("ci.tsv", [["Revision", "CI run", "PR"]] + [
        [row[0], row[1], row[2].split()[-1]] for row in source_records("runs.psv")
    ])
    shutil.copyfile(OUT / "changes.tsv", folder / "changes.tsv")
    shutil.copyfile(verifier, folder / "verify.py")

    records = json.loads((OUT / "matrix.json").read_text(encoding="utf-8"))["checks"]
    changes = followups()
    compact("matrix.tsv", [
        ["ID", "Area", "Behavior", "Priority", "Status", "Issues", "Recommendation", "Scope and limits", "Later PRs"]
    ] + [
        [row["id"], row["group"], row["subject"], row["priority"], row["status"],
         " ".join(map(str, row["issue"])), row["recommendation"], row["scope"],
         " ".join(sorted({pr for pr, _ in changes.get(row["id"], ())})) or "—"]
        for row in records
    ])
    citations = read_table("clever-evidence.tsv")
    known = {row[0] for row in citations}
    lines = {}
    pages, anchors = split_checks((OUT / "checks.md").read_text(encoding="utf-8"), records, changes)
    for doc in sorted(OUT.glob("*.md")):
        if doc.name != "checks.md":
            pages[doc.name] = doc.read_text(encoding="utf-8")
    for name, text in pages.items():
        text = re.sub(
            r"(?<=\()checks[.]md#([a-z][0-9]+)(?=\))",
            lambda m: anchors[m[1]] + "#" + m[1],
            text,
        )
        text = text.replace(
            "[Structured results](matrix.json) retain every source and fixture path. ", ""
        )
        for url in re.findall(r"\]\(([^\n)]+)\)", text):
            if not url.startswith((A, C)):
                continue
            aisix = url.startswith(A)
            path, separator, _ = url[len(A if aisix else C):].partition("#")
            if separator and path.endswith(".md?plain=1"):
                path = path.removesuffix("?plain=1")
            path = unquote(path)
            if not aisix and path not in known:
                citations.append([path, c_tree[path][1], "", url])
                known.add(path)
            revision = A_REV if aisix else C_REV
            if separator and (revision, path) not in lines:
                body = a_files[path] if aisix else (HERE / path).read_text(encoding="utf-8")
                lines[revision, path] = len(body.splitlines())
        if name == "README.md":
            updates = (
                "**Version boundary.** Statuses, counts and recommendations below describe the two pinned revisions. "
                "Each check with newer source evidence shows it directly under the heading. "
                "Consult [the revision log](evidence.md) before treating a historical difference as current."
            )
            text = text.replace("## How to read the results", updates + "\n\n## How to read the results")
            text += PROVENANCE
        (folder / name).write_text(text.rstrip("\n") + "\n", encoding="utf-8")
    compact("clever-evidence.tsv", [citations[0][:-1]] + [row[:-1] for row in sorted(citations[1:])])
    compact("line-counts.tsv", [["Revision", "Path", "Lines"]] + [
        [sha, path, count] for (sha, path), count in sorted(lines.items())
    ])

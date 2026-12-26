"""Build the review as plain Markdown and machine-readable TSV from pinned source."""
from collections import Counter, defaultdict
from functools import cache
import json
from pathlib import Path
import re
from urllib.parse import quote

from inventory import (
    A, A_REPO, A_REV, C, C_REPO, C_REV, CASES, HERE, JAVA,
    OUT, PROXY, TEST, a_files, a_tree, c_tree, classify, inventory, md, source_records, tsv,
)

GUIDE = {
    "catalog": "Set up the platform catalog",
    "secondary": "Manage a secondary provider API key",
    "team": "Manage existing team-owned providers and aliases",
    "change": "Change or remove a registration",
    "wildcard": "Wildcard model aliases",
    "routing": "Configure routing and fallback targets",
    "cooldown": "Target health and cooldown",
    "health": "Background Chat checks",
    "budget": "Spend estimates and team budgets",
    "billing": "Billing delivery and local replay",
    "scoped": "Caller and provider spend budgets",
    "member": "Per-member spend budgets",
    "tags": "Budget tag assignments",
    "spend": "Conditional spend budgets",
    "replica": "Replica consistency",
    "caller": "Issue a caller token",
    "oidc": "Authenticate an inference caller with OIDC",
    "claims": "Map verified claims to a caller",
    "chat": "Use an OpenAI client",
    "media": "Typed content and image input",
    "audioin": "Chat audio input",
    "audioout": "Chat audio output",
    "instructions": "System and developer instruction order",
    "tools": "Function tools",
    "json": "Structured output",
    "reasoning": "Reasoning models",
    "stream": "Streaming chat",
    "embed": "Embeddings",
    "rerank": "Rerank",
    "decisions": "Decision models",
    "speech": "Speech",
    "uploads": "Audio transcription and translation",
    "image": "Image Generation",
    "edit": "Image Editing",
    "completions": "Legacy text completions",
    "responses": "Responses API",
    "state": "Stateful native Responses",
    "bridge": "Responses through a Chat adapter",
    "remote": "Remote images",
    "pdf": "Remote PDFs and audio",
    "inline": "Inline audio and PDFs",
    "azure": "Azure OpenAI provider",
    "aws": "AWS Bedrock provider",
    "vertex": "Google Vertex AI provider",
    "anthropic": "Anthropic Messages provider",
    "prompt": "Anthropic prompt caching",
    "messages": "Anthropic Messages clients",
    "count": "Anthropic Messages token counting",
    "usage": "Team usage",
    "datadog": "Datadog Logs usage export",
    "sls": "Aliyun SLS usage export",
    "s3": "Amazon S3 usage export",
    "objects": "Object storage usage export",
    "delivery": "Usage delivery and monitoring",
    "diag": "Request and attempt diagnostics",
    "quota": "Caller, model and provider quotas",
    "replicas": "Multi-replica deployments",
    "windows": "Quota windows and responses",
    "conditions": "Conditional request quotas",
    "safety": "Chat guardrails and exact response caching",
    "rules": "Local Chat guardrails",
    "bindings": "Reusable Chat guardrail bindings",
    "surfaces": "Protocol and route guardrail bindings",
    "cache": "Exact Chat response cache",
    "shared": "Share response cache entries through PostgreSQL or MySQL",
    "presidio": "External content safety with Presidio",
    "moderation": "OpenAI Moderation for input text",
    "lakera": "Lakera Guard for Chat input and output",
    "similar": "Semantic Chat response caching",
    "semantic": "Semantic model routing",
    "classifier": "Native semantic classifiers",
    "ensemble": "Multi-model ensemble and judge",
    "files": "Files",
    "jobs": "Batch and fine-tuning jobs",
    "gemini": "Gemini GenerateContent",
    "video": "Asynchronous video generation",
    "realtime": "Realtime WebSocket",
    "fun": "DashScope Fun-ASR WebSocket",
    "pass": "Governed passthrough",
    "mount": "Mount a provider operation",
    "passusage": "Buffered passthrough usage",
    "console": "Console acceptance",
    "mid": "Mid-conversation instructions on translated Chat targets",
}
PRIORITY = {
    442: 0, 443: 0, 444: 1, 445: 1, 446: 2, 447: 1, 448: 1, 449: 2, 450: 1,
    452: 1, 467: 1, 429: 2, 438: 2, 464: 1, 471: 1, 472: 1, 473: 1,
}
TYPES = {
    "u": "Unit", "h": "HTTP", "d": "DB", "w": "WebSocket", "s": "SDK or smoke",
    "py": "Runtime", "j": "JDBC", "t": "UI", "m": "Multiple", "v": "Live open",
}
STATUS = {"V": "Verified", "D": "Difference", "U": "Unverified"}
MODULES = {
    "proxy": "proxy", "m": "core", "r": "ratelimit", "o": "obs", "g": "guardrails",
    "c": "cache", "a": "admin", "gw": "gateway", "core": "core", "srv": "server", "db": "etcd",
}
records = []
problems = []


class CheckFailure(Exception):
    pass


def check(ok, message):
    if not ok:
        raise CheckFailure(message)


@cache
def source_lines(path, aisix):
    text = a_files[path] if aisix else (HERE / path).read_text(encoding="utf-8")
    return text.splitlines()


def lineof(path, needle, side="c"):
    lines = source_lines(path, side == "a")
    line = next((i for i, text in enumerate(lines, 1) if needle in text), None)
    check(line, f"Missing {needle!r} in {path}")
    return f"{path}#L{line}"


def aisix(token):
    kind, _, value = token.partition(":")
    if not value:
        value, kind = kind, "proxy"
    if kind == "f":
        path = value
    elif kind == "s":
        path = f"schemas/resources/{value}.schema.json"
    elif kind == "e":
        path = CASES + value + "-e2e.test.ts"
    elif kind == "p":
        family, module = value.split("/", 1)
        path = f"crates/aisix-provider-{family}/src/{module}.rs"
    else:
        models = "models/" if kind == "m" else ""
        path = f"crates/aisix-{MODULES[kind]}/src/{models}{value}.rs"
    check(path in a_tree, f"Missing AISIX file {path}")
    return path


@cache
def java(name, test=False):
    if name.startswith("f:"):
        path = name[2:]
        check(path in c_tree, f"Missing Clever file {path}")
        return path
    prefix = TEST if test else JAVA
    suffix = "/" + name + ("Test" if test else "") + ".java"
    files = [path for path in c_tree if path.startswith(prefix) and path.endswith(suffix)]
    check(len(files) == 1, f"Clever file {name}, test={test}, {files}")
    return files[0]


def fixture(token):
    kind, name = token.split(":", 1)
    if kind in ("s", "py", "v"):
        path = f"scripts/smoke_llm_{name}.py"
        check(path in c_tree, f"Missing SDK/runtime {path}")
    elif kind == "t":
        path = f"console/src/main/frontend/tests/{name}.test.mjs"
        check(path in c_tree, f"Missing UI fixture {path}")
    else:
        path = java(name, True)
    return TYPES[kind], path


@cache
def config(key):
    if key.startswith("docs/"):
        check(key in c_tree, f"Missing guide {key}")
        return key
    heading = GUIDE[key]
    path = "docs/llm-registry.md"
    matches = [
        index for index, line in enumerate(source_lines(path, False), 1)
        if line.startswith("#") and line.lstrip("# ") == heading
    ]
    check(len(matches) == 1, f"Missing or ambiguous guide heading {heading}")
    return f"{path}#L{matches[0]}"


def add(group, fields, extra_a=None, extra_c=None):
    try:
        row, issue, status, subject, asrc, csrc, fixtures, guide, scope = fields
        check(re.fullmatch(r"[A-Z][0-9]{2,3}", row), row)
        check(status in STATUS, row + " status")
        issues = [int(item) for item in issue.split(",")]
        check(all(item in PRIORITY for item in issues), f"{row} invalid issue")
        check(len(scope) > 34 and len(subject) > 2 and group, row + " missing topic or claim")
        apaths = list(dict.fromkeys((extra_a or []) + [aisix(a) for a in asrc.split()]))
        cpaths = list(dict.fromkeys((extra_c or []) + [java(c) for c in csrc.split()]))
        tests = [fixture(item) for item in fixtures.split()]
        operator = config(guide)
        check(apaths and cpaths and tests and operator, row + " incomplete evidence")
        check(any(not path.startswith(CASES) for path in apaths), row + " missing AISIX implementation")
        check(row not in {item["id"] for item in records}, row + " duplicate")
        records.append(dict(
            id=row, issue=issues, priority="P" + str(min(PRIORITY[i] for i in issues)),
            status=STATUS[status], group=group, subject=subject, aisix=apaths,
            clever=cpaths, fixtures=tests, guide=operator, scope=scope,
        ))
    except (ValueError, KeyError, CheckFailure) as exc:
        problems.append(f"{fields[0]}: {exc}")


def curated():
    group = None
    for raw in Path(__file__).with_name("checks.psv").read_text(encoding="utf-8").splitlines():
        if not raw.strip() or raw.startswith("#"):
            continue
        if raw.startswith("[") and raw.endswith("]"):
            group = raw[1:-1]
            continue
        add(group, raw.split("|"))


def routes():
    """Match fixed AISIX handlers to the registration sites in the selected Clever sources."""
    router_file = PROXY + "lib.rs"
    body = a_files[router_file]
    start = body.index("pub fn build_router(")
    stop = body.index('"/.well-known/oauth-protected-resource"', start)
    router = re.sub(r"//[^\n]*", "", body[start:stop])
    pattern = r'\.route\(\s*"([^"]+)"\s*,\s*((?:(?:get|post|any|delete)\([\w:]+\)\.?)+),?\s*\)'
    found = {}
    for path, chain in re.findall(pattern, router):
        if path in ("/livez", "/readyz"):
            continue
        for method, handler in re.findall(r"(get|post|any|delete)\(([\w:]+)\)", chain):
            # Both Gemini entries use the same handler. Its model-action branch checks POST.
            check(method != "any" or handler == "gemini::entry", f"Unknown ANY {path}")
            method = "POST" if method == "any" else method.upper()
            found[handler] = (method, path)

    typed = {handler: fields for handler, *fields in source_records("routes.psv")}
    check(set(typed) == set(found), f"Typed route coverage changed {set(typed) ^ set(found)}")
    api = java("OpenAiApi")
    jobs = java("OpenAiJobs")
    upgrade = java("Http1WebSocketUpgrade")
    api_text = (HERE / api).read_text(encoding="utf-8")
    check(PROXY + "gemini.rs" in a_tree, "Gemini entry source")
    for i, (handler, (method, path)) in enumerate(found.items(), 1):
        if handler == "gemini::entry":
            path = "/v1beta/models/*model_action"
        name = method + " " + path
        normal = path.replace(":id", "{id}").replace("*model_action", "{action}")
        sources = [lineof(router_file, f'"{path}"', "a")]
        websocket = handler.startswith("realtime::")
        if websocket:
            refs = [lineof(upgrade, f'"{normal}"')]
        elif path.startswith(("/v1/batches", "/v1/fine_tuning/")):
            # Job routes are registered once inside a loop over the two prefixes.
            tail = normal.removeprefix("/v1/").removeprefix("batches").removeprefix("fine_tuning/jobs")
            suffix = f' + "{tail}"' if tail else ""
            call = f"router.{method.lower()}(path{suffix},"
            refs = [lineof(api, call), lineof(jobs, '"batches" : "fine_tuning/jobs"')]
        else:
            literal = f'"{normal}"'
            registration = r'router\.' + method.lower() + r'\(\s*' + re.escape(literal)
            check(re.search(registration, api_text), f"registration {name}")
            if api_text.count(literal) > 1:
                literal = f'router.{method.lower()}("{normal}"'
            refs = [lineof(api, literal)]
        fields = [f"E{i:02}", "445" if websocket else "450", "V", name, *typed[handler]]
        add("Typed routes", fields, sources, refs)

    # Preserve the original IDs. The second Gemini route has a separate historical difference.
    vertex = "/v1beta1/projects/:project/locations/:location/publishers/google/models/*model_action"
    check(vertex in router and router.count("any(gemini::entry)") == 2, "Vertex path registration")
    add("Typed routes", [
        "E35", "450", "D", "POST " + vertex, "gemini e:gemini-content", "GeminiGenerateContent",
        "h:GeminiGenerateHttpContract", "gemini",
        "AISIX also parses the Vertex publisher route. Clever registers the short beta and v1 model-action paths at "
        "this revision. This is an ingress distinction independent of outbound Vertex support.",
    ], [lineof(router_file, vertex, "a")], [lineof(api, '"/v1beta/models/{action}"')])


def source(base, path):
    """Build a pinned source link and check its line anchor when one is present."""
    p, _, anchor = path.partition("#")
    tree_map = a_tree if base == A else c_tree
    check(p in tree_map, f"Untracked {path}")
    if anchor:
        check(re.fullmatch(r"L[1-9][0-9]*", anchor), path)
        check(1 <= int(anchor[1:]) <= len(source_lines(p, base == A)), path)
    query = "?plain=1" if anchor and p.endswith(".md") else ""
    return base + quote(p, safe="/-.") + query + ("#" + anchor if anchor else "")


def link(base, path, title=None):
    if title is None:
        short = Path(path).name
        short = short.replace("-e2e.test.ts", " test").replace(".java", "").replace(".schema.json", " schema")
        title = short.replace("#L", " · ")
    return f"[{title}]({source(base, path)})"


def issue_link(number):
    return f"[#{number}]({C_REPO}/issues/{number})"


def ref(row):
    return f"[{row}](checks.md#{row.lower()})"


def number_cells(rows):
    counts = [len(rows)] + [sum(row["status"] == state for row in rows) for state in STATUS.values()]
    return " | ".join(map(str, counts))


def check_preserved():
    """Extract the old verdicts directly from the three frozen topic guides."""
    mapping = []
    stable = {"Verified": "Verified", "Confirmed difference": "Difference", "Unverified": "Unverified"}
    index = {row["id"]: row for row in records}
    for suffix in ("providers", "controls", "operations"):
        path = f"docs/llm-aisix-{suffix}.md"
        lines = (HERE / path).read_text(encoding="utf-8").splitlines()
        owner = []
        count = 0
        for i, line in enumerate(lines):
            if suffix == "operations":
                if line.startswith("## "):
                    owner = re.findall(r"#(44[96])", line)
                    count = 0
                if not line.startswith("| "):
                    continue
                title, before = map(str.strip, line.split("|")[1:3])
                if before == "Status":
                    continue
                check(len(owner) == 1, title)
                count += 1
                key = ("R" if owner[0] == "449" else "T") + f"{count:02}"
            else:
                if not line.startswith("### "):
                    continue
                number, title = line[4:].split(". ", 1)
                key = ("C" if suffix == "controls" else "P") + f"{int(number):02}"
                before = lines[i + 2].strip("*")
            check(key in index and before in stable, f"Topic changed {key} {before}")
            mapping.append([key, title, stable[before], index[key]["status"], source(C, path + f"#L{i + 1}")])
    check(len(mapping) == len({row[0] for row in mapping}) == 65, "Legacy map changed")
    tsv("previous.tsv", [
        "Check", "Heading retained at pinned Clever revision", "Earlier source verdict",
        "Current scoped verdict", "Earlier heading URL",
    ], mapping)
    lines = [
        "# Mapping the previous 65 checks", "",
        "The headings are preserved at the Clever revision in the [review](README.md). "
        "A verdict applies only to the statement in its own column. Some rows now isolate narrower behavior. "
        "Compare the statements before interpreting a change as a fix.", "",
        "| Check | Earlier source | Earlier | Current |", "| --- | --- | --- | --- |",
    ]
    for key, title, old, new, url in mapping:
        lines.append(f"| {ref(key)} | [{title}]({url}) | {old} | {new} |")
    md("previous.md", lines)
    print("Preserved", len(mapping), "earlier topics", dict(Counter(x[2] for x in mapping)),
          dict(Counter(x[3] for x in mapping)))


def render():
    rows = []
    lines = [
        "# Individual compatibility checks", "",
        "[Review criteria and version pins](README.md) · [Earlier 65 topics](previous.md)", "",
        "The AISIX and Clever links below point into the two pinned Git trees. Fixtures identify relevant controlled tests "
        "in source. An inspection of a route, method or test does not establish that the entire provider operation "
        "ran successfully.", "",
    ]
    previous = ""
    for row in records:
        if previous != row["group"]:
            previous = row["group"]
            lines.extend(["## " + previous, ""])
        subjects = " · ".join(map(issue_link, row["issue"]))
        tests = " · ".join(
            link(C, path, kind + " " + Path(path).name.replace(".java", ""))
            for kind, path in row["fixtures"]
        )
        lines.extend([
            "### " + row["id"], "",
            f'**{row["subject"]}** · {row["status"]} · {row["priority"]} · {subjects}', "",
            row["scope"], "",
            f'**0.4.0 review · {row["recommendation"]}.** {row["reason"]}', "",
            "- AISIX OSS — " + " · ".join(link(A, path) for path in row["aisix"]),
            "- Clever JVM — " + " · ".join(link(C, path) for path in row["clever"])
            + " · " + link(C, row["guide"], "Operator guide"),
            "- Controlled fixtures — " + tests, "",
        ])
        rows.append([
            row["id"], row["group"], row["subject"], row["priority"], row["status"],
            " ".join(f"{C_REPO}/issues/{n}" for n in row["issue"]), row["scope"], row["recommendation"], row["reason"],
            " ".join(source(A, path) for path in row["aisix"]), " ".join(source(C, path) for path in row["clever"]),
            source(C, row["guide"]), " / ".join(f"{kind} {source(C, path)}" for kind, path in row["fixtures"]),
            "Pinned source, controlled fixture references only", "Unverified", A_REV, C_REV,
        ])
    tsv("matrix.tsv", [
        "ID", "Area", "Behavior", "Priority", "Status", "Issues", "Scope and migration limits",
        "0.4.0 review", "Reason", "AISIX source and cases", "Clever source", "Operator guide",
        "Clever test references", "Evidence", "Live providers and services", "AISIX revision", "Clever revision",
    ], rows)
    md("checks.md", lines)
    result = {
        "aisix": {"repo": A_REPO, "revision": A_REV},
        "clever": {"repo": C_REPO, "revision": C_REV},
        "evidence": "Source review and referenced controlled fixture definitions. No live account verification.",
        "checks": records,
    }
    (OUT / "matrix.json").write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n")


def home():
    intro = [
        "# AISIX OSS and Clever JVM compatibility review", "",
        f"Use this [#443]({C_REPO}/issues/443) inventory for migration planning. The comparison fixes [api7/aisix]({A_REPO}/tree/{A_REV}) at `{A_REV}` and [funky-eyes/clever]({C_REPO}/tree/{C_REV}) at `{C_REV}`. Apache APISIX AI plugins, hosted services and private editions have separate contracts. MCP and A2A are outside the LLM comparison.","",
        "Review the [0.4.0 recommendations](recommendations.md) and [CI and later revisions](evidence.md), browse the [individual checks](checks.md) or filter [the table](matrix.tsv) by issue, area or outcome. [Structured results](matrix.json) retain every source and fixture path. The [previous 65 topics](previous.md) keep their historical headings. Use the [adapter and guardrail selector list](selectors.md) or the [resource schema index](schemas.md) to find configuration properties. The [file inventory](inventory.md) includes every tracked AISIX path. The [case index](cases.md) groups end-to-end fixtures and explains exclusions.","",
        "## How to read the results","",
        "- **Verified** applies to the precise property named in the row. For typed routes this means the HTTP method and route are present. Upstream payloads, capabilities, streaming, retry, error handling and accounting need their own checks.",
        "- **Difference** records a specific contract or default that differs, including intentional design choices. Review the stated migration limit before switching traffic.",
        "- **Unverified** identifies an open comparison or run. Access to comparable fixtures or a dedicated environment is still needed.",
        "- Each row links pinned source, operator guidance and controlled test definitions. A reference to a fixture gives a way to inspect the test. Source review alone cannot establish runtime parity. No real provider, paid service, cloud IAM or live Headroom account was exercised in this review.",
        "- Rate limits apply independently to each replica. This is the accepted constraint in [#442](https://github.com/funky-eyes/clever/issues/442). Account for replica count when choosing limits. Shared monetary settlement and database token accounting are separate. See [R05](checks.md#r05) and [Q03](checks.md#q03).",
        "- P0 covers the inventory. P1 and P2 follow the implementation workstreams in the "+link(C,"docs/llm-aisix-parity.md","parity guide")+". The same check can concern multiple issues. Totals by issue therefore overlap.",
        "- Counts include different layers of the same feature. They measure review coverage only. JVM candidate acceptance remains separate under "+issue_link(448)+".","",
        "## Review by area","","| Area | Checks | Verified | Difference | Unverified | First |","| --- | ---: | ---: | ---: | ---: | --- |"]
    grouped = defaultdict(list)
    owners = defaultdict(list)
    for row in records:
        grouped[row["group"]].append(row)
        for issue in row["issue"]:
            owners[issue].append(row)
    for group, items in grouped.items():
        intro.append(f'| {group} | {number_cells(items)} | {ref(items[0]["id"])} |')
    intro.extend([
        f"| **Total** | {number_cells(records)} | |", "", "## Review by issue", "",
        "| Issue | Checks | Verified | Difference | Unverified | Rows |",
        "| --- | ---: | ---: | ---: | ---: | --- |",
    ])
    for issue, items in sorted(owners.items()):
        links = " ".join(ref(row["id"]) for row in items)
        intro.append(f"| {issue_link(issue)} | {number_cells(items)} | {links} |")
    md("README.md", intro)


RESOURCE = {
    "a2a_agent": "",
    "api_key": "B11 B12 B13 R12 R13 Q01 Q02 Q05 Q08",
    "budget": "A02 A03 A04 A05 A06 A07 A08 A09 A11",
    "budget_policy": "A02 A03 A09 A10",
    "cache_policy": "C01 C02 C03 C04 C05 C06 C07 C08 C09 K01 K02 K03 K04 K05 K06",
    "claim_mapping": "R12 R13",
    "embedding": "C06 C07 V01 V02 V03 V04 V05",
    "ensemble": "D12 D13 D14",
    "guardrail": "G01 G02 G03 G04 G05 G06 G07 G08 G09 G10 G11 G12 G13 G14 C15 C16 C17 C18 X01 X02 X03 X04 X05 P14",
    "guardrail_attachment": "C10 C11 C12 C13",
    "id_signing_key": "J01 P08",
    "mcp_auth_settings": "",
    "mcp_policy": "",
    "mcp_server": "",
    "model": "B01 B02 B11 R06 R07 R08 R09 R10 R11 H04",
    "observability_exporter": "T02 T06 T07 T08 T09 T10 T11 T12 L01 L02 L03 L04 L05 L06 L07 L08",
    "oidc_provider": "R12 R13 Q01 Q08",
    "passthrough_route": "W06 W07 W08 W09 W10 W11 G13",
    "pricing": "A01 A12 D04 T01 T04 T05",
    "provider_key": "B01 B02 B03 B04 B05 B06 B07 B08 B09 B10 B14 B15 B16 B17 B20 B27 P04",
    "rate_limit": "R05 Q03 Q04 Q05 Q06",
    "rate_limit_policy": "R01 R02 R03 R04 R05 Q03 Q05",
    "routing": "R06 R07 R08 R09 R10 R11 D01 D02 D03 D04 D05 D06 D07 D08",
    "semantic": "D09 D10 D11 D14",
    "team": "B13 R03 R12 Q08 A04 A05",
    "usage_accounting": "T01 T04 T05 T06 A09 A10 A11",
    "user": "R12 T03 Q08 A04",
}


def schema_nodes(schema, base=""):
    """Enumerate each declared property once per definition, without expanding references."""
    if not isinstance(schema, dict):
        return
    for key, part in schema.items():
        if key in ("properties", "definitions", "patternProperties"):
            for name, obj in part.items():
                pointer = base + "/" + key + "/" + name.replace("~", "~0").replace("/", "~1")
                if key == "properties":
                    required = "yes" if name in schema.get("required", []) else "no"
                    yield pointer, name, required, obj
                yield from schema_nodes(obj, pointer)
        elif key in ("anyOf", "allOf", "oneOf"):
            for i, item in enumerate(part):
                yield from schema_nodes(item, f"{base}/{key}/{i}")
        elif key in ("items", "additionalProperties", "if", "then", "else", "not"):
            yield from schema_nodes(part, base + "/" + key)


def get_type(obj):
    if not isinstance(obj, dict):
        return str(obj)
    if "$ref" in obj:
        return obj["$ref"].split("/")[-1]
    if "type" in obj:
        return "/".join(obj["type"]) if isinstance(obj["type"], list) else obj["type"]
    for key in ("anyOf", "oneOf", "allOf"):
        if key in obj:
            return key + "(" + ", ".join(get_type(child) for child in obj[key]) + ")"
    return "enum" if "enum" in obj else "any"


SELECTORS = {
    "provider_key": {
        "openai": "B03 H01 V01",
        "anthropic": "B23 B24 B25",
        "bedrock": "B17 B18 B19",
        "vertex": "B20 B21 B22",
        "azure-openai": "B14 B15 B16",
    },
    "guardrail": {
        "keyword": "G01",
        "pii": "G02",
        "semantic": "G03",
        "bedrock": "X01",
        "azure_content_safety": "X02",
        "azure_content_safety_text_moderation": "X03",
        "aliyun_text_moderation": "X04",
        "aliyun_ai_guardrail": "X05",
        "lakera": "C16",
        "openai_moderation": "C17",
        "presidio": "C18",
        "custom": "C15 X07 X08 X09",
        "headroom": "P14 P15 P16 P17 P18 P19 P20 P21",
    },
}


def selectors():
    lines = [
        "# Adapter and inspection selector index", "",
        "[Review](README.md) · [All resource schemas](schemas.md)", "",
        "The write schema sets the vocabulary. A vendor name is independent of an adapter family. "
        "Each inspection selector links to its own implementation or migration note. The fixture links "
        "in those rows show the test surface available on Clever, including adjacent behavior where a "
        "matching selector is absent.", "",
    ]
    all_ids = {row["id"] for row in records}
    for resource, items in SELECTORS.items():
        path = aisix("s:" + resource)
        schema = json.loads(a_files[path])
        if resource == "provider_key":
            variants = set(schema["definitions"]["Adapter"]["enum"])
            title = "Provider adapters"
        else:
            variants = {
                option for pointer, field, _, part in schema_nodes(schema)
                if field == "kind" and pointer.startswith("/oneOf/")
                for option in part.get("enum", [])
            }
            title = "Inspection and compression"
        check(variants == set(items), f"Unmapped {resource} selector {variants ^ set(items)}")
        lines.extend([f"## {title}", "", "| Selector | Schema | Related checks |", "| --- | --- | --- |"])
        for key, values in items.items():
            check(set(values.split()) <= all_ids, key)
            location = link(A, lineof(path, f'"{key}"', "a"), resource)
            related = " ".join(ref(ident) for ident in values.split())
            lines.append(f"| `{key}` | {location} | {related} |")
        lines.append("")
    md("selectors.md", lines)
    print("Mapped selectors", {key: len(value) for key, value in SELECTORS.items()})


def properties(schema, resource):
    nodes = list(schema_nodes(schema))
    result = {item[0]: item[1:] for item in nodes}
    check(len(nodes) == len(result), resource + " duplicate schema pointers")
    return result


def schemas():
    strict = {Path(path).name for path in a_files if path.startswith("schemas/resources/")}
    loose = {Path(path).name for path in a_files if path.startswith("schemas/resources-lenient/")}
    check(strict == loose == {key + ".schema.json" for key in RESOURCE}, "Resource schema census changed")
    schema_paths = ("schemas/resources/", "schemas/resources-lenient/")
    check(all(path in a_files for path in a_tree if path.startswith(schema_paths)), "Incomplete schema bundle")
    index = {row["id"]: row for row in records}
    rows = []
    lines = [
        "# Configuration by AISIX resource", "",
        "[Main review](README.md) · [All properties](schema-fields.tsv) · "
        + link(A, "schemas/README.md", "Schema conventions"), "",
        "Read the strict contract when writing and the lenient contract for stored records. The field table "
        "includes JSON pointers in nested definitions and alternatives. Reused definitions count once per schema file. "
        "Required means required within the immediately enclosing variant. A linked check is a starting point for "
        "comparing that resource. No row implies a field-for-field transplant, equivalent defaults or identical "
        "validation behavior.", "",
        "MCP and A2A schema names remain visible for census reconciliation and are outside the LLM scope. "
        "Administrative and deployment concerns that have no individual resource schema are covered in the review "
        "where they affect LLM behavior.", "",
        "| Resource | Top-level fields | All declared fields | Strict | Lenient | Related checks |",
        "| --- | ---: | ---: | --- | --- | --- |",
    ]
    for resource, checks in RESOURCE.items():
        keys = checks.split()
        check(all(key in index for key in keys), resource + " links unknown check")
        write, read = [prefix + resource + ".schema.json" for prefix in schema_paths]
        strict_schema = json.loads(a_files[write])
        written = properties(strict_schema, resource)
        stored = properties(json.loads(a_files[read]), resource)
        pointers = sorted(written.keys() | stored.keys())
        related = " ".join(ref(key) for key in keys) or "Outside LLM"
        issues = sorted({issue for key in keys for issue in index[key]["issue"]})
        issue_ids = " ".join(f"#{issue}" for issue in issues)
        lines.append(
            f'| `{resource}` | {len(strict_schema.get("properties", {}))} | {len(pointers)} | '
            f'{link(A, write, "Write")} | {link(A, read, "Read")} | {related} |'
        )
        for pointer in pointers:
            kind = "Top level" if pointer.count("/") == 2 else "Nested"
            field, required, obj = written.get(pointer, stored.get(pointer))
            read_type = get_type(stored[pointer][2]) if pointer in stored else "absent"
            write_type = get_type(obj) if pointer in written else "absent"
            rows.append([
                resource, kind, pointer, field, write_type, required if pointer in written else "n/a",
                read_type, issue_ids, checks, "Resource context only" if keys else "Outside LLM",
                source(A, write), source(A, read),
            ])
    md("schemas.md", lines)
    tsv("schema-fields.tsv", [
        "Resource", "Level", "JSON pointer", "Field", "Write shape", "Required in write object",
        "Read shape", "Related issues", "Related checks", "Mapping scope", "Write schema", "Read schema",
    ], rows)
    print("Schema pairs", len(RESOURCE), "fields", len(rows), "top-level", sum(row[1] == "Top level" for row in rows))


def case_catalog(direct):
    """Explain fixture discovery separately from any record of test execution."""
    by_id = {row["id"]: row for row in records}
    cases = {path for path in a_tree if path.startswith(CASES)}
    routes = {}
    for path in sorted(cases):
        ids = list(dict.fromkeys(direct.get(path, [])))
        if ids:
            routes[path] = ("Direct", "Referenced by a review row", ids)
    for topic, ids, names in source_records("discovery.psv"):
        kind = {"excluded": "Other protocols", "adjacent": "Adjacent infrastructure"}.get(ids, "Related")
        refs = ids.split() if kind == "Related" else []
        check(all(ident in by_id for ident in refs), topic)
        for name in names.split():
            path = CASES + (name if name.endswith(".test.ts") else name + "-e2e.test.ts")
            check(path in cases and path not in routes, path)
            routes[path] = (kind, topic, refs)
    check(set(routes) == cases, "Missing cases " + str(sorted(cases - set(routes))))
    extra = {path for path in a_tree if path.startswith("tests/e2e/src/real-provider/")}
    check(len(extra) == 1, "Review newly added real-provider fixtures explicitly")
    for path in extra:
        check("semantic-embedding-usage" in path, path)
        routes[path] = ("Live fixture", "Semantic embedding usage", ["C06", "D14", "K06"])

    counts = Counter(row[0] for row in routes.values())
    rows = []
    topic_groups = defaultdict(list)
    for path, (kind, topic, ids) in sorted(routes.items()):
        ids = list(dict.fromkeys(ids))
        check(kind in ("Other protocols", "Adjacent infrastructure") or ids, path)
        issues = sorted({issue for key in ids for issue in by_id[key]["issue"]})
        rows.append([path, kind, topic, " ".join(ids), " ".join(map(str, issues)), source(A, path)])
        if kind != "Direct":
            topic_groups[kind, topic, tuple(ids)].append(path)
    tsv("case-index.tsv", ["AISIX fixture", "Relation", "Topic", "Related checks", "Issues", "Pinned URL"], rows)
    lines = [
        "# AISIX end-to-end case index", "",
        f"All {len(cases)} files under `tests/e2e/src/cases/` have a disposition. The [case table](case-index.tsv) "
        "also contains the separate real-provider fixture. The [complete test directory](aisix-tests.tsv) includes "
        "harnesses and supporting files. The [review](checks.md) links each behavior to Clever source and controlled "
        "fixtures.", "",
        f"{counts['Direct']} files are cited directly. A further {counts['Related']} have related topics listed below. "
        "Topic assignments help select a test for comparison and do not assert a matching behavior or a passing run. "
        f"{counts['Adjacent infrastructure']} files cover deployment and infrastructure and {counts['Other protocols']} "
        "focus on MCP or A2A. A Responses tool item remains part of the LLM surface even if its type refers to MCP. "
        "No live provider fixture ran for this review.", "",
        "| Relation | Topic | Related checks | Additional fixtures |", "| --- | --- | --- | --- |",
    ]
    for (kind, topic, ids), paths in sorted(topic_groups.items()):
        related = " ".join(ref(key) for key in ids)
        links = " · ".join(link(A, p, Path(p).name.removesuffix(".test.ts").removesuffix("-e2e")) for p in paths)
        lines.append(f"| {kind} | {topic} | {related} | {links} |")
    md("cases.md", lines)
    print("Classified AISIX cases", len(cases), dict(counts))


def tests(side, tree, refs, base):
    rows = []
    for path, (_, oid) in tree.items():
        if base == A:
            if not path.startswith("tests/"):
                continue
            kind = classify(path)
        elif path.startswith(TEST + "llm/") or (path.startswith(TEST) and path in refs):
            kind = "Java test source or fixture"
        elif path.startswith("scripts/smoke_llm_"):
            kind = "Controlled smoke harness"
        else:
            continue
        ids = list(dict.fromkeys(refs.get(path, [])))
        scope = "Referenced in review" if ids else "Inventory only"
        rows.append([path, kind, " ".join(ids), scope, oid, source(base, path)])
    tsv(side.lower() + "-tests.tsv", ["Path", "Kind", "Review checks", "Scope", "Git blob", "URL"], rows)
    print(side, "test paths", len(rows), "referenced", sum(bool(row[2]) for row in rows))
    return len(rows)


def fixture_index(lines):
    aisix_refs = defaultdict(list)
    clever_refs = defaultdict(list)
    for row in records:
        for path in row["aisix"]:
            aisix_refs[path.split("#")[0]].append(row["id"])
        paths = row["clever"] + [row["guide"]] + [path for _, path in row["fixtures"]]
        for path in paths:
            clever_refs[path.split("#")[0]].append(row["id"])
    case_catalog(aisix_refs)
    aisix_count = tests("AISIX", a_tree, aisix_refs, A)
    clever_count = tests("Clever", c_tree, clever_refs, C)
    rows = [
        [path, c_tree[path][1], " ".join(dict.fromkeys(ids)), source(C, path)]
        for path, ids in sorted(clever_refs.items())
    ]
    tsv("clever-evidence.tsv", ["Path", "Git blob", "Checks", "Pinned URL"], rows)
    lines.extend([
        "## Fixture discovery", "",
        f"- [AISIX tests and fixtures](aisix-tests.tsv) lists all {aisix_count} tracked paths under `tests/`. "
        "Rust inline tests remain in their source files.",
        f"- [Clever tests and harnesses](clever-tests.tsv) lists {clever_count} paths from the Java LLM test package, "
        "LLM smoke scripts and other Java tests referenced by this review.",
        "- [Clever cited files](clever-evidence.tsv) maps implementation, configuration and test paths back to review rows.",
        "- Referenced paths may cover only one side or an adjacent fallback. An inventory-only entry has no manually "
        "assigned check. Neither label records test execution.",
        "- [End-to-end case selection](cases.md) identifies adjacent files that can guide further comparisons, "
        "including the separate live-provider fixture.",
        "- [Configuration](schemas.md) compares the schema census with adjacent behavior and integration checks.",
    ])
    print("Referenced files", len(aisix_refs), "AISIX", len(clever_refs), "Clever")
    return lines


def separate_evidence():
    runs = {}
    prs = set()
    note = [
        "# Verification and later revisions", "", "[Pinned review](README.md)", "",
        "Each run below describes a specific Clever revision. The row statuses remain pinned to the comparison "
        "revision. A completed CI run establishes the result of its own jobs. It does not certify every linked test, "
        "run the AISIX gateway, contact live providers, produce Native Image acceptance or freeze a release candidate.", "",
        "| Revision | Source | Check | Repository line coverage | Scope |", "| --- | --- | --- | ---: | --- |",
    ]
    for sha, run, origin, status, covered, total, context in source_records("runs.psv"):
        check(re.fullmatch("[a-f0-9]{40}", sha) and sha not in runs and run.isdigit(), origin)
        check(status in ("success", "failure", "in_progress"), status)
        linecov = "Pending"
        if covered or total:
            count, lines = int(covered), int(total)
            check(0 <= count <= lines and lines > 0, origin)
            linecov = f"{count:,} of {lines:,} ({100 * count / lines:.4f}%)"
        note.append(
            f"| [{sha[:9]}]({C_REPO}/tree/{sha}) | {origin} | [{status}]({C_REPO}/actions/runs/{run}) "
            f"| {linecov} | {context} |"
        )
        runs[sha] = run
    note.extend([
        "", "## Changes at and after the comparison", "",
        "Use these notes to identify rows to rerun against a newer candidate. An update here does not replace "
        "its pinned predecessor.", "",
    ])
    links = []
    ids = {row["id"] for row in records}
    for sha, pr, checks, oid, path, comment in source_records("changes.psv"):
        check(sha in runs and pr.isdigit() and set(checks.split()) <= ids, pr)
        check(re.fullmatch(r"[a-zA-Z0-9./_+-]+", path) and ".." not in path, pr)
        check(re.fullmatch("[a-f0-9]{40}", oid), oid)
        if sha == C_REV:
            check(c_tree[path][1] == oid, path)
        links.append([sha, oid, path])
        prs.add(pr)
        related = " ".join(ref(ident) for ident in checks.split())
        note.append(
            f"- [PR {pr}]({C_REPO}/pull/{pr}) at [{sha[:9]}]({C_REPO}/tree/{sha}) concerns {related}. "
            f"Review [{Path(path).name}]({C_REPO}/blob/{sha}/{path}). {comment}"
        )
    tsv("changes.tsv", ["Revision", "Git blob", "Path"], links)
    if not prs:
        note.append("No changes recorded in this snapshot.")
    note.extend([
        "", "## Offline link audit", "",
        "The generator checks pinned baseline paths against their Git trees. The changes table identifies later "
        "paths by revision and recorded blob. It checks the contents of the selected Clever tree, the AISIX typed "
        "router, provider-key definition and schema bundle against Git object IDs. The offline validator resolves "
        "generated links, checked line numbers, row anchors and table counts. CI and issue URLs are checked only for "
        "their declared identifiers. No network link checks are implied. See `verification.json` for counts, negative "
        "controls and report hashes.",
    ])
    md("evidence.md", note)
    return runs, prs


def recommendations():
    advice = {}
    rows = []
    choices = ("Close gap", "Retain design", "Environment check")
    for ids, kind, why in source_records("advice.psv"):
        check(kind in choices and len(why) > 50, ids)
        for ident in ids.split():
            check(ident not in advice, "duplicate recommendation " + ident)
            advice[ident] = (kind, why)
    differences = {row["id"] for row in records if row["status"] == "Difference"}
    check(set(advice) == differences, "unmapped difference " + str(differences ^ set(advice)))
    lines = [
        "# Recommendations for the 0.4.0 review", "",
        "[Source comparison](README.md) · [CI and later changes](evidence.md)", "",
        "These are engineering recommendations for review, with the reason and migration condition on each row. "
        "No recommendation is a compatibility waiver, an approval to omit a requirement or a release decision. "
        "Distinct differences can remain visible even where an additional mode has been implemented. "
        "Confirm the actual target and rerun on the frozen JVM candidate.", "",
        "- **Close gap** means add or recheck a missing capability or obtain a product decision before claiming compatibility.",
        "- **Retain design** suggests keeping a deliberate boundary and mapping client behavior or configuration. "
        "A conflicting requirement remains open until accepted.",
        "- **Environment check** requires the named service or deployment evidence. A controlled fixture alone cannot answer it.",
        "- **Controlled comparison** first needs a paired fixture or topology test. **Regression** retains a narrow "
        "source property for retesting.", "",
    ]
    needs_service = {"B16", "B20", "B24", "B26", "H20", "H23", "X06", "L05", "L06"}
    for row in records:
        if row["id"] in advice:
            kind, why = advice[row["id"]]
        elif row["status"] == "Verified":
            kind = "Regression"
            why = ("Retest the specific property above on the candidate. "
                   "Preserve the stated boundary when reporting the result.")
        elif row["id"] in needs_service:
            kind = "Environment check"
            why = ("Exercise a controlled contract first. Real service compatibility remains open until the named "
                   "account and deployment are authorized and tested.")
        else:
            kind = "Controlled comparison"
            why = ("Run the specified comparison with identical inputs and record both observed outcomes before "
                   "changing the release assessment.")
        row["recommendation"] = kind
        row["reason"] = why
        rows.append([row["id"], row["subject"], row["priority"], row["status"], kind, why, row["scope"]])
    for kind in (*choices, "Controlled comparison", "Regression"):
        selected = [row for row in records if row["recommendation"] == kind]
        lines.extend([f"## {kind} ({len(selected)})", ""])
        if kind in choices:
            lines.extend(["| Item | Priority | Behavior | Reason and next check |", "| --- | --- | --- | --- |"])
            for row in selected:
                lines.append(f'| {ref(row["id"])} | {row["priority"]} | {row["subject"]} | {row["reason"]} |')
        else:
            lines.append(" ".join(ref(row["id"]) for row in selected))
        lines.append("")
    md("recommendations.md", lines)
    tsv("recommendations.tsv", [
        "ID", "Behavior", "Priority", "Verdict", "0.4.0 recommendation", "Reason", "Exact source scope or test needed",
    ], rows)
    print("Difference recommendations", dict(Counter(kind for kind, _ in advice.values())))


def main():
    curated()
    try:
        routes()
    except (ValueError, KeyError, CheckFailure) as exc:
        problems.append(f"Routes {exc}")
    if problems:
        print("\n".join(problems))
        raise CheckFailure(str(len(problems)) + " invalid checks")
    check_preserved()
    recommendations()
    render()
    schemas()
    selectors()
    md("inventory.md", fixture_index(inventory()))
    home()
    from validate import validate
    validate(*separate_evidence())
    print("Checks reviewed", len(records), dict(Counter(row["status"] for row in records)))

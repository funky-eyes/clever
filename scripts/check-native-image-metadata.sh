#!/usr/bin/env sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
META="$ROOT/core/src/main/resources/META-INF/native-image/icu.funkye/clever/reachability-metadata.json"
python3 - "$META" <<'PY'
import json, pathlib, sys
p = pathlib.Path(sys.argv[1])
data = json.loads(p.read_text())
reflection = data.get("reflection", [])
actual = set()
for item in reflection:
    type_value = item.get("type") if isinstance(item, dict) else None
    if isinstance(type_value, dict) and isinstance(type_value.get("proxy"), list):
        actual.add(tuple(type_value["proxy"]))
expected = {
    ("java.sql.Connection",),
    ("java.sql.Statement",),
    ("java.sql.PreparedStatement",),
    ("java.sql.CallableStatement",),
}
missing = expected - actual
if missing:
    raise SystemExit(f"missing proxy registrations: {sorted(missing)}")

reflection_types = {
    item.get("type")
    for item in reflection
    if isinstance(item, dict) and isinstance(item.get("type"), str)
}
required_reflection_types = {
    "icu.funkye.clever.server.NettyChannelMetricsHandler",
    "icu.funkye.clever.server.HttpRequestDispatcher",
    "icu.funkye.clever.server.HttpProtocolNegotiationHandler",
    "icu.funkye.clever.server.Http3RequestDispatcher",
}
missing_reflection_types = required_reflection_types - reflection_types
if missing_reflection_types:
    raise SystemExit(
        f"missing reflection type registrations: {sorted(missing_reflection_types)}"
    )

resources = data.get("resources", [])
globs = {x.get("glob") for x in resources if isinstance(x, dict)}
for required in ("META-INF/services/**", "logback.xml", "static/**"):
    if required not in globs:
        raise SystemExit(f"missing resource glob: {required}")
if "**/**.sql" in globs:
    raise SystemExit("stale SQL resource glob must not be present; migrations are embedded in Java")
legacy = [p.parent / "proxy-config.json", p.parent / "resource-config.json"]
if any(x.exists() for x in legacy):
    raise SystemExit("legacy split native metadata must not coexist with reachability-metadata.json")
print("native-image metadata: OK")
PY

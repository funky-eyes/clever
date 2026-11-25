#!/usr/bin/env sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
META="$ROOT/core/src/main/resources/META-INF/native-image/icu.funkye/clever/reachability-metadata.json"
JNI="$ROOT/core/src/main/resources/META-INF/native-image/icu.funkye/clever/jni-config.json"
python3 - "$META" "$JNI" "$ROOT/core/src/main/java" <<'PY'
import json, pathlib, re, sys
p = pathlib.Path(sys.argv[1])
jni_path = pathlib.Path(sys.argv[2])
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
logback_methods = {
    (item.get("type"), method.get("name"), tuple(method.get("parameterTypes", [])))
    for item in reflection
    if isinstance(item, dict) and item.get("condition", {}).get("typeReached") == "ch.qos.logback.classic.LoggerContext"
    for method in item.get("methods", [])
    if isinstance(method, dict)
}
required_logback_methods = {
    ("ch.qos.logback.classic.AsyncAppender", "<init>", ()),
    ("ch.qos.logback.core.hook.DefaultShutdownHook", "<init>", ()),
    ("ch.qos.logback.core.status.OnErrorConsoleStatusListener", "<init>", ()),
    ("ch.qos.logback.core.AsyncAppenderBase", "setQueueSize", ("int",)),
    ("ch.qos.logback.core.AsyncAppenderBase", "setDiscardingThreshold", ("int",)),
    ("ch.qos.logback.core.AsyncAppenderBase", "setNeverBlock", ("boolean",)),
    ("ch.qos.logback.core.AsyncAppenderBase", "setMaxFlushTime", ("int",)),
    ("ch.qos.logback.core.rolling.RollingFileAppender", "<init>", ()),
    ("ch.qos.logback.core.rolling.RollingFileAppender", "setFile", ("java.lang.String",)),
    ("ch.qos.logback.core.rolling.RollingFileAppender", "setRollingPolicy", ("ch.qos.logback.core.rolling.RollingPolicy",)),
    ("ch.qos.logback.core.rolling.RollingFileAppender", "setTriggeringPolicy", ("ch.qos.logback.core.rolling.TriggeringPolicy",)),
    ("ch.qos.logback.core.rolling.FixedWindowRollingPolicy", "<init>", ()),
    ("ch.qos.logback.core.rolling.FixedWindowRollingPolicy", "setMinIndex", ("int",)),
    ("ch.qos.logback.core.rolling.FixedWindowRollingPolicy", "setMaxIndex", ("int",)),
    ("ch.qos.logback.core.rolling.RollingPolicyBase", "setFileNamePattern", ("java.lang.String",)),
    ("ch.qos.logback.core.rolling.RollingPolicyBase", "setParent", ("ch.qos.logback.core.FileAppender",)),
    ("ch.qos.logback.core.rolling.SizeBasedTriggeringPolicy", "<init>", ()),
    ("ch.qos.logback.core.rolling.SizeBasedTriggeringPolicy", "setMaxFileSize", ("ch.qos.logback.core.util.FileSize",)),
    ("ch.qos.logback.core.util.FileSize", "valueOf", ("java.lang.String",)),
}
if required_logback_methods - logback_methods:
    raise SystemExit("missing scoped AsyncAppender metadata: " + str(sorted(required_logback_methods - logback_methods)))
jni = json.loads(jni_path.read_text())
jni_methods = {
    (item.get("name"), method.get("name"), tuple(method.get("parameterTypes", [])))
    for item in jni
    if isinstance(item, dict)
    for method in item.get("methods", [])
    if isinstance(method, dict)
}
required_jni_methods = {
    ("java.net.InetAddress", "getByAddress", ("byte[]",)),
    ("java.net.Inet4Address", "getByAddress", ("byte[]",)),
}
missing_jni_methods = required_jni_methods - jni_methods
if missing_jni_methods:
    raise SystemExit("missing Netty QUIC JNI registrations: " + str(sorted(missing_jni_methods)))

logback_metadata_path = p.parents[2] / "ch.qos.logback" / "logback-core" / "reachability-metadata.json"
if not logback_metadata_path.is_file():
    raise SystemExit(f"missing scoped Logback Native Image metadata: {logback_metadata_path}")
logback_metadata = json.loads(logback_metadata_path.read_text())
# Logback asks Encoder.getMethod("valueOf", String.class) while parsing logback.xml.
# Encoder has no such method: register the queried type only so GraalVM can
# return the normal NoSuchMethodException, not an unregistered-method error.
expected_logback = {
    "condition": {
        "typeReached": "ch.qos.logback.core.joran.util.StringToObjectConverter",
    },
    "type": "ch.qos.logback.core.encoder.Encoder",
}
if logback_metadata != {"reflection": [expected_logback]}:
    raise SystemExit("Logback Encoder metadata must remain conditionally scoped and type-only")

source_root = pathlib.Path(sys.argv[3])
handler_bases = (
    "ChannelInboundHandlerAdapter",
    "ChannelOutboundHandlerAdapter",
    "ChannelDuplexHandler",
    "SimpleChannelInboundHandler",
    "ApplicationProtocolNegotiationHandler",
    "Http3RequestStreamInboundHandler",
    "HttpObjectAggregator",
    "ChannelInitializer",
)
handler_pattern = re.compile(
    r"(?m)^(?:public\s+)?(?:final\s+)?class\s+([A-Za-z0-9_]+)\s+extends\s+("
    + "|".join(handler_bases)
    + r")\b"
)
package_pattern = re.compile(r"(?m)^package\s+([A-Za-z0-9_.]+)\s*;")
required_reflection_types = set()
for source in source_root.rglob("*.java"):
    source_text = source.read_text(errors="replace")
    package_match = package_pattern.search(source_text)
    if package_match is None:
        continue
    package_name = package_match.group(1)
    for handler_match in handler_pattern.finditer(source_text):
        required_reflection_types.add(f"{package_name}.{handler_match.group(1)}")

missing_reflection_types = required_reflection_types - reflection_types
if missing_reflection_types:
    raise SystemExit(
        "missing reflection type registrations for custom Netty handlers: "
        + str(sorted(missing_reflection_types))
    )

resources = data.get("resources", [])
globs = {x.get("glob") for x in resources if isinstance(x, dict)}
required_resources = (
    "clever-defaults.properties",
    "META-INF/services/**",
    "logback-test.scmo",
    "logback.scmo",
    "logback-test.xml",
    "logback.xml",
    "logback-console.xml",
    "logback-file.xml",
    "static/**",
)
for required in required_resources:
    if required not in globs:
        raise SystemExit(f"missing resource glob: {required}")
if "**/**.sql" in globs:
    raise SystemExit("stale SQL resource glob must not be present; migrations are embedded in Java")
legacy = [p.parent / "proxy-config.json", p.parent / "resource-config.json"]
if any(x.exists() for x in legacy):
    raise SystemExit("legacy split native metadata must not coexist with reachability-metadata.json")
print("native-image metadata: OK")
PY

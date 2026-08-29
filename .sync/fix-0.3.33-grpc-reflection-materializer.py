from pathlib import Path

path = Path('/tmp/implement-0.3.33-grpc-reflection.py')
text = path.read_text(encoding='utf-8')
needle = 'replace("core/src/main/java/icu/funkye/clever/upstream/UpstreamTargetPolicy.java", old_host_port, new_host_port)'
replacement = '''policy_path = Path("core/src/main/java/icu/funkye/clever/upstream/UpstreamTargetPolicy.java")
policy_text = policy_path.read_text(encoding="utf-8")
policy_start = policy_text.index("    /** Applies the same SSRF policy to non-HTTP upstreams addressed as host + port, such as gRPC. */\\n    public void validateHostPort")
policy_end = policy_text.index("\\n    public URI validate", policy_start)
policy_path.write_text(policy_text[:policy_start] + new_host_port + policy_text[policy_end:], encoding="utf-8")'''
if needle not in text:
    raise SystemExit('reflection materializer replacement anchor not found')
text = text.replace(needle, replacement, 1)

# Preserve the public DatabaseDialect SPI: third-party dialect implementations compiled against the previous
# interface must not be forced to implement a method merely because the gRPC extension needs large text.
abstract_large_text = '    String largeTextType();\\n}'
default_large_text = '    default String largeTextType() { return "TEXT"; }\\n}'
if abstract_large_text not in text:
    raise SystemExit('DatabaseDialect compatibility repair anchor not found')
text = text.replace(abstract_large_text, default_large_text, 1)

# The replacement body is a Python triple-quoted string. It needs four source backslashes to
# materialize the two-backslash Java character literal ('\\\\'); two source backslashes would
# materialize the invalid Java literal ('\\'). Patch both source snippets defensively.
java_backslash_source = r"c == '\\' || c == '@'"
java_backslash_fixed = r"c == '\\\\' || c == '@'"
if java_backslash_source not in text:
    raise SystemExit('Java backslash literal repair anchor not found')
text = text.replace(java_backslash_source, java_backslash_fixed)

# The Native dynamic-feature scanner deliberately treats generic getField(...) calls as possible reflection.
# This is protobuf generated-list access, not java.lang.reflect; use the equivalent list accessor so the
# inventory stays strict without adding a false allowlist entry.
old = 'scalarOrRef(message.getField(1))'
new = 'scalarOrRef(message.getFieldList().get(1))'
if old not in text:
    raise SystemExit('protobuf field-access rewrite anchor not found')
path.write_text(text.replace(old, new, 1), encoding='utf-8')

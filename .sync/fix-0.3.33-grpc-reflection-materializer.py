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
path.write_text(text.replace(needle, replacement, 1), encoding='utf-8')

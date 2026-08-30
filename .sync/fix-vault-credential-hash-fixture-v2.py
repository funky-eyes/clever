from pathlib import Path

path = Path('core/src/test/java/icu/funkye/clever/upstream/VaultPerUserCredentialProviderTest.java')
text = path.read_text()
old = 'https://vault.example:8200/v1/secret/data/contextforge/oauth/team-a/ea599f24410ef778/alice%40example.com'
new = 'https://vault.example:8200/v1/secret/data/contextforge/oauth/team-a/e951c63c7f42f0af/alice%40example.com'
if old not in text:
    raise SystemExit('missing stale Vault URL hash fixture')
path.write_text(text.replace(old, new, 1))
print('fixed Vault path hash fixture to the actual SHA-256 prefix for https://mcp.example.com/path')

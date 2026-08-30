from pathlib import Path

path = Path('core/src/test/java/icu/funkye/clever/plugins/ExternalMcpPluginSettingsTest.java')
text = path.read_text()
old = '"[{\\\"name\\\":\\\"p\\\",\\\"url\\\":\\\"https://example.com/mcp\\\",\\\"hooks\\\":[\\\"http_pre_request\\\"]}]", null))'
new = '"[{\\\"name\\\":\\\"p\\\",\\\"url\\\":\\\"https://example.com/mcp\\\",\\\"hooks\\\":[\\\"http_auth_resolve_user\\\"]}]", null))'
if old not in text:
    raise SystemExit('unsupported-hook fixture anchor missing')
path.write_text(text.replace(old, new, 1))
print('updated unsupported external hook fixture to http_auth_resolve_user')

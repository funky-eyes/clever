from pathlib import Path
import sys

path = Path(sys.argv[1] if len(sys.argv) > 1 else '/tmp/implement-password-reset.py')
text = path.read_text(encoding='utf-8')
start_marker = '# Schema regression checks without changing core migration version expectations.\n'
end_marker = "anchor = '''    private static void assertPortableHashColumns(DataSource ds) throws Exception {\\n'''"
start = text.find(start_marker)
end = text.find(end_marker, start)
if start < 0 or end < 0 or end <= start:
    raise SystemExit('password reset schema materializer section not found')
new_block = """# Schema regression checks without changing core migration version expectations.
text = read('core/src/test/java/icu/funkye/clever/persistence/JdbcSchemaMigratorTest.java')
needle = \"        assertProviderNeutralTaskBinding(ds);\\n        assertMigrationHistory(ds);\\n\"
replacement = \"        assertProviderNeutralTaskBinding(ds);\\n        assertPasswordResetSchema(ds);\\n        assertMigrationHistory(ds);\\n\"
if text.count(needle) != 2:
    raise SystemExit(f'expected MySQL and PostgreSQL schema assertion anchors; count={text.count(needle)}')
write('core/src/test/java/icu/funkye/clever/persistence/JdbcSchemaMigratorTest.java', text.replace(needle, replacement))
"""
text = text[:start] + new_block + text[end:]
# SSLSocketFactory.getDefault() is declared through SocketFactory, so STARTTLS wrapping needs the concrete cast.
old_tls = 'SSLSocket tls = (SSLSocket) SSLSocketFactory.getDefault().createSocket(socket,'
new_tls = 'SSLSocket tls = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(socket,'
if text.count(old_tls) != 1:
    raise SystemExit(f'expected one STARTTLS socket wrapper; count={text.count(old_tls)}')
text = text.replace(old_tls, new_tls, 1)
# PasswordResetApi is emitted from a normal Python triple-quoted string, so only those Java NUL char literals
# need a doubled backslash in the materializer source. Raw-string SMTP/tests already preserve the correct escape.
for old_char, new_char in [
    (r"Arrays.fill(replacement, '\0');", r"Arrays.fill(replacement, '\\0');"),
    (r"Arrays.fill(confirmation, '\0');", r"Arrays.fill(confirmation, '\\0');"),
]:
    if text.count(old_char) != 1:
        raise SystemExit(f'expected one password-reset char literal anchor: {old_char!r}; count={text.count(old_char)}')
    text = text.replace(old_char, new_char, 1)
path.write_text(text, encoding='utf-8')
print('repaired password reset schema/materialized Java source')

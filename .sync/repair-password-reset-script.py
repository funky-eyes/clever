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
path.write_text(text[:start] + new_block + text[end:], encoding='utf-8')
print('repaired password reset schema materializer')

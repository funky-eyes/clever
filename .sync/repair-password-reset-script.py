from pathlib import Path
import sys

path = Path(sys.argv[1] if len(sys.argv) > 1 else '/tmp/implement-password-reset.py')
text = path.read_text(encoding='utf-8')
old = r'''# Schema regression checks without changing core migration version expectations.
replace_once('core/src/test/java/icu/funkye/clever/persistence/JdbcSchemaMigratorTest.java',
'''        assertProviderNeutralTaskBinding(ds);\n        assertMigrationHistory(ds);\n''',
'''        assertProviderNeutralTaskBinding(ds);\n        assertPasswordResetSchema(ds);\n        assertMigrationHistory(ds);\n''')
# replace second occurrence manually after first replacement
text = read('core/src/test/java/icu/funkye/clever/persistence/JdbcSchemaMigratorTest.java')
needle = '''        assertProviderNeutralTaskBinding(ds);\n        assertMigrationHistory(ds);\n'''
if text.count(needle) != 1: raise SystemExit('second schema assertion anchor missing')
text = text.replace(needle, '''        assertProviderNeutralTaskBinding(ds);\n        assertPasswordResetSchema(ds);\n        assertMigrationHistory(ds);\n''', 1)
'''
new = r'''# Schema regression checks without changing core migration version expectations.
text = read('core/src/test/java/icu/funkye/clever/persistence/JdbcSchemaMigratorTest.java')
needle = '''        assertProviderNeutralTaskBinding(ds);\n        assertMigrationHistory(ds);\n'''
replacement = '''        assertProviderNeutralTaskBinding(ds);\n        assertPasswordResetSchema(ds);\n        assertMigrationHistory(ds);\n'''
if text.count(needle) != 2:
    raise SystemExit(f'expected MySQL and PostgreSQL schema assertion anchors; count={text.count(needle)}')
write('core/src/test/java/icu/funkye/clever/persistence/JdbcSchemaMigratorTest.java', text.replace(needle, replacement))
'''
if text.count(old) != 1:
    raise SystemExit('faulty schema materializer block not found exactly once')
path.write_text(text.replace(old, new, 1), encoding='utf-8')
print('repaired password reset schema materializer')

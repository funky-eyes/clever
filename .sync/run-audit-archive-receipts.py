from pathlib import Path

source_path = Path('.sync/implement-audit-archive-receipts.py')
source = source_path.read_text()
old = '''# Schema migration tests.
replace_once(
    'core/src/test/java/icu/funkye/clever/persistence/JdbcSchemaMigratorTest.java',
    '''        assertProviderNeutralServerAssociation(ds);\\n        assertMigrationHistory(ds);\\n''',
    '''        assertProviderNeutralServerAssociation(ds);\\n        assertAuditArchiveReceiptSchema(ds);\\n        assertMigrationHistory(ds);\\n''')
# Same anchor occurs twice; replace the remaining MySQL case.
replace_once(
    'core/src/test/java/icu/funkye/clever/persistence/JdbcSchemaMigratorTest.java',
    '''        assertProviderNeutralServerAssociation(ds);\\n        assertMigrationHistory(ds);\\n''',
    '''        assertProviderNeutralServerAssociation(ds);\\n        assertAuditArchiveReceiptSchema(ds);\\n        assertMigrationHistory(ds);\\n''')
'''
new = '''# Schema migration tests.
p = root / 'core/src/test/java/icu/funkye/clever/persistence/JdbcSchemaMigratorTest.java'
text = p.read_text()
anchor = "        assertProviderNeutralServerAssociation(ds);\\n        assertMigrationHistory(ds);\\n"
replacement = "        assertProviderNeutralServerAssociation(ds);\\n        assertAuditArchiveReceiptSchema(ds);\\n        assertMigrationHistory(ds);\\n"
if text.count(anchor) != 2:
    raise SystemExit(f'JdbcSchemaMigratorTest.java: expected two schema assertion anchors, found {text.count(anchor)}')
p.write_text(text.replace(anchor, replacement, 2))
'''
if source.count(old) != 1:
    raise SystemExit('archive receipt materializer wrapper anchor mismatch')
source = source.replace(old, new, 1)
exec(compile(source, str(source_path), 'exec'))

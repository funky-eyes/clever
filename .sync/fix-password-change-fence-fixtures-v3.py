from pathlib import Path


def replace_once(path, old, new):
    p = Path(path)
    text = p.read_text(encoding='utf-8')
    count = text.count(old)
    if count != 1:
        raise SystemExit(f'expected one anchor in {path}, got {count}: {old[:120]!r}')
    p.write_text(text.replace(old, new, 1), encoding='utf-8')

replace_once(
    'core/src/test/java/icu/funkye/clever/auth/PasswordApiE2ETest.java',
    'new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2, List.of(new AuthJdbcModule())).migrate();',
    'new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();')

replace_once(
    'core/src/test/java/icu/funkye/clever/persistence/JdbcSessionTokenCrossDatabaseTest.java',
    '        store.create(record);\n',
    '        assertThat(store.createForUserVersion(record, 0)).isTrue();\n')

print('fixed password-change fence test compile fixtures')

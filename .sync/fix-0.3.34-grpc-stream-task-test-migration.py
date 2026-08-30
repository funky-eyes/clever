from pathlib import Path
path = Path('core/src/test/java/icu/funkye/clever/grpc/GrpcStreamTaskServiceTest.java')
text = path.read_text()
old = 'new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.H2, List.of(new GrpcJdbcModule())).migrate();'
if text.count(old) != 1:
    raise SystemExit('expected one explicit module migrator call')
text = text.replace(old, 'new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.H2).migrate();', 1)
text = text.replace('import icu.funkye.clever.persistence.GrpcJdbcModule;\n', '')
path.write_text(text)

from pathlib import Path

path = Path('core/src/test/java/icu/funkye/clever/tasks/JdbcTaskStoreLeaseTest.java')
text = path.read_text()
old = '''        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {\n            s.execute("""\n                    CREATE TABLE clever_task_binding (\n'''
new = '''        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {\n            // DB_CLOSE_DELAY=-1 deliberately keeps the in-memory database alive across pooled connections;\n            // reset this test-owned table so independent test methods never inherit a previous fixture.\n            s.execute("DROP TABLE IF EXISTS clever_task_binding");\n            s.execute("""\n                    CREATE TABLE clever_task_binding (\n'''
if old not in text:
    raise SystemExit('test setup anchor not found')
path.write_text(text.replace(old, new, 1))

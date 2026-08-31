from pathlib import Path
p = Path('core/src/test/java/icu/funkye/clever/persistence/JdbcCrossDatabaseIntegrationTest.java')
s = p.read_text()
old = 'import static org.assertj.core.api.Assertions.assertThat;\n'
new = 'import static org.assertj.core.api.Assertions.assertThat;\nimport static org.assertj.core.api.Assertions.assertThatThrownBy;\n'
if new in s:
    print('secret write fence assertion import already present')
elif old in s:
    p.write_text(s.replace(old, new, 1))
    print('added secret write fence assertion import')
else:
    raise SystemExit('JdbcCrossDatabaseIntegrationTest assertion import changed')

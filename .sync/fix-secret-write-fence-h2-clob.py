from pathlib import Path
p = Path('core/src/main/java/icu/funkye/clever/security/JdbcSecretReencryptionService.java')
s = p.read_text()
old = '''        StringBuilder expression = new StringBuilder(column).append(" IS NULL OR ").append(column).append("='' ");\n'''
new = '''        StringBuilder expression = new StringBuilder(column).append(" IS NULL OR CHAR_LENGTH(").append(column).append(")=0 ");\n'''
if old not in s:
    raise SystemExit('secret write fence empty-value expression changed')
p.write_text(s.replace(old, new, 1))
print('fixed secret write fence empty-value predicate for H2 CLOB portability')

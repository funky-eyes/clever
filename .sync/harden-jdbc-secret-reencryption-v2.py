from pathlib import Path

p = Path('core/src/test/java/icu/funkye/clever/security/JdbcSecretReencryptionServiceTest.java')
s = p.read_text()
old = '''        assertThatThrownBy(service::verifyDecryptable)\n                .isInstanceOf(IllegalArgumentException.class);\n'''
new = '''        assertThatThrownBy(service::verifyDecryptable)\n                .isInstanceOf(IllegalStateException.class)\n                .hasMessageContaining("Unable to decrypt secret");\n'''
if old not in s:
    raise SystemExit('integrity fail-closed assertion changed')
s = s.replace(old, new, 1)
p.write_text(s)
print('fixed integrity audit assertion to match fail-closed decrypt semantics')

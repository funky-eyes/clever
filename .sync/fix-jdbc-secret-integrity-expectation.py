from pathlib import Path

path = Path('core/src/test/java/icu/funkye/clever/security/JdbcSecretReencryptionServiceTest.java')
text = path.read_text()
old = '''        assertThatThrownBy(service::verifyDecryptable)\n                .isInstanceOf(IllegalArgumentException.class);\n'''
new = '''        assertThatThrownBy(service::verifyDecryptable)\n                .isInstanceOf(IllegalStateException.class)\n                .hasMessageContaining("Unable to decrypt secret");\n'''
if old not in text:
    raise SystemExit('integrity expectation insertion point changed')
path.write_text(text.replace(old, new, 1))
print('aligned integrity audit test with SecretCipher fail-closed contract')

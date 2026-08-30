from pathlib import Path

path = Path('core/src/test/java/icu/funkye/clever/security/SecretCipherRotationTest.java')
text = path.read_text()
anchor = '''    @Test void missingHistoricalKeyFailsClosedWithoutPlaintextFallback() {\n'''
addition = r'''    @Test void actualLegacyV1EnvelopeDecryptsWithHistoricalKeyAndMigratesToCurrentV2() throws Exception {
        String legacy = legacyV1(OLD, "legacy-secret");
        assertThat(legacy).startsWith("v1:");

        SecretCipher rotated = SecretCipher.forTest(NEW, OLD);
        assertThat(rotated.decrypt(legacy)).isEqualTo("legacy-secret");
        assertThat(rotated.needsReencrypt(legacy)).isTrue();
        String migrated = rotated.reencryptIfNeeded(legacy);
        assertThat(migrated).startsWith("v2:");
        assertThat(rotated.needsReencrypt(migrated)).isFalse();
        assertThat(rotated.decrypt(migrated)).isEqualTo("legacy-secret");

        SecretCipher withoutHistoricalKey = SecretCipher.forTest(NEW);
        assertThatThrownBy(() -> withoutHistoricalKey.decrypt(legacy))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Unable to decrypt legacy secret with configured keyring");
    }

'''
if anchor not in text:
    raise SystemExit('missing SecretCipherRotationTest anchor')
text = text.replace(anchor, addition + anchor, 1)
helper_anchor = '''    private static byte[] bytes(int start) {\n'''
helper = r'''    private static String legacyV1(String base64Key, String plaintext) throws Exception {
        byte[] key = Base64.getDecoder().decode(base64Key);
        byte[] nonce = new byte[] {0,1,2,3,4,5,6,7,8,9,10,11};
        javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, new javax.crypto.spec.SecretKeySpec(key, "AES"),
                new javax.crypto.spec.GCMParameterSpec(128, nonce));
        byte[] encrypted = cipher.doFinal(plaintext.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        byte[] envelope = new byte[nonce.length + encrypted.length];
        System.arraycopy(nonce, 0, envelope, 0, nonce.length);
        System.arraycopy(encrypted, 0, envelope, nonce.length, encrypted.length);
        return "v1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(envelope);
    }

'''
if helper_anchor not in text:
    raise SystemExit('missing helper anchor')
text = text.replace(helper_anchor, helper + helper_anchor, 1)
path.write_text(text)
print('hardened SecretCipher rotation with a byte-compatible legacy v1 AES-GCM fixture')

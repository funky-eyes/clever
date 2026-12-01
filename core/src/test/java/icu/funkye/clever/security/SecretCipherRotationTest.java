package icu.funkye.clever.security;

import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

final class SecretCipherRotationTest {
    private static final String OLD = Base64.getEncoder().encodeToString(bytes(1));
    private static final String NEW = Base64.getEncoder().encodeToString(bytes(33));

    @Test
    void newWritesUseVersionedKeyIdAndOldV2CanBeReadAndReencrypted() {
        SecretCipher oldCipher = SecretCipher.forTest(OLD);
        String oldEnvelope = oldCipher.encrypt("secret-value");
        assertThat(oldEnvelope).startsWith("v2:");

        SecretCipher rotated = SecretCipher.forTest(NEW, OLD);
        assertThat(rotated.decrypt(oldEnvelope)).isEqualTo("secret-value");
        assertThat(rotated.needsReencrypt(oldEnvelope)).isTrue();
        String rewritten = rotated.reencryptIfNeeded(oldEnvelope);
        assertThat(rewritten).startsWith("v2:").isNotEqualTo(oldEnvelope);
        assertThat(rotated.needsReencrypt(rewritten)).isFalse();
        assertThat(rotated.decrypt(rewritten)).isEqualTo("secret-value");
    }

    @Test
    void actualLegacyV1EnvelopeDecryptsWithHistoricalKeyAndMigratesToCurrentV2() throws Exception {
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

    @Test
    void missingHistoricalKeyFailsClosedWithoutPlaintextFallback() {
        String oldEnvelope = SecretCipher.forTest(OLD).encrypt("do-not-leak");
        SecretCipher rotatedWithoutOldKey = SecretCipher.forTest(NEW);
        assertThatThrownBy(() -> rotatedWithoutOldKey.decrypt(oldEnvelope))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No configured key can decrypt secret envelope key-id");
    }

    @Test
    void currentEnvelopeIsStableAndUnsupportedPlaintextIsRejected() {
        SecretCipher cipher = SecretCipher.forTest(NEW, OLD);
        String current = cipher.encrypt("secret-value");
        assertThat(cipher.reencryptIfNeeded(current)).isSameAs(current);
        assertThatThrownBy(() -> cipher.decrypt("plaintext-secret"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported secret envelope");
    }

    @Test
    void scopedEnvelopeUsesHistoricalKeysAndIsIsolatedFromCredentialEnvelopes() {
        SecretCipher oldCipher = SecretCipher.forTest(OLD);
        String scoped = oldCipher.seal("responses:tenant:caller", "response-binding");
        SecretCipher rotated = SecretCipher.forTest(NEW, OLD);
        assertThat(rotated.open("responses:tenant:caller", scoped)).contains("response-binding");
        assertThat(rotated.open("responses:other:caller", scoped)).isEmpty();
        assertThat(rotated.open("responses:tenant:caller", oldCipher.encrypt("not-an-affinity-id")))
                .isEmpty();
        assertThat(SecretCipher.forTest(NEW).open("responses:tenant:caller", scoped))
                .isEmpty();
        assertThatThrownBy(() -> rotated.decrypt(scoped)).isInstanceOf(IllegalStateException.class);
    }

    private static String legacyV1(String base64Key, String plaintext) throws Exception {
        byte[] key = Base64.getDecoder().decode(base64Key);
        byte[] nonce = new byte[] {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11};
        javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(
                javax.crypto.Cipher.ENCRYPT_MODE,
                new javax.crypto.spec.SecretKeySpec(key, "AES"),
                new javax.crypto.spec.GCMParameterSpec(128, nonce));
        byte[] encrypted = cipher.doFinal(plaintext.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        byte[] envelope = new byte[nonce.length + encrypted.length];
        System.arraycopy(nonce, 0, envelope, 0, nonce.length);
        System.arraycopy(encrypted, 0, envelope, nonce.length, encrypted.length);
        return "v1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(envelope);
    }

    private static byte[] bytes(int start) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) out[i] = (byte) (start + i);
        return out;
    }
}

from pathlib import Path

ROOT = Path('.')
P = ROOT / 'core/src/main/java/icu/funkye/clever/security/SecretCipher.java'
P.write_text(r'''package icu.funkye.clever.security;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** AES-256-GCM envelope encryption with backward-compatible key rotation. */
public final class SecretCipher {
    private static final String V1_PREFIX = "v1:";
    private static final String V2_PREFIX = "v2:";
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private final KeyEntry current;
    private final List<KeyEntry> readers;
    private final SecureRandom random = new SecureRandom();

    private SecretCipher(KeyEntry current, List<KeyEntry> readers) {
        this.current = current;
        this.readers = List.copyOf(readers);
    }

    /**
     * Keeps the existing API stable. The supplied key is the active write key. Optional historical keys are read
     * from CLEVER_ENCRYPTION_PREVIOUS_KEYS as a comma-separated list of Base64/Base64URL AES-256 keys.
     */
    public static SecretCipher fromBase64(Optional<String> configuredKey) {
        if (configuredKey.isEmpty()) return new SecretCipher(null, List.of());
        KeyEntry active = entry(configuredKey.orElseThrow(), "CLEVER_ENCRYPTION_KEY");
        ArrayList<KeyEntry> readers = new ArrayList<>();
        readers.add(active);
        String previous = System.getenv("CLEVER_ENCRYPTION_PREVIOUS_KEYS");
        if (previous != null && !previous.isBlank()) {
            for (String raw : previous.split(",")) {
                if (raw == null || raw.isBlank()) continue;
                KeyEntry candidate = entry(raw.trim(), "CLEVER_ENCRYPTION_PREVIOUS_KEYS");
                if (readers.stream().noneMatch(existing -> existing.id().equals(candidate.id()))) readers.add(candidate);
            }
        }
        return new SecretCipher(active, readers);
    }

    static SecretCipher forTest(String currentKey, String... previousKeys) {
        KeyEntry active = currentKey == null ? null : entry(currentKey, "currentKey");
        ArrayList<KeyEntry> readers = new ArrayList<>();
        if (active != null) readers.add(active);
        if (previousKeys != null) {
            for (String raw : previousKeys) {
                if (raw == null || raw.isBlank()) continue;
                KeyEntry candidate = entry(raw, "previousKey");
                if (readers.stream().noneMatch(existing -> existing.id().equals(candidate.id()))) readers.add(candidate);
            }
        }
        return new SecretCipher(active, readers);
    }

    public boolean configured() { return current != null; }

    public String encrypt(String plaintext) {
        if (plaintext == null || plaintext.isBlank()) return null;
        if (current == null) throw new IllegalStateException(
                "CLEVER_ENCRYPTION_KEY is required before persisting upstream credentials/headers");
        return V2_PREFIX + current.id() + ":" + encryptPayload(current.key(), plaintext);
    }

    public String decrypt(String encoded) {
        if (encoded == null || encoded.isBlank()) return null;
        if (current == null) throw new IllegalStateException("CLEVER_ENCRYPTION_KEY is required to decrypt persisted credentials");
        if (encoded.startsWith(V2_PREFIX)) return decryptV2(encoded);
        if (encoded.startsWith(V1_PREFIX)) return decryptV1(encoded.substring(V1_PREFIX.length()));
        throw new IllegalArgumentException("Unsupported secret envelope");
    }

    /** True when the value should be rewritten with the current active key/envelope. */
    public boolean needsReencrypt(String encoded) {
        if (encoded == null || encoded.isBlank()) return false;
        if (current == null) throw new IllegalStateException("CLEVER_ENCRYPTION_KEY is required to inspect persisted credentials");
        if (encoded.startsWith(V1_PREFIX)) return true;
        if (!encoded.startsWith(V2_PREFIX)) throw new IllegalArgumentException("Unsupported secret envelope");
        int idEnd = encoded.indexOf(':', V2_PREFIX.length());
        if (idEnd <= V2_PREFIX.length()) throw new IllegalArgumentException("Invalid secret envelope");
        return !current.id().equals(encoded.substring(V2_PREFIX.length(), idEnd));
    }

    /** Decrypts an old envelope and rewrites it under the active key; current envelopes are returned unchanged. */
    public String reencryptIfNeeded(String encoded) {
        return needsReencrypt(encoded) ? encrypt(decrypt(encoded)) : encoded;
    }

    private String decryptV2(String encoded) {
        int idEnd = encoded.indexOf(':', V2_PREFIX.length());
        if (idEnd <= V2_PREFIX.length() || idEnd == encoded.length() - 1)
            throw new IllegalArgumentException("Invalid secret envelope");
        String id = encoded.substring(V2_PREFIX.length(), idEnd);
        KeyEntry key = readers.stream().filter(entry -> entry.id().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalStateException("No configured key can decrypt secret envelope key-id " + id));
        return decryptPayload(key.key(), encoded.substring(idEnd + 1));
    }

    private String decryptV1(String payload) {
        IllegalStateException last = null;
        for (KeyEntry key : readers) {
            try { return decryptPayload(key.key(), payload); }
            catch (IllegalStateException e) { last = e; }
        }
        throw new IllegalStateException("Unable to decrypt legacy secret with configured keyring", last);
    }

    private String encryptPayload(SecretKeySpec key, String plaintext) {
        try {
            byte[] nonce = new byte[NONCE_BYTES];
            random.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] envelope = new byte[nonce.length + encrypted.length];
            System.arraycopy(nonce, 0, envelope, 0, nonce.length);
            System.arraycopy(encrypted, 0, envelope, nonce.length, encrypted.length);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(envelope);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to encrypt secret", e);
        }
    }

    private static String decryptPayload(SecretKeySpec key, String payload) {
        try {
            byte[] envelope = Base64.getUrlDecoder().decode(payload);
            if (envelope.length <= NONCE_BYTES) throw new IllegalArgumentException("Invalid secret envelope");
            byte[] nonce = new byte[NONCE_BYTES];
            byte[] encrypted = new byte[envelope.length - NONCE_BYTES];
            System.arraycopy(envelope, 0, nonce, 0, NONCE_BYTES);
            System.arraycopy(envelope, NONCE_BYTES, encrypted, 0, encrypted.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("Unable to decrypt secret", e);
        }
    }

    private static KeyEntry entry(String encoded, String label) {
        byte[] bytes = decodeKey(encoded, label);
        String id;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            id = java.util.HexFormat.of().formatHex(digest, 0, 6);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to fingerprint encryption key", e);
        }
        return new KeyEntry(id, new SecretKeySpec(bytes, "AES"));
    }

    private static byte[] decodeKey(String configured, String label) {
        byte[] bytes;
        try { bytes = Base64.getDecoder().decode(configured); }
        catch (IllegalArgumentException e) {
            try { bytes = Base64.getUrlDecoder().decode(configured); }
            catch (IllegalArgumentException bad) { throw new IllegalArgumentException(label + " contains invalid Base64", bad); }
        }
        if (bytes.length != 32) throw new IllegalArgumentException(label + " must decode to exactly 32 bytes");
        return bytes;
    }

    private record KeyEntry(String id, SecretKeySpec key) {}
}
''')

T = ROOT / 'core/src/test/java/icu/funkye/clever/security/SecretCipherRotationTest.java'
T.parent.mkdir(parents=True, exist_ok=True)
T.write_text(r'''package icu.funkye.clever.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Base64;
import org.junit.jupiter.api.Test;

final class SecretCipherRotationTest {
    private static final String OLD = Base64.getEncoder().encodeToString(bytes(1));
    private static final String NEW = Base64.getEncoder().encodeToString(bytes(33));

    @Test void newWritesUseVersionedKeyIdAndOldV2CanBeReadAndReencrypted() {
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

    @Test void missingHistoricalKeyFailsClosedWithoutPlaintextFallback() {
        String oldEnvelope = SecretCipher.forTest(OLD).encrypt("do-not-leak");
        SecretCipher rotatedWithoutOldKey = SecretCipher.forTest(NEW);
        assertThatThrownBy(() -> rotatedWithoutOldKey.decrypt(oldEnvelope))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No configured key can decrypt secret envelope key-id");
    }

    @Test void currentEnvelopeIsStableAndUnsupportedPlaintextIsRejected() {
        SecretCipher cipher = SecretCipher.forTest(NEW, OLD);
        String current = cipher.encrypt("secret-value");
        assertThat(cipher.reencryptIfNeeded(current)).isSameAs(current);
        assertThatThrownBy(() -> cipher.decrypt("plaintext-secret"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported secret envelope");
    }

    private static byte[] bytes(int start) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) out[i] = (byte) (start + i);
        return out;
    }
}
''')
print('implemented versioned SecretCipher keyring rotation with fail-closed legacy compatibility')

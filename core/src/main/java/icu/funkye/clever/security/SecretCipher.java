package icu.funkye.clever.security;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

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
        String previous = icu.funkye.clever.config.RuntimeSettings.getenv("CLEVER_ENCRYPTION_PREVIOUS_KEYS");
        if (previous != null && !previous.isBlank()) {
            for (String raw : previous.split(",")) {
                if (raw == null || raw.isBlank()) continue;
                KeyEntry candidate = entry(raw.trim(), "CLEVER_ENCRYPTION_PREVIOUS_KEYS");
                if (readers.stream().noneMatch(existing -> existing.id().equals(candidate.id())))
                    readers.add(candidate);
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
                if (readers.stream().noneMatch(existing -> existing.id().equals(candidate.id())))
                    readers.add(candidate);
            }
        }
        return new SecretCipher(active, readers);
    }

    public boolean configured() {
        return current != null;
    }

    /** Non-secret marker used by maintenance code to identify envelopes already written with the active key. */
    public String currentEnvelopePrefix() {
        if (current == null)
            throw new IllegalStateException("CLEVER_ENCRYPTION_KEY is required to inspect persisted credentials");
        return V2_PREFIX + current.id() + ":";
    }

    /** Active key fingerprint only; key material is never exposed. */
    public String currentKeyId() {
        if (current == null)
            throw new IllegalStateException("CLEVER_ENCRYPTION_KEY is required to inspect persisted credentials");
        return current.id();
    }

    /** Readable key fingerprints in deterministic current-first order; key material is never exposed. */
    public List<String> readableKeyIds() {
        if (current == null)
            throw new IllegalStateException("CLEVER_ENCRYPTION_KEY is required to inspect persisted credentials");
        return readers.stream().map(KeyEntry::id).toList();
    }

    public String encrypt(String plaintext) {
        if (plaintext == null || plaintext.isBlank()) return null;
        if (current == null)
            throw new IllegalStateException(
                    "CLEVER_ENCRYPTION_KEY is required before persisting upstream credentials/headers");
        return V2_PREFIX + current.id() + ":" + encryptPayload(current.key(), plaintext, null);
    }

    public String decrypt(String encoded) {
        if (encoded == null || encoded.isBlank()) return null;
        if (current == null)
            throw new IllegalStateException("CLEVER_ENCRYPTION_KEY is required to decrypt persisted credentials");
        if (encoded.startsWith(V2_PREFIX)) return decryptV2(encoded);
        if (encoded.startsWith(V1_PREFIX)) return decryptV1(encoded.substring(V1_PREFIX.length()));
        throw new IllegalArgumentException("Unsupported secret envelope");
    }

    /** Uses the exact context as authenticated data for an externally presented envelope. */
    public String seal(String context, String plaintext) {
        return currentEnvelopePrefix() + encryptPayload(current.key(), plaintext, contextBytes(context));
    }

    /** Checks an untrusted scoped envelope without recording invalid ciphertext or key IDs. */
    public Optional<String> open(String context, String encoded) {
        byte[] associatedData = contextBytes(context);
        if (current == null || encoded == null || !encoded.startsWith(V2_PREFIX)) return Optional.empty();
        int idEnd = encoded.indexOf(':', V2_PREFIX.length());
        if (idEnd <= V2_PREFIX.length()) return Optional.empty();
        String id = encoded.substring(V2_PREFIX.length(), idEnd);
        var key = readers.stream()
                .filter(entry -> entry.id().equals(id))
                .findFirst()
                .orElse(null);
        if (key == null) return Optional.empty();
        String payload = encoded.substring(idEnd + 1);
        try {
            byte[] envelope = Base64.getUrlDecoder().decode(payload);
            if (!Base64.getUrlEncoder()
                    .withoutPadding()
                    .encodeToString(envelope)
                    .equals(payload)) return Optional.empty();
            return Optional.of(decryptEnvelope(key.key(), envelope, associatedData));
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            return Optional.empty();
        }
    }

    private static byte[] contextBytes(String context) {
        if (context.isBlank()) throw new IllegalArgumentException("Secret context must not be blank");
        return context.getBytes(StandardCharsets.UTF_8);
    }

    /** True when the value should be rewritten with the current active key/envelope. */
    public boolean needsReencrypt(String encoded) {
        if (encoded == null || encoded.isBlank()) return false;
        if (current == null)
            throw new IllegalStateException("CLEVER_ENCRYPTION_KEY is required to inspect persisted credentials");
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
        KeyEntry key = readers.stream()
                .filter(entry -> entry.id().equals(id))
                .findFirst()
                .orElseThrow(
                        () -> new IllegalStateException("No configured key can decrypt secret envelope key-id " + id));
        return decryptPayload(key.key(), encoded.substring(idEnd + 1));
    }

    private String decryptV1(String payload) {
        IllegalStateException last = null;
        for (KeyEntry key : readers) {
            try {
                return decryptPayload(key.key(), payload);
            } catch (IllegalStateException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/security/SecretCipher.java:143", e);
                last = e;
            }
        }
        throw new IllegalStateException("Unable to decrypt legacy secret with configured keyring", last);
    }

    private String encryptPayload(SecretKeySpec key, String plaintext, byte[] associatedData) {
        try {
            byte[] nonce = new byte[NONCE_BYTES];
            random.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            if (associatedData != null) cipher.updateAAD(associatedData);
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] envelope = new byte[nonce.length + encrypted.length];
            System.arraycopy(nonce, 0, envelope, 0, nonce.length);
            System.arraycopy(encrypted, 0, envelope, nonce.length, encrypted.length);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(envelope);
        } catch (GeneralSecurityException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/security/SecretCipher.java:163", e);
            throw new IllegalStateException("Unable to encrypt secret", e);
        }
    }

    private static String decryptPayload(SecretKeySpec key, String payload) {
        try {
            return decryptEnvelope(key, Base64.getUrlDecoder().decode(payload), null);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/security/SecretCipher.java:181", e);
            throw new IllegalStateException("Unable to decrypt secret", e);
        }
    }

    private static String decryptEnvelope(SecretKeySpec key, byte[] envelope, byte[] associatedData)
            throws GeneralSecurityException {
        if (envelope.length <= NONCE_BYTES) throw new IllegalArgumentException("Invalid secret envelope");
        byte[] nonce = new byte[NONCE_BYTES];
        byte[] encrypted = new byte[envelope.length - NONCE_BYTES];
        System.arraycopy(envelope, 0, nonce, 0, nonce.length);
        System.arraycopy(envelope, NONCE_BYTES, encrypted, 0, encrypted.length);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
        if (associatedData != null) cipher.updateAAD(associatedData);
        return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
    }

    private static KeyEntry entry(String encoded, String label) {
        byte[] bytes = decodeKey(encoded, label);
        String id;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            id = java.util.HexFormat.of().formatHex(digest, 0, 6);
        } catch (GeneralSecurityException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/security/SecretCipher.java:194", e);
            throw new IllegalStateException("Unable to fingerprint encryption key", e);
        }
        return new KeyEntry(id, new SecretKeySpec(bytes, "AES"));
    }

    private static byte[] decodeKey(String configured, String label) {
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(configured);
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/security/SecretCipher.java:206", e);
            try {
                bytes = Base64.getUrlDecoder().decode(configured);
            } catch (IllegalArgumentException bad) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/security/SecretCipher.java:211", bad);
                throw new IllegalArgumentException(label + " contains invalid Base64", bad);
            }
        }
        if (bytes.length != 32) throw new IllegalArgumentException(label + " must decode to exactly 32 bytes");
        return bytes;
    }

    private record KeyEntry(String id, SecretKeySpec key) {}
}

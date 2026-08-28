package icu.funkye.clever.security;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** AES-256-GCM envelope encryption for credentials persisted by Clever. */
public final class SecretCipher {
    private static final String PREFIX = "v1:";
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    private SecretCipher(SecretKeySpec key) {
        this.key = key;
    }

    public static SecretCipher fromBase64(Optional<String> configuredKey) {
        if (configuredKey.isEmpty()) return new SecretCipher(null);
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(configuredKey.orElseThrow());
        } catch (IllegalArgumentException e) {
            bytes = Base64.getUrlDecoder().decode(configuredKey.orElseThrow());
        }
        if (bytes.length != 32) throw new IllegalArgumentException("CLEVER_ENCRYPTION_KEY must decode to exactly 32 bytes");
        return new SecretCipher(new SecretKeySpec(bytes, "AES"));
    }

    public boolean configured() {
        return key != null;
    }

    public String encrypt(String plaintext) {
        if (plaintext == null || plaintext.isBlank()) return null;
        if (key == null) throw new IllegalStateException(
                "CLEVER_ENCRYPTION_KEY is required before persisting upstream credentials/headers");
        try {
            byte[] nonce = new byte[NONCE_BYTES];
            random.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] envelope = new byte[nonce.length + encrypted.length];
            System.arraycopy(nonce, 0, envelope, 0, nonce.length);
            System.arraycopy(encrypted, 0, envelope, nonce.length, encrypted.length);
            return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(envelope);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to encrypt secret", e);
        }
    }

    public String decrypt(String encoded) {
        if (encoded == null || encoded.isBlank()) return null;
        if (!encoded.startsWith(PREFIX)) throw new IllegalArgumentException("Unsupported secret envelope");
        if (key == null) throw new IllegalStateException("CLEVER_ENCRYPTION_KEY is required to decrypt persisted credentials");
        try {
            byte[] envelope = Base64.getUrlDecoder().decode(encoded.substring(PREFIX.length()));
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
}

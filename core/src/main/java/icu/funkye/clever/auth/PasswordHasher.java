package icu.funkye.clever.auth;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/** Native-image-friendly password hashing using PBKDF2-HMAC-SHA-256 from the JDK. */
public final class PasswordHasher {
    private static final String PREFIX = "pbkdf2-sha256";
    private static final int ITERATIONS = 310_000;
    private static final int SALT_BYTES = 16;
    private static final int KEY_BITS = 256;
    static final int MAX_KDF_PASSWORD_CODE_POINTS = 4096;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64D = Base64.getUrlDecoder();
    private static final byte[] DUMMY_SALT = new byte[] {
        0x43, 0x6c, 0x65, 0x76, 0x65, 0x72, 0x2d, 0x4c,
        0x6f, 0x67, 0x69, 0x6e, 0x2d, 0x44, 0x75, 0x6d
    };
    private static final byte[] DUMMY_EXPECTED = new byte[KEY_BITS / 8];
    private static final char[] DUMMY_PASSWORD = "Clever-Dummy-Password-Verification".toCharArray();

    private PasswordHasher() {}

    public static String hash(char[] password) {
        if (password == null || password.length == 0) {
            throw new IllegalArgumentException("password must not be empty");
        }
        if (!withinKdfInputLimit(password)) {
            throw new IllegalArgumentException("password exceeds the absolute hashing limit");
        }
        byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt);
        byte[] derived = derive(password, salt, ITERATIONS);
        return PREFIX + "$" + ITERATIONS + "$" + B64.encodeToString(salt) + "$" + B64.encodeToString(derived);
    }

    public static boolean verify(char[] password, String encoded) {
        if (password == null || encoded == null) return false;
        if (!withinKdfInputLimit(password)) {
            consumeDummyVerificationWork();
            return false;
        }
        try {
            String[] parts = encoded.split("\\$", -1);
            if (parts.length != 4 || !PREFIX.equals(parts[0])) return false;
            int iterations = Integer.parseInt(parts[1]);
            if (iterations < 100_000 || iterations > 2_000_000) return false;
            byte[] salt = B64D.decode(parts[2]);
            byte[] expected = B64D.decode(parts[3]);
            byte[] actual = derive(password, salt, iterations);
            return actual.length == expected.length && MessageDigest.isEqual(actual, expected);
        } catch (RuntimeException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/PasswordHasher.java:57", e);
            return false;
        }
    }

    /** Spend the same PBKDF2 work for a login that has no usable stored password hash. */
    static void consumeVerificationWork(char[] password) {
        if (password == null) return;
        if (!withinKdfInputLimit(password)) {
            consumeDummyVerificationWork();
            return;
        }
        byte[] actual = derive(password, DUMMY_SALT, ITERATIONS);
        MessageDigest.isEqual(actual, DUMMY_EXPECTED);
    }

    static boolean withinKdfInputLimit(char[] password) {
        return password != null
                && Character.codePointCount(password, 0, password.length) <= MAX_KDF_PASSWORD_CODE_POINTS;
    }

    private static void consumeDummyVerificationWork() {
        byte[] actual = derive(DUMMY_PASSWORD, DUMMY_SALT, ITERATIONS);
        MessageDigest.isEqual(actual, DUMMY_EXPECTED);
    }

    private static byte[] derive(char[] password, byte[] salt, int iterations) {
        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, KEY_BITS);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(spec)
                    .getEncoded();
        } catch (GeneralSecurityException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/PasswordHasher.java:91", e);
            throw new IllegalStateException("PBKDF2WithHmacSHA256 unavailable", e);
        } finally {
            spec.clearPassword();
        }
    }
}

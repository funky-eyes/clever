package icu.funkye.clever.persistence;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Database-independent fixed-width keys for values that are too large to index portably. */
public final class StableKeyHash {
    private StableKeyHash() {}

    public static String sha256(String value) {
        if (value == null) throw new IllegalArgumentException("value must not be null");
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/StableKeyHash.java:17", e);
            throw new IllegalStateException("SHA-256 is required by the Java platform", e);
        }
    }

    public static String composite(String first, String second) {
        if (first == null || second == null) throw new IllegalArgumentException("hash components must not be null");
        // Length prefixes make the tuple encoding unambiguous even when either value contains separators.
        return sha256(first.length() + ":" + first + second.length() + ":" + second);
    }
}

package icu.funkye.clever.audit;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/** Stable v1 fingerprint over the immutable audit-row fields, independent of JSON rendering order. */
public final class AuditRecordFingerprint {
    private static final String VERSION = "clever.audit.record.fingerprint.v1";

    private AuditRecordFingerprint() {}

    public static String sha256(AuditRecord record) {
        Objects.requireNonNull(record, "record");
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/audit/AuditRecordFingerprint.java:20", e);
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
        string(digest, VERSION);
        string(digest, record.id());
        number(digest, record.timestamp());
        string(digest, record.correlationId());
        string(digest, record.action().name());
        string(digest, record.resourceType());
        string(digest, record.resourceId());
        string(digest, record.resourceName());
        string(digest, record.userId());
        string(digest, record.userEmail());
        string(digest, record.teamId());
        string(digest, record.clientIp());
        string(digest, record.userAgent());
        string(digest, record.requestPath());
        string(digest, record.requestMethod());
        string(digest, record.authMethod());
        string(digest, record.dataClassification());
        bool(digest, record.requiresReview());
        bool(digest, record.success());
        string(digest, record.errorMessage());
        string(digest, record.contextJson());
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void string(MessageDigest digest, String value) {
        if (value == null) {
            integer(digest, -1);
            return;
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        integer(digest, bytes.length);
        digest.update(bytes);
    }

    private static void integer(MessageDigest digest, int value) {
        digest.update((byte) (value >>> 24));
        digest.update((byte) (value >>> 16));
        digest.update((byte) (value >>> 8));
        digest.update((byte) value);
    }

    private static void number(MessageDigest digest, long value) {
        digest.update((byte) (value >>> 56));
        digest.update((byte) (value >>> 48));
        digest.update((byte) (value >>> 40));
        digest.update((byte) (value >>> 32));
        digest.update((byte) (value >>> 24));
        digest.update((byte) (value >>> 16));
        digest.update((byte) (value >>> 8));
        digest.update((byte) value);
    }

    private static void bool(MessageDigest digest, boolean value) {
        digest.update((byte) (value ? 1 : 0));
    }
}

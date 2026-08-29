package icu.funkye.clever.audit;

import java.util.Locale;
import java.util.Objects;

/** Immutable acknowledgement that one exact audit record was durably archived to one destination. */
public record AuditArchiveReceipt(
        String destination,
        String auditId,
        String contentSha256,
        String archiveRef,
        long archivedAt,
        String acknowledgedBy) {

    public AuditArchiveReceipt {
        destination = normalizeDestination(destination);
        auditId = normalizeAuditId(auditId);
        contentSha256 = normalizeSha256(contentSha256);
        archiveRef = normalizeArchiveRef(archiveRef);
        if (archivedAt < 0) throw new IllegalArgumentException("archivedAt must be non-negative");
        acknowledgedBy = normalizeAcknowledgedBy(acknowledgedBy);
    }

    public static String normalizeDestination(String value) {
        String normalized = value == null ? "" : value.trim();
        if (normalized.isEmpty() || normalized.length() > 128
                || !normalized.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException(
                    "archive destination must be 1..128 characters using letters, digits, '.', '_' or '-'");
        }
        return normalized;
    }

    public static String normalizeSha256(String value) {
        String normalized = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        if (!normalized.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("content_sha256 must be exactly 64 hexadecimal characters");
        }
        return normalized;
    }

    private static String normalizeAuditId(String value) {
        String normalized = Objects.requireNonNullElse(value, "").trim();
        if (normalized.isEmpty() || normalized.length() > 36) {
            throw new IllegalArgumentException("audit_id must be between 1 and 36 characters");
        }
        return normalized;
    }

    private static String normalizeAcknowledgedBy(String value) {
        String normalized = Objects.requireNonNullElse(value, "").trim();
        if (normalized.isEmpty() || normalized.length() > 512) {
            throw new IllegalArgumentException("acknowledged_by must be between 1 and 512 characters");
        }
        return normalized;
    }

    private static String normalizeArchiveRef(String value) {
        if (value == null) return null;
        String normalized = value.trim();
        if (normalized.isEmpty()) return null;
        if (normalized.length() > 2048) throw new IllegalArgumentException("archive_ref must not exceed 2048 characters");
        return normalized;
    }
}

package icu.funkye.clever.audit;

/** Stable oldest-first keyset query for bounded compliance-audit export pages. */
public record AuditExportQuery(
        String userId,
        AuditAction action,
        String resourceType,
        String resourceId,
        Boolean success,
        Long fromTimestamp,
        long toTimestamp,
        Long afterTimestamp,
        String afterId,
        int limit) {

    public AuditExportQuery {
        if (limit < 1 || limit > 500) throw new IllegalArgumentException("limit must be between 1 and 500");
        if (toTimestamp < 0) throw new IllegalArgumentException("to must be non-negative");
        if (fromTimestamp != null && fromTimestamp < 0) throw new IllegalArgumentException("from must be non-negative");
        if (fromTimestamp != null && fromTimestamp > toTimestamp) {
            throw new IllegalArgumentException("from must not be greater than to");
        }

        userId = blankToNull(userId);
        resourceType = blankToNull(resourceType);
        resourceId = blankToNull(resourceId);
        String cursorId = blankToNull(afterId);
        if ((afterTimestamp == null) != (cursorId == null)) {
            throw new IllegalArgumentException("after_timestamp and after_id must be provided together");
        }
        if (afterTimestamp != null) {
            if (afterTimestamp < 0) throw new IllegalArgumentException("after_timestamp must be non-negative");
            if (afterTimestamp > toTimestamp) {
                throw new IllegalArgumentException("after_timestamp must not be greater than to");
            }
            if (fromTimestamp != null && afterTimestamp < fromTimestamp) {
                throw new IllegalArgumentException("after_timestamp must not be less than from");
            }
            if (cursorId.length() > 64) throw new IllegalArgumentException("after_id must not exceed 64 characters");
        }
        afterId = cursorId;
    }

    private static String blankToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}

package icu.funkye.clever.audit;

/** Bounded filter set for compliance audit retrieval. */
public record AuditQuery(
        String userId,
        String agentId,
        AuditAction action,
        String resourceType,
        String resourceId,
        Boolean success,
        Long fromTimestamp,
        Long toTimestamp,
        int limit,
        int offset) {
    public AuditQuery {
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("limit must be between 1 and 1000");
        if (offset < 0 || offset > 100_000) throw new IllegalArgumentException("offset must be between 0 and 100000");
        if (fromTimestamp != null && fromTimestamp < 0) throw new IllegalArgumentException("from must be non-negative");
        if (toTimestamp != null && toTimestamp < 0) throw new IllegalArgumentException("to must be non-negative");
        if (fromTimestamp != null && toTimestamp != null && fromTimestamp > toTimestamp) {
            throw new IllegalArgumentException("from must not be greater than to");
        }
        userId = blankToNull(userId);
        agentId = blankToNull(agentId);
        resourceType = blankToNull(resourceType);
        resourceId = blankToNull(resourceId);
    }

    /** Compatibility constructor for pre-Agent audit queries. */
    public AuditQuery(String userId, AuditAction action, String resourceType, String resourceId,
                      Boolean success, Long fromTimestamp, Long toTimestamp, int limit, int offset) {
        this(userId, null, action, resourceType, resourceId, success,
                fromTimestamp, toTimestamp, limit, offset);
    }

    public static AuditQuery latest(int limit) {
        return new AuditQuery(null, null, null, null, null, null, null, null, limit, 0);
    }

    private static String blankToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}

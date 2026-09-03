package icu.funkye.clever.audit;

/** Immutable audit trail entry. Context payload is JSON and must never contain credentials or secret material. */
public record AuditRecord(
        String id,
        long timestamp,
        String correlationId,
        AuditAction action,
        String resourceType,
        String resourceId,
        String resourceName,
        String userId,
        String userEmail,
        String agentId,
        String agentName,
        String teamId,
        String clientIp,
        String userAgent,
        String requestPath,
        String requestMethod,
        String authMethod,
        String dataClassification,
        boolean requiresReview,
        boolean success,
        String errorMessage,
        String contextJson) {

    /** Compatibility constructor for pre-Agent audit call sites and fixtures. */
    public AuditRecord(String id, long timestamp, String correlationId, AuditAction action,
                       String resourceType, String resourceId, String resourceName,
                       String userId, String userEmail, String teamId, String clientIp,
                       String userAgent, String requestPath, String requestMethod, String authMethod,
                       String dataClassification, boolean requiresReview, boolean success,
                       String errorMessage, String contextJson) {
        this(id, timestamp, correlationId, action, resourceType, resourceId, resourceName,
                userId, userEmail, null, null, teamId, clientIp, userAgent, requestPath,
                requestMethod, authMethod, dataClassification, requiresReview, success,
                errorMessage, contextJson);
    }
}

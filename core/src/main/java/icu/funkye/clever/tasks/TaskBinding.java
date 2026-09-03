package icu.funkye.clever.tasks;

import icu.funkye.clever.registry.Visibility;

/** Durable local capability handle for an upstream Tasks-extension task. */
public record TaskBinding(
        String id,
        String gatewayId,
        String upstreamTaskId,
        String creatorSubject,
        String sourceMethod,
        String sourceName,
        String sourceEntityId,
        String requiredPermission,
        Visibility visibility,
        String teamId,
        String ownerId,
        String serverId,
        long createdAt,
        Long expiresAt,
        long updatedAt,
        Long pollIntervalMs,
        Long nextPollAt,
        String statusFingerprint,
        String pollLeaseOwner,
        Long pollLeaseUntil,
        String agentId) {

    /** Compatibility constructor for task bindings created before agent-aware task authorization. */
    public TaskBinding(String id, String gatewayId, String upstreamTaskId, String creatorSubject,
                       String sourceMethod, String sourceName, String sourceEntityId, String requiredPermission,
                       Visibility visibility, String teamId, String ownerId, String serverId, long createdAt,
                       Long expiresAt, long updatedAt, Long pollIntervalMs, Long nextPollAt,
                       String statusFingerprint, String pollLeaseOwner, Long pollLeaseUntil) {
        this(id, gatewayId, upstreamTaskId, creatorSubject, sourceMethod, sourceName, sourceEntityId,
                requiredPermission, visibility, teamId, ownerId, serverId, createdAt, expiresAt, updatedAt,
                pollIntervalMs, nextPollAt, statusFingerprint, pollLeaseOwner, pollLeaseUntil, null);
    }
}

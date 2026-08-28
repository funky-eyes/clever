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
        Long pollLeaseUntil) {
}

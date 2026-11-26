package icu.funkye.clever.tasks;

import icu.funkye.clever.registry.Visibility;

import java.util.Locale;
import java.util.Set;

/** Durable local capability handle for an asynchronous provider task. */
public record TaskBinding(
        String id,
        String providerType,
        String gatewayId,
        String upstreamTaskId,
        String creatorSubject,
        String creatorWorkloadId,
        String sourceMethod,
        String sourceName,
        String sourceEntityId,
        Long sourceEntityVersion,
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
    public static final String PROVIDER_MCP_GATEWAY = "mcp_gateway";
    public static final String PROVIDER_GRPC = "grpc";
    /** Existing rows predate workload-aware ownership and are deliberately not claimable after migration. */
    public static final String LEGACY_UNKNOWN_WORKLOAD = "__legacy_unknown__";

    private static final Set<String> PROVIDERS = Set.of(PROVIDER_MCP_GATEWAY, PROVIDER_GRPC);

    public TaskBinding {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("Task id is required");
        providerType = providerType == null || providerType.isBlank()
                ? PROVIDER_MCP_GATEWAY
                : providerType.trim().toLowerCase(Locale.ROOT);
        if (!PROVIDERS.contains(providerType)) {
            throw new IllegalArgumentException("Unsupported task provider type: " + providerType);
        }
        if (gatewayId == null || gatewayId.isBlank())
            throw new IllegalArgumentException("Task provider id is required");
        if (upstreamTaskId == null || upstreamTaskId.isBlank())
            throw new IllegalArgumentException("Provider task id is required");
        creatorWorkloadId = normalizeNullable(creatorWorkloadId);
        if (requiredPermission == null || requiredPermission.isBlank()) {
            throw new IllegalArgumentException("Task required permission is required");
        }
        if (visibility == null) throw new IllegalArgumentException("Task visibility is required");
    }

    /** Compatibility constructor for callers created before source-entity contract version pinning. */
    public TaskBinding(
            String id,
            String providerType,
            String gatewayId,
            String upstreamTaskId,
            String creatorSubject,
            String creatorWorkloadId,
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
        this(
                id,
                providerType,
                gatewayId,
                upstreamTaskId,
                creatorSubject,
                creatorWorkloadId,
                sourceMethod,
                sourceName,
                sourceEntityId,
                null,
                requiredPermission,
                visibility,
                teamId,
                ownerId,
                serverId,
                createdAt,
                expiresAt,
                updatedAt,
                pollIntervalMs,
                nextPollAt,
                statusFingerprint,
                pollLeaseOwner,
                pollLeaseUntil);
    }

    /** Compatibility constructor for provider-aware callers that predate workload ownership. */
    public TaskBinding(
            String id,
            String providerType,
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
        this(
                id,
                providerType,
                gatewayId,
                upstreamTaskId,
                creatorSubject,
                null,
                sourceMethod,
                sourceName,
                sourceEntityId,
                null,
                requiredPermission,
                visibility,
                teamId,
                ownerId,
                serverId,
                createdAt,
                expiresAt,
                updatedAt,
                pollIntervalMs,
                nextPollAt,
                statusFingerprint,
                pollLeaseOwner,
                pollLeaseUntil);
    }

    /** Backward-compatible constructor for the existing MCP gateway Tasks extension. */
    public TaskBinding(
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
        this(
                id,
                PROVIDER_MCP_GATEWAY,
                gatewayId,
                upstreamTaskId,
                creatorSubject,
                null,
                sourceMethod,
                sourceName,
                sourceEntityId,
                null,
                requiredPermission,
                visibility,
                teamId,
                ownerId,
                serverId,
                createdAt,
                expiresAt,
                updatedAt,
                pollIntervalMs,
                nextPollAt,
                statusFingerprint,
                pollLeaseOwner,
                pollLeaseUntil);
    }

    /** Provider-neutral aliases; legacy component names remain for source/storage compatibility. */
    public String providerId() {
        return gatewayId;
    }

    public String providerTaskId() {
        return upstreamTaskId;
    }

    private static String normalizeNullable(String value) {
        if (value == null) return null;
        String normalized = value.trim();
        return normalized.isEmpty() ? null : normalized;
    }
}

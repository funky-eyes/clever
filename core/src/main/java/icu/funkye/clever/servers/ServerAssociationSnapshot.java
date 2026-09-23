package icu.funkye.clever.servers;

import icu.funkye.clever.registry.Visibility;
import java.util.Objects;

/**
 * Immutable child-authorization snapshot captured before a Virtual Server mutation.
 *
 * <p>The JDBC Server store re-locks the exact provider row and verifies this snapshot before persisting
 * associations, preventing a scope/version mutation between authorization and commit.</p>
 */
public record ServerAssociationSnapshot(
        EntityType entityType,
        String entityId,
        Provider provider,
        long version,
        Visibility visibility,
        String teamId,
        String ownerId,
        String gatewayId) {

    public ServerAssociationSnapshot {
        Objects.requireNonNull(entityType, "entityType");
        Objects.requireNonNull(entityId, "entityId");
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(visibility, "visibility");
        if (entityId.isBlank()) throw new IllegalArgumentException("entityId must not be blank");
        if (version < 0) throw new IllegalArgumentException("version must not be negative");
        if (provider == Provider.FEDERATED && (gatewayId == null || gatewayId.isBlank())) {
            throw new IllegalArgumentException("gatewayId is required for federated association snapshots");
        }
    }

    public ServerAssociationSnapshot(
            EntityType entityType,
            String entityId,
            Provider provider,
            long version,
            Visibility visibility,
            String teamId,
            String ownerId) {
        this(entityType, entityId, provider, version, visibility, teamId, ownerId, null);
    }

    public enum EntityType {
        TOOL,
        RESOURCE,
        PROMPT,
        A2A,
        GRPC
    }

    public enum Provider {
        FEDERATED,
        LOCAL,
        A2A,
        GRPC
    }
}

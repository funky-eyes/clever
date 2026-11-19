package icu.funkye.clever.grpc;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.registry.Visibility;

import java.util.List;

/** Durable first-class registration for a gRPC upstream. Sensitive metadata is plaintext only in memory. */
public record GrpcServiceRecord(
        String id,
        String name,
        String target,
        String description,
        boolean reflectionEnabled,
        boolean tlsEnabled,
        String tlsCertPath,
        String tlsKeyPath,
        JsonNode grpcMetadata,
        List<String> tags,
        Long timeoutMs,
        Long maxMessageBytes,
        boolean enabled,
        Visibility visibility,
        String teamId,
        String ownerId,
        long createdAt,
        long updatedAt,
        long version) {
    public GrpcServiceRecord {
        tags = List.copyOf(tags == null ? List.of() : tags);
        grpcMetadata = grpcMetadata == null ? null : grpcMetadata.deepCopy();
    }

    public boolean metadataConfigured() {
        return grpcMetadata != null && !grpcMetadata.isNull() && !grpcMetadata.isEmpty();
    }
}

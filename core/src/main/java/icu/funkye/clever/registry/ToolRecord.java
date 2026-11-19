package icu.funkye.clever.registry;

import com.fasterxml.jackson.databind.JsonNode;

public record ToolRecord(
        String id,
        String gatewayId,
        String name,
        String description,
        JsonNode inputSchema,
        JsonNode outputSchema,
        JsonNode annotations,
        JsonNode meta,
        JsonNode descriptor,
        boolean enabled,
        Visibility visibility,
        String teamId,
        String ownerId,
        long createdAt,
        long updatedAt,
        long version) {
    public ToolRecord(
            String id,
            String gatewayId,
            String name,
            String description,
            JsonNode inputSchema,
            JsonNode outputSchema,
            JsonNode annotations,
            JsonNode meta,
            boolean enabled,
            Visibility visibility,
            String teamId,
            String ownerId,
            long createdAt,
            long updatedAt,
            long version) {
        this(
                id,
                gatewayId,
                name,
                description,
                inputSchema,
                outputSchema,
                annotations,
                meta,
                null,
                enabled,
                visibility,
                teamId,
                ownerId,
                createdAt,
                updatedAt,
                version);
    }
}

package icu.funkye.clever.registry;

import com.fasterxml.jackson.databind.JsonNode;

public record PromptRecord(
        String id,
        String gatewayId,
        String name,
        String description,
        JsonNode arguments,
        JsonNode meta,
        JsonNode descriptor,
        boolean enabled,
        Visibility visibility,
        String teamId,
        String ownerId,
        long createdAt,
        long updatedAt,
        long version) {
    public PromptRecord(
            String id,
            String gatewayId,
            String name,
            String description,
            JsonNode arguments,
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
                arguments,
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

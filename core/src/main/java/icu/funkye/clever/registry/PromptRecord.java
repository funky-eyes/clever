package icu.funkye.clever.registry;

import com.fasterxml.jackson.databind.JsonNode;

public record PromptRecord(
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
        long version) {}

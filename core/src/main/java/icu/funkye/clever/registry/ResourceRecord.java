package icu.funkye.clever.registry;

import com.fasterxml.jackson.databind.JsonNode;

public record ResourceRecord(
        String id,
        String gatewayId,
        String uri,
        String name,
        String description,
        String mimeType,
        JsonNode meta,
        boolean enabled,
        Visibility visibility,
        String teamId,
        String ownerId,
        long createdAt,
        long updatedAt,
        long version) {}

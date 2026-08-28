package icu.funkye.clever.localcatalog;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.registry.Visibility;

/** Locally authored prompt template. */
public record LocalPromptRecord(
        String id,
        String name,
        String displayName,
        String description,
        String template,
        JsonNode arguments,
        JsonNode tags,
        boolean enabled,
        Visibility visibility,
        String teamId,
        String ownerId,
        long createdAt,
        long updatedAt,
        long version) {
}

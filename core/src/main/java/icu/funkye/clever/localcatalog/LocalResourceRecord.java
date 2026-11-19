package icu.funkye.clever.localcatalog;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.registry.Visibility;

/** Locally authored MCP resource. */
public record LocalResourceRecord(
        String id,
        String uri,
        String name,
        String description,
        String mimeType,
        String content,
        JsonNode extensionMetadata,
        JsonNode tags,
        boolean enabled,
        Visibility visibility,
        String teamId,
        String ownerId,
        long createdAt,
        long updatedAt,
        long version) {

    /** Compatibility constructor for callers created before extension metadata support. */
    public LocalResourceRecord(
            String id,
            String uri,
            String name,
            String description,
            String mimeType,
            String content,
            JsonNode tags,
            boolean enabled,
            Visibility visibility,
            String teamId,
            String ownerId,
            long createdAt,
            long updatedAt,
            long version) {
        this(
                id,
                uri,
                name,
                description,
                mimeType,
                content,
                null,
                tags,
                enabled,
                visibility,
                teamId,
                ownerId,
                createdAt,
                updatedAt,
                version);
    }
}

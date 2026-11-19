package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;

/** Resource pre-fetch output. The URI is re-authorized by the gateway before any provider fetch. */
public record ResourceFetchInput(String uri, JsonNode metadata) {
    public ResourceFetchInput {
        if (uri == null || uri.isBlank()) throw new IllegalArgumentException("resource uri is required");
        if (metadata == null || !metadata.isObject())
            throw new IllegalArgumentException("resource metadata must be a JSON object");
        uri = uri.trim();
        metadata = metadata.deepCopy();
    }
}

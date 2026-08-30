package icu.funkye.clever.localcatalog;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.registry.Visibility;

/** Locally authored REST-backed tool configuration. Secrets are plaintext only in memory and encrypted by the store. */
public record LocalToolRecord(
        String id,
        String name,
        String displayName,
        String url,
        String requestType,
        String description,
        JsonNode headers,
        JsonNode inputSchema,
        JsonNode outputSchema,
        JsonNode annotations,
        JsonNode extensionMetadata,
        String jsonPathFilter,
        JsonNode tags,
        String authType,
        JsonNode authConfig,
        Integer rateLimit,
        Long timeoutMs,
        String baseUrl,
        String pathTemplate,
        JsonNode queryMapping,
        JsonNode headerMapping,
        JsonNode cookieMapping,
        String bodyMode,
        String bodyArgument,
        String bodyContentType,
        boolean exposePassthrough,
        JsonNode allowlist,
        JsonNode pluginChainPre,
        JsonNode pluginChainPost,
        boolean enabled,
        Visibility visibility,
        String teamId,
        String ownerId,
        long createdAt,
        long updatedAt,
        long version) {

    /** Compatibility constructor for callers created before extension metadata support. */
    public LocalToolRecord(
            String id, String name, String displayName, String url, String requestType, String description,
            JsonNode headers, JsonNode inputSchema, JsonNode outputSchema, JsonNode annotations,
            String jsonPathFilter, JsonNode tags, String authType, JsonNode authConfig, Integer rateLimit,
            Long timeoutMs, String baseUrl, String pathTemplate, JsonNode queryMapping, JsonNode headerMapping,
            JsonNode cookieMapping, String bodyMode, String bodyArgument, String bodyContentType,
            boolean exposePassthrough, JsonNode allowlist, JsonNode pluginChainPre, JsonNode pluginChainPost,
            boolean enabled, Visibility visibility, String teamId, String ownerId,
            long createdAt, long updatedAt, long version) {
        this(id, name, displayName, url, requestType, description, headers, inputSchema, outputSchema, annotations,
                null, jsonPathFilter, tags, authType, authConfig, rateLimit, timeoutMs,
                baseUrl, pathTemplate, queryMapping, headerMapping, cookieMapping,
                bodyMode, bodyArgument, bodyContentType, exposePassthrough, allowlist, pluginChainPre, pluginChainPost,
                enabled, visibility, teamId, ownerId, createdAt, updatedAt, version);
    }

    /** Compatibility constructor for callers created before OpenAPI request-body/cookie mapping support. */
    public LocalToolRecord(
            String id, String name, String displayName, String url, String requestType, String description,
            JsonNode headers, JsonNode inputSchema, JsonNode outputSchema, JsonNode annotations,
            String jsonPathFilter, JsonNode tags, String authType, JsonNode authConfig, Integer rateLimit,
            Long timeoutMs, String baseUrl, String pathTemplate, JsonNode queryMapping, JsonNode headerMapping,
            boolean exposePassthrough, JsonNode allowlist, JsonNode pluginChainPre, JsonNode pluginChainPost,
            boolean enabled, Visibility visibility, String teamId, String ownerId,
            long createdAt, long updatedAt, long version) {
        this(id, name, displayName, url, requestType, description, headers, inputSchema, outputSchema, annotations,
                null, jsonPathFilter, tags, authType, authConfig, rateLimit, timeoutMs,
                baseUrl, pathTemplate, queryMapping, headerMapping,
                null, null, null, null,
                exposePassthrough, allowlist, pluginChainPre, pluginChainPost,
                enabled, visibility, teamId, ownerId, createdAt, updatedAt, version);
    }

    /** Compatibility constructor for pre-passthrough callers and persisted imports. */
    public LocalToolRecord(
            String id, String name, String displayName, String url, String requestType, String description,
            JsonNode headers, JsonNode inputSchema, JsonNode outputSchema, JsonNode annotations,
            String jsonPathFilter, JsonNode tags, String authType, JsonNode authConfig, Integer rateLimit,
            Long timeoutMs, boolean enabled, Visibility visibility, String teamId, String ownerId,
            long createdAt, long updatedAt, long version) {
        this(id, name, displayName, url, requestType, description, headers, inputSchema, outputSchema, annotations,
                null, jsonPathFilter, tags, authType, authConfig, rateLimit, timeoutMs,
                null, null, null, null, null, null, null, null,
                true, null, null, null,
                enabled, visibility, teamId, ownerId, createdAt, updatedAt, version);
    }
}

package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.auth.Principal;

import java.util.Set;

/** One MCP ResourceContent item exposed after authorized provider fetch. */
public record ResourcePostFetchContext(
        String uri,
        JsonNode content,
        String subject,
        String credentialType,
        Set<String> permissions,
        Set<String> teams,
        String serverId,
        String audience) {
    public ResourcePostFetchContext {
        if (uri == null || uri.isBlank()) throw new IllegalArgumentException("resource uri is required");
        if (content == null || !content.isObject())
            throw new IllegalArgumentException("resource content must be a JSON object");
        uri = uri.trim();
        content = content.deepCopy();
        permissions = Set.copyOf(permissions == null ? Set.of() : permissions);
        teams = teams == null ? null : Set.copyOf(teams);
        serverId = serverId == null ? "" : serverId;
        audience = audience == null ? "model" : audience;
    }

    /** URI declared by this ResourceContent item; may differ from the parent read URI for multi-part resources. */
    public String contentUri() {
        JsonNode value = content.get("uri");
        return value != null && value.isTextual() && !value.asText().isBlank()
                ? value.asText().trim()
                : "";
    }

    static ResourcePostFetchContext of(
            String uri, JsonNode content, Principal principal, String serverId, String audience) {
        return new ResourcePostFetchContext(
                uri,
                content,
                principal == null ? null : principal.subject(),
                principal == null
                        ? "anonymous"
                        : principal.credentialType().name().toLowerCase(java.util.Locale.ROOT),
                principal == null ? Set.of() : principal.allPermissions(),
                principal == null ? Set.of() : principal.teams(),
                serverId,
                audience);
    }
}

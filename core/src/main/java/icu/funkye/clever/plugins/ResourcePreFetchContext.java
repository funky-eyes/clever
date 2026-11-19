package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.Principal;

import java.util.Set;

/** Immutable, secret-minimized resource request exposed only after original-URI authorization. */
public record ResourcePreFetchContext(
        String uri,
        JsonNode metadata,
        String subject,
        String credentialType,
        Set<String> permissions,
        Set<String> teams,
        String serverId,
        String audience) {
    public ResourcePreFetchContext {
        if (uri == null || uri.isBlank()) throw new IllegalArgumentException("resource uri is required");
        if (metadata == null || !metadata.isObject())
            throw new IllegalArgumentException("resource metadata must be a JSON object");
        uri = uri.trim();
        metadata = metadata.deepCopy();
        permissions = Set.copyOf(permissions == null ? Set.of() : permissions);
        teams = teams == null ? null : Set.copyOf(teams);
        serverId = serverId == null ? "" : serverId;
        audience = audience == null ? "model" : audience;
    }

    public ObjectNode payload() {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        out.put("uri", uri);
        out.set("metadata", metadata.deepCopy());
        return out;
    }

    static ResourcePreFetchContext of(
            String uri, JsonNode metadata, Principal principal, String serverId, String audience) {
        return new ResourcePreFetchContext(
                uri,
                metadata,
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

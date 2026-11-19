package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.auth.Principal;

import java.util.Set;

/** Immutable, secret-minimized prompt input exposed after authorization and exact prompt resolution. */
public record PromptPreFetchContext(
        String promptName,
        JsonNode arguments,
        String subject,
        String credentialType,
        Set<String> permissions,
        Set<String> teams,
        String serverId,
        String audience) {
    public PromptPreFetchContext {
        if (promptName == null || promptName.isBlank()) throw new IllegalArgumentException("promptName is required");
        if (arguments == null || !arguments.isObject())
            throw new IllegalArgumentException("prompt arguments must be a JSON object");
        arguments = arguments.deepCopy();
        permissions = Set.copyOf(permissions == null ? Set.of() : permissions);
        teams = teams == null ? null : Set.copyOf(teams);
        serverId = serverId == null ? "" : serverId;
        audience = audience == null ? "model" : audience;
    }

    static PromptPreFetchContext of(
            String promptName, JsonNode arguments, Principal principal, String serverId, String audience) {
        return new PromptPreFetchContext(
                promptName,
                arguments,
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

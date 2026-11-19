package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.auth.Principal;

import java.util.Set;

/** Immutable prompt result exposed to plugins after the authorized provider has rendered/fetched it. */
public record PromptPostFetchContext(
        String promptName,
        JsonNode arguments,
        JsonNode result,
        String subject,
        String credentialType,
        Set<String> permissions,
        Set<String> teams,
        String serverId,
        String audience) {
    public PromptPostFetchContext {
        if (promptName == null || promptName.isBlank()) throw new IllegalArgumentException("promptName is required");
        if (arguments == null || !arguments.isObject())
            throw new IllegalArgumentException("prompt arguments must be a JSON object");
        if (result == null || !result.isObject())
            throw new IllegalArgumentException("prompt result must be a JSON object");
        arguments = arguments.deepCopy();
        result = result.deepCopy();
        permissions = Set.copyOf(permissions == null ? Set.of() : permissions);
        teams = teams == null ? null : Set.copyOf(teams);
        serverId = serverId == null ? "" : serverId;
        audience = audience == null ? "model" : audience;
    }

    static PromptPostFetchContext of(
            String promptName,
            JsonNode arguments,
            JsonNode result,
            Principal principal,
            String serverId,
            String audience) {
        return new PromptPostFetchContext(
                promptName,
                arguments,
                result,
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

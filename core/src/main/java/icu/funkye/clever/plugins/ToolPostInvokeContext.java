package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.auth.Principal;

import java.util.Set;

/** Immutable result view for post-invoke policy and transformation plugins. */
public record ToolPostInvokeContext(
        String toolName,
        JsonNode arguments,
        JsonNode result,
        String subject,
        String credentialType,
        Set<String> permissions,
        Set<String> teams,
        String serverId,
        String audience,
        String activeTeamId) {
    public ToolPostInvokeContext {
        if (toolName == null || toolName.isBlank()) throw new IllegalArgumentException("toolName is required");
        arguments = arguments == null ? null : arguments.deepCopy();
        result = result == null ? null : result.deepCopy();
        permissions = Set.copyOf(permissions == null ? Set.of() : permissions);
        teams = teams == null ? null : Set.copyOf(teams);
        serverId = serverId == null ? "" : serverId;
        audience = audience == null ? "model" : audience;
        activeTeamId = activeTeamId == null || activeTeamId.isBlank() ? null : activeTeamId.trim();
    }

    /** Compatibility constructor for plugins compiled before per-tool tenant bindings. */
    public ToolPostInvokeContext(
            String toolName,
            JsonNode arguments,
            JsonNode result,
            String subject,
            String credentialType,
            Set<String> permissions,
            Set<String> teams,
            String serverId,
            String audience) {
        this(toolName, arguments, result, subject, credentialType, permissions, teams, serverId, audience, null);
    }

    static ToolPostInvokeContext of(
            String toolName,
            JsonNode arguments,
            JsonNode result,
            Principal principal,
            String serverId,
            String audience) {
        return of(toolName, arguments, result, principal, serverId, audience, null);
    }

    static ToolPostInvokeContext of(
            String toolName,
            JsonNode arguments,
            JsonNode result,
            Principal principal,
            String serverId,
            String audience,
            String activeTeamId) {
        return new ToolPostInvokeContext(
                toolName,
                arguments,
                result,
                principal == null ? null : principal.subject(),
                principal == null
                        ? "anonymous"
                        : principal.credentialType().name().toLowerCase(java.util.Locale.ROOT),
                principal == null ? Set.of() : principal.allPermissions(),
                principal == null ? Set.of() : principal.teams(),
                serverId,
                audience,
                activeTeamId);
    }
}

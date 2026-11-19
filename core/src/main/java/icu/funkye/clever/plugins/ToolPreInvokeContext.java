package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.auth.Principal;

import java.util.Set;

/** Immutable, secret-minimized tool input exposed to build-time plugins. */
public record ToolPreInvokeContext(
        String toolName,
        JsonNode arguments,
        String subject,
        String credentialType,
        Set<String> permissions,
        Set<String> teams,
        String serverId,
        String audience,
        String activeTeamId) {
    public ToolPreInvokeContext {
        if (toolName == null || toolName.isBlank()) throw new IllegalArgumentException("toolName is required");
        arguments = arguments == null ? null : arguments.deepCopy();
        permissions = Set.copyOf(permissions == null ? Set.of() : permissions);
        teams = teams == null ? null : Set.copyOf(teams);
        serverId = serverId == null ? "" : serverId;
        audience = audience == null ? "model" : audience;
        activeTeamId = activeTeamId == null || activeTeamId.isBlank() ? null : activeTeamId.trim();
    }

    /** Compatibility constructor for plugins compiled before per-tool tenant bindings. */
    public ToolPreInvokeContext(
            String toolName,
            JsonNode arguments,
            String subject,
            String credentialType,
            Set<String> permissions,
            Set<String> teams,
            String serverId,
            String audience) {
        this(toolName, arguments, subject, credentialType, permissions, teams, serverId, audience, null);
    }

    static ToolPreInvokeContext of(
            String toolName, JsonNode arguments, Principal principal, String serverId, String audience) {
        return of(toolName, arguments, principal, serverId, audience, null);
    }

    static ToolPreInvokeContext of(
            String toolName,
            JsonNode arguments,
            Principal principal,
            String serverId,
            String audience,
            String activeTeamId) {
        return new ToolPreInvokeContext(
                toolName,
                arguments,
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

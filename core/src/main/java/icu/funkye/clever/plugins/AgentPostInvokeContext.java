package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.auth.Principal;

import java.util.Set;

/** A2A post-invoke observation. Post hooks are fail-open and cannot rewrite the client response. */
public record AgentPostInvokeContext(
        String agentId,
        JsonNode response,
        boolean success,
        String subject,
        String credentialType,
        Set<String> permissions,
        Set<String> teams,
        String serverId,
        String audience) {
    public AgentPostInvokeContext {
        if (agentId == null || agentId.isBlank()) throw new IllegalArgumentException("agentId is required");
        response = response == null ? null : response.deepCopy();
        permissions = Set.copyOf(permissions == null ? Set.of() : permissions);
        teams = teams == null ? Set.of() : Set.copyOf(teams);
        serverId = serverId == null ? "" : serverId;
        audience = audience == null ? "model" : audience;
    }

    static AgentPostInvokeContext of(
            String agentId, JsonNode response, boolean success, Principal principal, String serverId, String audience) {
        return new AgentPostInvokeContext(
                agentId,
                response,
                success,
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

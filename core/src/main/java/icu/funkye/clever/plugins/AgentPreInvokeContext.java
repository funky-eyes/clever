package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.Principal;

import java.util.Set;

/** ContextForge-compatible A2A pre-invoke subset used by Clever's JSON-RPC agent adapter. */
public record AgentPreInvokeContext(
        String agentId,
        JsonNode parameters,
        JsonNode headers,
        String subject,
        String credentialType,
        Set<String> permissions,
        Set<String> teams,
        String serverId,
        String audience) {
    public AgentPreInvokeContext {
        if (agentId == null || agentId.isBlank()) throw new IllegalArgumentException("agentId is required");
        if (parameters == null || (!parameters.isObject() && !parameters.isArray())) {
            throw new IllegalArgumentException("agent parameters must be a JSON object or array");
        }
        if (headers == null || !headers.isObject())
            throw new IllegalArgumentException("agent headers must be a JSON object");
        parameters = parameters.deepCopy();
        headers = headers.deepCopy();
        permissions = Set.copyOf(permissions == null ? Set.of() : permissions);
        teams = teams == null ? Set.of() : Set.copyOf(teams);
        serverId = serverId == null ? "" : serverId;
        audience = audience == null ? "model" : audience;
    }

    public ObjectNode mutablePayload() {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        out.set("parameters", parameters.deepCopy());
        out.set("headers", headers.deepCopy());
        return out;
    }

    static AgentPreInvokeContext of(
            String agentId,
            JsonNode parameters,
            JsonNode headers,
            Principal principal,
            String serverId,
            String audience) {
        return new AgentPreInvokeContext(
                agentId,
                parameters,
                headers,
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

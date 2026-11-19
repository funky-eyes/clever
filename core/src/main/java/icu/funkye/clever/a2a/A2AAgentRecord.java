package icu.funkye.clever.a2a;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.registry.Visibility;

import java.util.List;

/** First-class A2A agent configuration. Authentication material is plaintext only in memory. */
public record A2AAgentRecord(
        String id,
        String name,
        String endpointUrl,
        String agentType,
        String protocolVersion,
        String description,
        List<String> passthroughHeaders,
        String authType,
        JsonNode authConfig,
        List<String> tags,
        Long timeoutMs,
        boolean enabled,
        Visibility visibility,
        String teamId,
        String ownerId,
        long createdAt,
        long updatedAt,
        long version) {
    public A2AAgentRecord {
        passthroughHeaders = List.copyOf(passthroughHeaders == null ? List.of() : passthroughHeaders);
        tags = List.copyOf(tags == null ? List.of() : tags);
        agentType = agentType == null || agentType.isBlank() ? "jsonrpc" : agentType;
        protocolVersion = protocolVersion == null || protocolVersion.isBlank() ? "1.0" : protocolVersion;
    }
}

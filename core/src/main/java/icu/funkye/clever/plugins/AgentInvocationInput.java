package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;

/** Authorized A2A pre-invoke values after plugin filtering. */
public record AgentInvocationInput(JsonNode parameters, JsonNode headers) {
    public AgentInvocationInput {
        if (parameters == null || (!parameters.isObject() && !parameters.isArray())) {
            throw new IllegalArgumentException("agent parameters must be a JSON object or array");
        }
        if (headers == null || !headers.isObject())
            throw new IllegalArgumentException("agent headers must be a JSON object");
        parameters = parameters.deepCopy();
        headers = headers.deepCopy();
    }
}

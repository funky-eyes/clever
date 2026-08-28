package icu.funkye.clever.mcp;

import com.fasterxml.jackson.databind.JsonNode;

record McpEnvelope(JsonNode raw, JsonNode id, String method, JsonNode params, boolean notification) {}

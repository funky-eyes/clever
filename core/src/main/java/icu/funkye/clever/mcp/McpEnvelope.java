package icu.funkye.clever.mcp;

import tools.jackson.databind.JsonNode;

record McpEnvelope(JsonNode raw, JsonNode id, String method, JsonNode params, boolean notification) {}

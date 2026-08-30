package icu.funkye.clever.mcpapps;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import icu.funkye.clever.routing.GatewayRequest;

/** Narrow adapter used by AppBridge so it reuses the normal server-scoped MCP execution path. */
public interface AppBridgeScopedMcpService {
    ArrayNode listResources(GatewayRequest request) throws Exception;
    JsonNode readResource(String uri, JsonNode params, GatewayRequest request) throws Exception;
    JsonNode callAppTool(String name, JsonNode params, GatewayRequest request) throws Exception;
}

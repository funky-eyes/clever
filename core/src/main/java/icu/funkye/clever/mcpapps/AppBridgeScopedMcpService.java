package icu.funkye.clever.mcpapps;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import icu.funkye.clever.routing.GatewayRequest;

/** Narrow adapter used by AppBridge so it reuses the normal server-scoped MCP execution path. */
public interface AppBridgeScopedMcpService {
    ArrayNode listResources(GatewayRequest request) throws Exception;

    /**
     * Prompt discovery is part of the stable AppBridge request surface. The default keeps lightweight test or
     * alternate adapters source-compatible; the production RegistryMcpGatewayService already overrides listPrompts.
     */
    default ArrayNode listPrompts(GatewayRequest request) throws Exception {
        throw new UnsupportedOperationException("prompts/list is not supported by this scoped service");
    }

    JsonNode readResource(String uri, JsonNode params, GatewayRequest request) throws Exception;
    JsonNode callAppTool(String name, JsonNode params, GatewayRequest request) throws Exception;
}

package icu.funkye.clever.mcpapps;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import icu.funkye.clever.routing.GatewayRequest;

/** Narrow adapter used by AppBridge so it reuses the normal server-scoped MCP execution path. */
public interface AppBridgeScopedMcpService {
    /**
     * Apply the same policy-only pre-request gate used by the normal MCP transport, but with AppBridge audience.
     * Lightweight adapters default to no-op; production scoped services must override this when policy is enabled.
     */
    default void beforeAppRequest(String method, boolean notification, GatewayRequest request) throws Exception {}

    ArrayNode listResources(GatewayRequest request) throws Exception;

    /**
     * Stable AppBridge discovery adapter for the external resources/templates/list method. Clever currently has no
     * resource-template registry, so lightweight adapters return an explicit empty catalog rather than invented data.
     * The distinct internal name avoids a default-method collision with McpGatewayService implementations.
     */
    default ArrayNode listAppResourceTemplates(GatewayRequest request) throws Exception {
        return JsonNodeFactory.instance.arrayNode();
    }

    /**
     * Revalidate the session anchor's current APP resource policy without fetching its content. Production adapters
     * should repeat exact resource authorization plus RESOURCE_PRE_FETCH policy (including rewrite re-authorization).
     * The default keeps lightweight test/alternate adapters source-compatible.
     */
    default void validateAppResourceAccess(String uri, GatewayRequest request) throws Exception {}

    /**
     * Tool discovery is audience-sensitive. Production adapters must expose only tools callable by the AppBridge
     * audience rather than reusing a model-facing list that may contain model-only, A2A or gRPC pseudo-tools.
     */
    default ArrayNode listAppTools(GatewayRequest request) throws Exception {
        throw new UnsupportedOperationException("tools/list is not supported by this scoped service");
    }

    /**
     * Prompt discovery is part of the stable AppBridge request surface. The default keeps lightweight test or
     * alternate adapters source-compatible; the production RegistryMcpGatewayService already overrides listPrompts.
     */
    default ArrayNode listPrompts(GatewayRequest request) throws Exception {
        throw new UnsupportedOperationException("prompts/list is not supported by this scoped service");
    }

    JsonNode readResource(String uri, JsonNode params, GatewayRequest request) throws Exception;

    /** App-originated resource reads must keep their audience identity through resource policy hooks. */
    default JsonNode readAppResource(String uri, JsonNode params, GatewayRequest request) throws Exception {
        return readResource(uri, params, request);
    }

    JsonNode callAppTool(String name, JsonNode params, GatewayRequest request) throws Exception;
}

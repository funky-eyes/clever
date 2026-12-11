package icu.funkye.clever.mcp;

import icu.funkye.clever.routing.GatewayRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

public interface McpGatewayService {
    ObjectNode capabilities();

    default ObjectNode capabilities(GatewayRequest request) {
        return capabilities();
    }

    ArrayNode listTools(GatewayRequest request) throws Exception;

    /** Passes the request's initial authentication generation without relying on thread-local state. */
    default ArrayNode listTools(GatewayRequest request, McpSnapshotAccess.View initialView) throws Exception {
        if (initialView != null) throw new IllegalStateException("Snapshot-aware service is required");
        return listTools(request);
    }

    ArrayNode listResources(GatewayRequest request) throws Exception;

    default ArrayNode listResources(GatewayRequest request, McpSnapshotAccess.View initialView) throws Exception {
        if (initialView != null) throw new IllegalStateException("Snapshot-aware service is required");
        return listResources(request);
    }

    default ArrayNode listResourceTemplates(GatewayRequest request) throws Exception {
        if (request != null
                && request.principal() != null
                && request.principal().authenticated()
                && !request.principal().hasPermission("resources.read")) {
            icu.funkye.clever.audit.SecurityAuditService.localDecision(
                    icu.funkye.clever.audit.SecurityAuditService.Outcome.ACCESS_DENIED);
            throw new McpServiceException(-32003, "Missing permission: resources.read");
        }
        return JsonNodeFactory.instance.arrayNode();
    }

    default ArrayNode listResourceTemplates(GatewayRequest request, McpSnapshotAccess.View initialView)
            throws Exception {
        if (initialView != null) throw new IllegalStateException("Snapshot-aware service is required");
        return listResourceTemplates(request);
    }

    ArrayNode listPrompts(GatewayRequest request) throws Exception;

    default ArrayNode listPrompts(GatewayRequest request, McpSnapshotAccess.View initialView) throws Exception {
        if (initialView != null) throw new IllegalStateException("Snapshot-aware service is required");
        return listPrompts(request);
    }

    JsonNode callTool(String name, JsonNode params, GatewayRequest request) throws Exception;

    default JsonNode callTool(String name, JsonNode params, GatewayRequest request, McpSnapshotAccess.View initialView)
            throws Exception {
        if (initialView != null) throw new IllegalStateException("Snapshot-aware service is required");
        return callTool(name, params, request);
    }

    JsonNode readResource(String uri, JsonNode params, GatewayRequest request) throws Exception;

    default JsonNode readResource(
            String uri, JsonNode params, GatewayRequest request, McpSnapshotAccess.View initialView) throws Exception {
        if (initialView != null) throw new IllegalStateException("Snapshot-aware service is required");
        return readResource(uri, params, request);
    }

    JsonNode getPrompt(String name, JsonNode params, GatewayRequest request) throws Exception;

    default JsonNode getPrompt(String name, JsonNode params, GatewayRequest request, McpSnapshotAccess.View initialView)
            throws Exception {
        if (initialView != null) throw new IllegalStateException("Snapshot-aware service is required");
        return getPrompt(name, params, request);
    }

    JsonNode getTask(JsonNode params, GatewayRequest request) throws Exception;

    JsonNode updateTask(JsonNode params, GatewayRequest request) throws Exception;

    JsonNode cancelTask(JsonNode params, GatewayRequest request) throws Exception;

    static McpGatewayService empty(tools.jackson.databind.ObjectMapper json) {
        return new McpGatewayService() {
            @Override
            public ObjectNode capabilities() {
                ObjectNode capabilities = json.createObjectNode();
                capabilities.putObject("tools").put("listChanged", true);
                capabilities.putObject("resources").put("listChanged", true);
                capabilities.putObject("prompts").put("listChanged", true);
                return capabilities;
            }

            @Override
            public ArrayNode listTools(GatewayRequest request) {
                return json.createArrayNode();
            }

            @Override
            public ArrayNode listResources(GatewayRequest request) {
                return json.createArrayNode();
            }

            @Override
            public ArrayNode listPrompts(GatewayRequest request) {
                return json.createArrayNode();
            }

            @Override
            public JsonNode callTool(String name, JsonNode params, GatewayRequest request) {
                throw new UnsupportedOperationException("tool registry is empty");
            }

            @Override
            public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) {
                throw new UnsupportedOperationException("resource registry is empty");
            }

            @Override
            public JsonNode getPrompt(String name, JsonNode params, GatewayRequest request) {
                throw new UnsupportedOperationException("prompt registry is empty");
            }

            @Override
            public JsonNode getTask(JsonNode params, GatewayRequest request) {
                throw new UnsupportedOperationException("tasks extension is not configured");
            }

            @Override
            public JsonNode updateTask(JsonNode params, GatewayRequest request) {
                throw new UnsupportedOperationException("tasks extension is not configured");
            }

            @Override
            public JsonNode cancelTask(JsonNode params, GatewayRequest request) {
                throw new UnsupportedOperationException("tasks extension is not configured");
            }
        };
    }
}

package icu.funkye.clever.audit;

import icu.funkye.clever.mcp.McpGatewayService;
import icu.funkye.clever.mcp.McpSnapshotAccess;
import icu.funkye.clever.routing.GatewayRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Objects;
import java.util.function.Supplier;

/** Audits MCP service operations after user/workload authentication and authorization constrained the request. */
public final class AuditedMcpGatewayService implements McpGatewayService {
    private final McpGatewayService delegate;
    private final DataPlaneAuditService audit;
    private final String serverId;

    public AuditedMcpGatewayService(McpGatewayService delegate, DataPlaneAuditService audit, String serverId) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.audit = Objects.requireNonNull(audit, "audit");
        this.serverId = serverId;
    }

    @Override
    public ObjectNode capabilities() {
        return delegate.capabilities();
    }

    @Override
    public ArrayNode listTools(GatewayRequest request) throws Exception {
        return execute(request, "tools/list", DataPlaneAuditService::toolsList, () -> delegate.listTools(request));
    }

    @Override
    public ArrayNode listTools(GatewayRequest request, McpSnapshotAccess.View initialView) throws Exception {
        return execute(
                request,
                "tools/list",
                DataPlaneAuditService::toolsList,
                () -> delegate.listTools(request, initialView));
    }

    @Override
    public ArrayNode listResources(GatewayRequest request) throws Exception {
        return execute(
                request, "resources/list", DataPlaneAuditService::resourcesList, () -> delegate.listResources(request));
    }

    @Override
    public ArrayNode listResources(GatewayRequest request, McpSnapshotAccess.View initialView) throws Exception {
        return execute(
                request,
                "resources/list",
                DataPlaneAuditService::resourcesList,
                () -> delegate.listResources(request, initialView));
    }

    @Override
    public ArrayNode listResourceTemplates(GatewayRequest request, McpSnapshotAccess.View initialView)
            throws Exception {
        if (initialView == null) return McpGatewayService.super.listResourceTemplates(request);
        return delegate.listResourceTemplates(request, initialView);
    }

    @Override
    public ArrayNode listPrompts(GatewayRequest request) throws Exception {
        return execute(
                request, "prompts/list", DataPlaneAuditService::promptsList, () -> delegate.listPrompts(request));
    }

    @Override
    public ArrayNode listPrompts(GatewayRequest request, McpSnapshotAccess.View initialView) throws Exception {
        return execute(
                request,
                "prompts/list",
                DataPlaneAuditService::promptsList,
                () -> delegate.listPrompts(request, initialView));
    }

    @Override
    public JsonNode callTool(String name, JsonNode params, GatewayRequest request) throws Exception {
        return execute(
                request,
                "tools/call",
                () -> DataPlaneAuditService.tool(name),
                () -> delegate.callTool(name, params, request));
    }

    @Override
    public JsonNode callTool(String name, JsonNode params, GatewayRequest request, McpSnapshotAccess.View initialView)
            throws Exception {
        return execute(
                request,
                "tools/call",
                () -> DataPlaneAuditService.tool(name),
                () -> delegate.callTool(name, params, request, initialView));
    }

    @Override
    public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) throws Exception {
        return execute(
                request,
                "resources/read",
                () -> DataPlaneAuditService.resource(uri),
                () -> delegate.readResource(uri, params, request));
    }

    @Override
    public JsonNode readResource(
            String uri, JsonNode params, GatewayRequest request, McpSnapshotAccess.View initialView) throws Exception {
        return execute(
                request,
                "resources/read",
                () -> DataPlaneAuditService.resource(uri),
                () -> delegate.readResource(uri, params, request, initialView));
    }

    @Override
    public JsonNode getPrompt(String name, JsonNode params, GatewayRequest request) throws Exception {
        return execute(
                request,
                "prompts/get",
                () -> DataPlaneAuditService.prompt(name),
                () -> delegate.getPrompt(name, params, request));
    }

    @Override
    public JsonNode getPrompt(String name, JsonNode params, GatewayRequest request, McpSnapshotAccess.View initialView)
            throws Exception {
        return execute(
                request,
                "prompts/get",
                () -> DataPlaneAuditService.prompt(name),
                () -> delegate.getPrompt(name, params, request, initialView));
    }

    @Override
    public JsonNode getTask(JsonNode params, GatewayRequest request) throws Exception {
        return execute(
                request,
                "tasks/get",
                () -> DataPlaneAuditService.task("tasks/get", params),
                () -> delegate.getTask(params, request));
    }

    @Override
    public JsonNode updateTask(JsonNode params, GatewayRequest request) throws Exception {
        return execute(
                request,
                "tasks/update",
                () -> DataPlaneAuditService.task("tasks/update", params),
                () -> delegate.updateTask(params, request));
    }

    @Override
    public JsonNode cancelTask(JsonNode params, GatewayRequest request) throws Exception {
        return execute(
                request,
                "tasks/cancel",
                () -> DataPlaneAuditService.task("tasks/cancel", params),
                () -> delegate.cancelTask(params, request));
    }

    private <T> T execute(
            GatewayRequest request,
            String method,
            Supplier<DataPlaneAuditService.AuditTarget> targetSupplier,
            ThrowingSupplier<T> operation)
            throws Exception {
        if (!audit.enabled()) return operation.get();
        DataPlaneAuditService.AuditTarget target = targetSupplier.get();
        try {
            T result = operation.get();
            audit.success(request, serverId, method, target);
            return result;
        } catch (Exception failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/audit/AuditedMcpGatewayService.java:177", failure);
            audit.failure(request, serverId, method, target, failure);
            throw failure;
        } catch (Error failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/audit/AuditedMcpGatewayService.java:182", failure);
            audit.failure(request, serverId, method, target, failure);
            throw failure;
        }
    }

    @FunctionalInterface
    private interface ThrowingSupplier<T> {
        T get() throws Exception;
    }
}

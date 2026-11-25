package icu.funkye.clever.audit;

import icu.funkye.clever.mcpapps.AppBridgeScopedMcpService;
import icu.funkye.clever.routing.GatewayRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * Data-plane audit decorator for MCP Apps/AppBridge.
 *
 * <p>Only operations that access resource contents or execute tools emit execution audit records. Discovery,
 * lifecycle and policy-only session validation intentionally remain un-audited here because AppBridge re-runs them
 * internally on every RPC; auditing those security checks would create misleading execution events.</p>
 */
public final class AuditedAppBridgeScopedMcpService implements AppBridgeScopedMcpService {
    private final AppBridgeScopedMcpService delegate;
    private final DataPlaneAuditService audit;
    private final String serverId;

    public AuditedAppBridgeScopedMcpService(
            AppBridgeScopedMcpService delegate, DataPlaneAuditService audit, String serverId) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.audit = Objects.requireNonNull(audit, "audit");
        this.serverId = serverId;
    }

    @Override
    public void beforeAppRequest(String method, boolean notification, GatewayRequest request) throws Exception {
        delegate.beforeAppRequest(method, notification, request);
    }

    @Override
    public ArrayNode listAppTools(GatewayRequest request) throws Exception {
        return delegate.listAppTools(request);
    }

    @Override
    public ArrayNode listResources(GatewayRequest request) throws Exception {
        return delegate.listResources(request);
    }

    @Override
    public ArrayNode listPrompts(GatewayRequest request) throws Exception {
        return delegate.listPrompts(request);
    }

    @Override
    public ArrayNode listAppResourceTemplates(GatewayRequest request) throws Exception {
        return delegate.listAppResourceTemplates(request);
    }

    @Override
    public void validateAppResourceAccess(String uri, GatewayRequest request) throws Exception {
        delegate.validateAppResourceAccess(uri, request);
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
    public JsonNode readAppResource(String uri, JsonNode params, GatewayRequest request) throws Exception {
        return execute(
                request,
                "resources/read",
                () -> DataPlaneAuditService.resource(uri),
                () -> delegate.readAppResource(uri, params, request));
    }

    @Override
    public JsonNode callAppTool(String name, JsonNode params, GatewayRequest request) throws Exception {
        return execute(
                request,
                "tools/call",
                () -> DataPlaneAuditService.tool(name),
                () -> delegate.callAppTool(name, params, request));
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
                    "core/src/main/java/icu/funkye/clever/audit/AuditedAppBridgeScopedMcpService.java:99", failure);
            audit.failure(request, serverId, method, target, failure);
            throw failure;
        } catch (Error failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/audit/AuditedAppBridgeScopedMcpService.java:104", failure);
            audit.failure(request, serverId, method, target, failure);
            throw failure;
        }
    }

    @FunctionalInterface
    private interface ThrowingSupplier<T> {
        T get() throws Exception;
    }
}

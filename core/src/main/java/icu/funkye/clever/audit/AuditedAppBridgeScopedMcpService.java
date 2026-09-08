package icu.funkye.clever.audit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import icu.funkye.clever.mcpapps.AppBridgeScopedMcpService;
import icu.funkye.clever.routing.GatewayRequest;
import java.util.Objects;

/**
 * Data-plane audit decorator for MCP Apps/AppBridge.
 *
 * <p>Only operations that access resource contents or execute tools emit execution audit records. Discovery,
 * lifecycle and ping traffic intentionally remain un-audited here because AppBridge internally re-runs resource
 * discovery to validate the session binding on every RPC; auditing that internal security check would create a
 * misleading resources/list event for every App message.</p>
 */
public final class AuditedAppBridgeScopedMcpService implements AppBridgeScopedMcpService {
    private final AppBridgeScopedMcpService delegate;
    private final DataPlaneAuditService audit;
    private final String serverId;

    public AuditedAppBridgeScopedMcpService(AppBridgeScopedMcpService delegate,
                                            DataPlaneAuditService audit,
                                            String serverId) {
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
    public ArrayNode listResourceTemplates(GatewayRequest request) throws Exception {
        return delegate.listResourceTemplates(request);
    }

    @Override
    public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) throws Exception {
        return audit.execute(request, serverId, "resources/read", DataPlaneAuditService.resource(uri),
                () -> delegate.readResource(uri, params, request));
    }

    @Override
    public JsonNode readAppResource(String uri, JsonNode params, GatewayRequest request) throws Exception {
        return audit.execute(request, serverId, "resources/read", DataPlaneAuditService.resource(uri),
                () -> delegate.readAppResource(uri, params, request));
    }

    @Override
    public JsonNode callAppTool(String name, JsonNode params, GatewayRequest request) throws Exception {
        return audit.execute(request, serverId, "tools/call", DataPlaneAuditService.tool(name),
                () -> delegate.callAppTool(name, params, request));
    }
}

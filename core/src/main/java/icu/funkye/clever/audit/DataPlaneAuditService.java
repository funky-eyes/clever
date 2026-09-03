package icu.funkye.clever.audit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.routing.GatewayRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;

/**
 * Opt-in durable audit adapter for authenticated MCP data-plane operations.
 *
 * <p>Only low-cardinality operation metadata and bounded resource identifiers are recorded. MCP
 * arguments, task input responses, credentials, response bodies and raw Resource URIs are never
 * copied into audit context.</p>
 */
public final class DataPlaneAuditService {
    private static final int MAX_NAME = 1024;
    private final AuditTrailService audit;
    private final boolean enabled;

    public DataPlaneAuditService(AuditTrailService audit, DataPlaneAuditSettings settings) {
        this.audit = Objects.requireNonNull(audit, "audit");
        this.enabled = Objects.requireNonNull(settings, "settings").enabled();
    }

    public static DataPlaneAuditService fromSystem(AuditTrailService audit) {
        return new DataPlaneAuditService(audit, DataPlaneAuditSettings.fromSystem());
    }

    public boolean enabled() {
        return enabled;
    }

    public void success(GatewayRequest request, String serverId, String mcpMethod,
                        AuditTarget target) {
        record(request, serverId, mcpMethod, target, true, null);
    }

    public void failure(GatewayRequest request, String serverId, String mcpMethod,
                        AuditTarget target, Throwable failure) {
        String error = failure == null ? "MCP operation failed"
                : "MCP operation failed: " + failure.getClass().getSimpleName();
        record(request, serverId, mcpMethod, target, false, error);
    }

    public void recordSubscription(GatewayRequest request, String serverId, boolean success, Throwable failure) {
        AuditTarget target = new AuditTarget(AuditAction.ACCESS, "subscription", null, "subscriptions/listen");
        if (success) success(request, serverId, "subscriptions/listen", target);
        else failure(request, serverId, "subscriptions/listen", target, failure);
    }

    private void record(GatewayRequest request, String serverId, String mcpMethod,
                        AuditTarget target, boolean success, String errorMessage) {
        if (!enabled || request == null || target == null) return;
        ObjectNode context = AuditTrailService.context();
        context.put("mcp_method", safeMethod(mcpMethod));
        if (serverId != null && !serverId.isBlank()) context.put("server_id", truncate(serverId, 64));
        context.put("data_plane", true);
        audit.log(request, target.action(), target.resourceType(), target.resourceId(), target.resourceName(),
                success, errorMessage, context);
    }

    public static AuditTarget toolsList() {
        return new AuditTarget(AuditAction.READ, "tool_catalog", null, "tools/list");
    }

    public static AuditTarget resourcesList() {
        return new AuditTarget(AuditAction.READ, "resource_catalog", null, "resources/list");
    }

    public static AuditTarget promptsList() {
        return new AuditTarget(AuditAction.READ, "prompt_catalog", null, "prompts/list");
    }

    public static AuditTarget tool(String name) {
        return new AuditTarget(AuditAction.EXECUTE, "tool", null, truncate(name, MAX_NAME));
    }

    public static AuditTarget resource(String uri) {
        return new AuditTarget(AuditAction.READ, "resource", fingerprint(uri), null);
    }

    public static AuditTarget prompt(String name) {
        return new AuditTarget(AuditAction.READ, "prompt", null, truncate(name, MAX_NAME));
    }

    public static AuditTarget task(String method, JsonNode params) {
        String id = params == null ? null : params.path("taskId").asText(null);
        AuditAction action = switch (method) {
            case "tasks/get" -> AuditAction.READ;
            case "tasks/update", "tasks/cancel" -> AuditAction.UPDATE;
            default -> AuditAction.ACCESS;
        };
        return new AuditTarget(action, "task", truncate(id, 64), method);
    }

    private static String fingerprint(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return "sha256:" + HexFormat.of().formatHex(
                    digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static String safeMethod(String method) {
        if (method == null || method.isBlank()) return "unknown";
        return truncate(method.trim().toLowerCase(Locale.ROOT), 128);
    }

    private static String truncate(String value, int max) {
        if (value == null) return null;
        String normalized = value.trim();
        if (normalized.isEmpty()) return null;
        return normalized.length() <= max ? normalized : normalized.substring(0, max);
    }

    public record AuditTarget(AuditAction action, String resourceType, String resourceId, String resourceName) {
        public AuditTarget {
            Objects.requireNonNull(action, "action");
            Objects.requireNonNull(resourceType, "resourceType");
        }
    }
}

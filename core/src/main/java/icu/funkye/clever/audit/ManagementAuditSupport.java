package icu.funkye.clever.audit;

import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;

/**
 * Small management-plane audit adapter. It intentionally derives resource metadata only from path parameters
 * and successful response projections; request bodies are never copied into audit context.
 */
public final class ManagementAuditSupport {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final int MAX_INSPECTED_RESPONSE_BYTES = 64 * 1024;

    private ManagementAuditSupport() {}

    public static void record(
            AuditTrailService audit,
            GatewayRequest request,
            AuditAction action,
            String resourceType,
            String permission,
            GatewayResponse response) {
        record(audit, request, action, resourceType, permission, response, null);
    }

    /** Extra context must be built from a fixed, non-sensitive field allowlist. */
    public static void record(
            AuditTrailService audit,
            GatewayRequest request,
            AuditAction action,
            String resourceType,
            String permission,
            GatewayResponse response,
            ObjectNode extraContext) {
        if (audit == null || request == null || action == null || resourceType == null || response == null) return;
        String resourceId = blankToNull(request.pathParam("id"));
        if (resourceId == null) resourceId = blankToNull(request.pathParam("root_uri"));
        String resourceName = blankToNull(request.pathParam("name"));
        if (response.status() < 400) {
            ResourceProjection projection = responseProjection(response);
            if (resourceId == null) resourceId = projection.id();
            if (resourceName == null) resourceName = projection.name();
        }
        boolean success = response.status() < 400;
        ObjectNode context = AuditTrailService.context();
        if (extraContext != null) context.set("change", extraContext);
        context.put("permission", permission == null ? "" : permission);
        context.put("http_status", response.status());
        audit.log(
                request,
                action,
                resourceType,
                resourceId,
                resourceName,
                success,
                success ? null : "HTTP " + response.status(),
                context);
    }

    /** Preserve direct A2A audit metadata while persisting it on the data-plane audit worker. */
    public static void recordDataPlane(
            DataPlaneAuditService audit,
            GatewayRequest request,
            AuditAction action,
            String resourceType,
            String permission,
            GatewayResponse response) {
        recordDataPlane(audit, null, request, action, resourceType, permission, response);
    }

    public static void recordLegacyDataPlane(
            AuditTrailService audit,
            GatewayRequest request,
            AuditAction action,
            String resourceType,
            String permission,
            GatewayResponse response) {
        recordDataPlane(null, audit, request, action, resourceType, permission, response);
    }

    private static void recordDataPlane(
            DataPlaneAuditService audit,
            AuditTrailService legacy,
            GatewayRequest request,
            AuditAction action,
            String resourceType,
            String permission,
            GatewayResponse response) {
        if ((audit == null && legacy == null)
                || request == null
                || action == null
                || resourceType == null
                || response == null) return;
        String resourceId = blankToNull(request.pathParam("id"));
        String resourceName = blankToNull(request.pathParam("name"));
        if (response.status() < 400) {
            ResourceProjection projection = responseProjection(response);
            if (resourceId == null) resourceId = projection.id();
            if (resourceName == null) resourceName = projection.name();
        }
        if (audit != null)
            audit.directA2A(request, action, resourceType, resourceId, resourceName, permission, response.status());
        else
            DataPlaneAuditService.legacyDirectA2A(
                    legacy, request, action, resourceType, resourceId, resourceName, permission, response.status());
    }

    private static ResourceProjection responseProjection(GatewayResponse response) {
        if (response.streaming()
                || response.body().length == 0
                || response.body().length > MAX_INSPECTED_RESPONSE_BYTES) {
            return ResourceProjection.EMPTY;
        }
        try {
            JsonNode root = JSON.readTree(new String(response.body(), StandardCharsets.UTF_8));
            if (root == null || !root.isObject()) return ResourceProjection.EMPTY;
            String id = text(root, "id");
            String name = text(root, "name");
            if (id == null) id = text(root, "uri");
            // Token creation wraps the public token projection and the one-time access_token in the same response.
            // Inspect only the nested token metadata object; never read or persist access_token.
            JsonNode token = root.get("token");
            if (token != null && token.isObject()) {
                if (id == null) id = text(token, "id");
                if (name == null) name = text(token, "name");
            }
            return new ResourceProjection(id, name);
        } catch (Exception ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/audit/ManagementAuditSupport.java:93", ignored);
            return ResourceProjection.EMPTY;
        }
    }

    private static String text(JsonNode root, String field) {
        JsonNode value = root.get(field);
        return value != null && value.isTextual() ? blankToNull(value.asText()) : null;
    }

    private static String blankToNull(String value) {
        if (value == null || value.isBlank()) return null;
        return value.trim();
    }

    private record ResourceProjection(String id, String name) {
        private static final ResourceProjection EMPTY = new ResourceProjection(null, null);
    }
}

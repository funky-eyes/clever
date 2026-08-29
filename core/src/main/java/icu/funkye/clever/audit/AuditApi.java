package icu.funkye.clever.audit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.management.ApiSecurity;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import java.util.Locale;
import java.util.Objects;
import java.util.function.LongSupplier;

/** Platform-admin compliance audit read API. */
public final class AuditApi {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final AuthService auth;
    private final AuditTrailStore store;
    private final AuditTrailService audit;
    private final LongSupplier clock;

    public AuditApi(AuthService auth, AuditTrailStore store, AuditTrailService audit) {
        this(auth, store, audit, System::currentTimeMillis);
    }

    AuditApi(AuthService auth, AuditTrailStore store, AuditTrailService audit, LongSupplier clock) {
        this.auth = auth;
        this.store = Objects.requireNonNull(store, "store");
        this.audit = Objects.requireNonNull(audit, "audit");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public void register(Router router) {
        router.get("/audit", ApiSecurity.permission(auth, "audit.read", this::search));
        router.get("/audit/export", ApiSecurity.permission(auth, "audit.export", this::export));
        router.get("/audit/{id}", ApiSecurity.permission(auth, "audit.read", this::get));
    }

    private GatewayResponse get(GatewayRequest request) throws Exception {
        String id = request.pathParam("id");
        if (id == null || id.isBlank() || id.length() > 64) return ApiSecurity.error(400, "Invalid audit id");
        AuditRecord record = store.get(id).orElse(null);
        if (record == null) return ApiSecurity.error(404, "Audit record not found");
        return GatewayResponse.json(200, json(record).toString());
    }

    GatewayResponse export(GatewayRequest request) throws Exception {
        long requestStartedAt = clock.getAsLong();
        Long requestedTo = number(request.queryParam("to"), "to");
        Long afterTimestamp = number(request.queryParam("after_timestamp"), "after_timestamp");
        String afterId = trim(request.queryParam("after_id"));
        boolean continuation = afterTimestamp != null || afterId != null;
        if (continuation && requestedTo == null) {
            throw new IllegalArgumentException("to is required when continuing an audit export");
        }
        long snapshotTo = requestedTo == null ? Math.max(0L, requestStartedAt - 1L) : requestedTo;
        // Only a new export is constrained by this node's wall clock. A continuation must
        // accept the boundary returned by another replica even if clocks are temporarily skewed.
        if (!continuation && snapshotTo >= requestStartedAt) {
            throw new IllegalArgumentException("to must be earlier than the export request start");
        }
        AuditExportQuery query = new AuditExportQuery(
                trim(request.queryParam("user_id")),
                action(request.queryParam("action")),
                trim(request.queryParam("resource_type")),
                trim(request.queryParam("resource_id")),
                bool(request.queryParam("success")),
                number(request.queryParam("from"), "from"),
                snapshotTo,
                afterTimestamp,
                afterId,
                boundedInt(request.queryParam("limit"), "limit", 250, 1, 500));

        ObjectNode auditContext = AuditTrailService.context();
        if (query.fromTimestamp() != null) auditContext.put("from", query.fromTimestamp());
        auditContext.put("snapshot_to", query.toTimestamp());
        auditContext.put("limit", query.limit());
        auditContext.put("continuation", continuation);
        try {
            AuditExportPage page = store.exportPage(query);
            ArrayNode items = JSON.createArrayNode();
            for (AuditRecord record : page.items()) items.add(json(record));
            ObjectNode response = JSON.createObjectNode();
            response.put("schema", "clever.audit.export.v1");
            response.put("order", "timestamp_asc_id_asc");
            response.put("snapshot_to", query.toTimestamp());
            response.set("items", items);
            response.put("count", items.size());
            response.put("limit", query.limit());
            response.put("has_more", page.hasMore());
            if (page.hasMore()) {
                ObjectNode next = response.putObject("next_cursor");
                next.put("to", query.toTimestamp());
                next.put("after_timestamp", page.nextAfterTimestamp());
                next.put("after_id", page.nextAfterId());
            } else {
                response.putNull("next_cursor");
            }
            auditContext.put("record_count", items.size());
            auditContext.put("has_more", page.hasMore());
            audit.log(request, AuditAction.EXPORT, "audit", null, "compliance-audit-export",
                    true, null, auditContext);
            return GatewayResponse.json(200, response.toString());
        } catch (Exception e) {
            auditContext.put("error_type", e.getClass().getSimpleName());
            audit.log(request, AuditAction.EXPORT, "audit", null, "compliance-audit-export",
                    false, "Audit export failed", auditContext);
            throw e;
        }
    }

    private GatewayResponse search(GatewayRequest request) throws Exception {
        AuditQuery query = new AuditQuery(
                trim(request.queryParam("user_id")),
                action(request.queryParam("action")),
                trim(request.queryParam("resource_type")),
                trim(request.queryParam("resource_id")),
                bool(request.queryParam("success")),
                number(request.queryParam("from"), "from"),
                number(request.queryParam("to"), "to"),
                boundedInt(request.queryParam("limit"), "limit", 100, 1, 1000),
                boundedInt(request.queryParam("offset"), "offset", 0, 0, 100_000));
        ArrayNode items = JSON.createArrayNode();
        for (AuditRecord record : store.search(query)) items.add(json(record));
        ObjectNode response = JSON.createObjectNode();
        response.set("items", items);
        response.put("count", items.size());
        response.put("limit", query.limit());
        response.put("offset", query.offset());
        return GatewayResponse.json(200, response.toString());
    }

    private static ObjectNode json(AuditRecord record) {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", record.id());
        node.put("timestamp", record.timestamp());
        put(node, "correlation_id", record.correlationId());
        node.put("action", record.action().name().toLowerCase(Locale.ROOT));
        put(node, "resource_type", record.resourceType());
        put(node, "resource_id", record.resourceId());
        put(node, "resource_name", record.resourceName());
        put(node, "user_id", record.userId());
        put(node, "user_email", record.userEmail());
        put(node, "team_id", record.teamId());
        put(node, "client_ip", record.clientIp());
        put(node, "user_agent", record.userAgent());
        put(node, "request_path", record.requestPath());
        put(node, "request_method", record.requestMethod());
        put(node, "auth_method", record.authMethod());
        put(node, "data_classification", record.dataClassification());
        node.put("requires_review", record.requiresReview());
        node.put("success", record.success());
        put(node, "error_message", record.errorMessage());
        if (record.contextJson() != null && !record.contextJson().isBlank()) {
            try {
                JsonNode context = JSON.readTree(record.contextJson());
                node.set("context", context == null ? JSON.nullNode() : context);
            } catch (Exception ignored) {
                node.put("context_parse_error", true);
            }
        }
        return node;
    }

    private static void put(ObjectNode node, String name, String value) {
        if (value == null) node.putNull(name); else node.put(name, value);
    }

    private static AuditAction action(String value) {
        String trimmed = trim(value);
        if (trimmed == null) return null;
        try {
            return AuditAction.valueOf(trimmed.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("action must be one of create,read,update,delete,execute,access,export,import");
        }
    }

    private static Boolean bool(String value) {
        String trimmed = trim(value);
        if (trimmed == null) return null;
        if ("true".equalsIgnoreCase(trimmed)) return true;
        if ("false".equalsIgnoreCase(trimmed)) return false;
        throw new IllegalArgumentException("success must be true or false");
    }

    private static Long number(String value, String name) {
        String trimmed = trim(value);
        if (trimmed == null) return null;
        try {
            long parsed = Long.parseLong(trimmed);
            if (parsed < 0) throw new IllegalArgumentException(name + " must be non-negative epoch milliseconds");
            return parsed;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be epoch milliseconds");
        }
    }

    private static int boundedInt(String value, String name, int fallback, int min, int max) {
        String trimmed = trim(value);
        if (trimmed == null) return fallback;
        try {
            int parsed = Integer.parseInt(trimmed);
            if (parsed < min || parsed > max) throw new IllegalArgumentException(name + " must be between " + min + " and " + max);
            return parsed;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be an integer");
        }
    }

    private static String trim(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}

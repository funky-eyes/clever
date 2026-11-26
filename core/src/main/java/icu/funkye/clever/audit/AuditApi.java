package icu.funkye.clever.audit;

import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.management.ApiSecurity;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;

/** Platform-admin compliance audit read API. */
public final class AuditApi {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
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
        router.get("/audit", ApiSecurity.globalPermission(auth, "audit.read", this::search));
        router.get("/audit/export", ApiSecurity.globalPermission(auth, "audit.export", this::export));
        router.post(
                "/audit/archive/receipts",
                ApiSecurity.globalPermission(auth, "audit.archive.ack", this::acknowledgeArchiveReceipts));
        router.get("/audit/{id}", ApiSecurity.globalPermission(auth, "audit.read", this::get));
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
            for (AuditRecord record : page.items()) {
                ObjectNode item = json(record);
                item.put("content_sha256", AuditRecordFingerprint.sha256(record));
                items.add(item);
            }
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
            audit.log(request, AuditAction.EXPORT, "audit", null, "compliance-audit-export", true, null, auditContext);
            return GatewayResponse.json(200, response.toString());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/audit/AuditApi.java:120", e);
            auditContext.put("error_type", e.getClass().getSimpleName());
            audit.log(
                    request,
                    AuditAction.EXPORT,
                    "audit",
                    null,
                    "compliance-audit-export",
                    false,
                    "Audit export failed",
                    auditContext);
            throw e;
        }
    }

    GatewayResponse acknowledgeArchiveReceipts(GatewayRequest request) throws Exception {
        ObjectNode body = objectBody(request);
        String destination = AuditArchiveReceipt.normalizeDestination(requiredText(body, "destination"));
        JsonNode itemsNode = body.get("items");
        if (itemsNode == null || !itemsNode.isArray() || itemsNode.isEmpty() || itemsNode.size() > 500) {
            throw new IllegalArgumentException("items must be an array containing between 1 and 500 receipts");
        }

        String acknowledgedBy =
                request.principal() == null ? null : request.principal().subject();
        if (acknowledgedBy == null || acknowledgedBy.isBlank()) {
            throw new SecurityException("Authenticated principal subject is required for archive acknowledgement");
        }

        List<AuditArchiveReceipt> seeds = new ArrayList<>(itemsNode.size());
        List<String> auditIds = new ArrayList<>(itemsNode.size());
        Set<String> seen = new HashSet<>();
        for (JsonNode node : itemsNode) {
            if (node == null || !node.isObject()) throw new IllegalArgumentException("each receipt must be an object");
            String auditId = requiredText(node, "audit_id");
            String hash = requiredText(node, "content_sha256");
            String archiveRef = nullableText(node, "archive_ref");
            AuditArchiveReceipt seed =
                    new AuditArchiveReceipt(destination, auditId, hash, archiveRef, 0L, acknowledgedBy);
            if (!seen.add(seed.auditId()))
                throw new IllegalArgumentException("duplicate audit_id in receipt batch: " + seed.auditId());
            seeds.add(seed);
            auditIds.add(seed.auditId());
        }

        Map<String, AuditRecord> records = store.getAll(auditIds);
        if (records.size() != seeds.size()) {
            return ApiSecurity.error(404, "One or more audit records were not found");
        }
        for (AuditArchiveReceipt seed : seeds) {
            AuditRecord record = records.get(seed.auditId());
            if (record == null) return ApiSecurity.error(404, "One or more audit records were not found");
            if (!seed.contentSha256().equals(AuditRecordFingerprint.sha256(record))) {
                return ApiSecurity.error(409, "content_sha256 does not match the current audit record");
            }
        }

        long archivedAt = clock.getAsLong();
        List<AuditArchiveReceipt> receipts = new ArrayList<>(seeds.size());
        for (AuditArchiveReceipt seed : seeds) {
            receipts.add(new AuditArchiveReceipt(
                    seed.destination(),
                    seed.auditId(),
                    seed.contentSha256(),
                    seed.archiveRef(),
                    archivedAt,
                    seed.acknowledgedBy()));
        }

        ObjectNode auditContext = AuditTrailService.context();
        auditContext.put("destination", destination);
        auditContext.put("requested_count", receipts.size());
        try {
            AuditArchiveReceiptWriteResult result = store.acknowledgeArchiveReceipts(receipts);
            auditContext.put("acknowledged_count", result.acknowledged());
            auditContext.put("existing_count", result.existing());
            audit.log(
                    request, AuditAction.UPDATE, "audit_archive_receipt", null, destination, true, null, auditContext);
            ObjectNode response = JSON.createObjectNode();
            response.put("destination", destination);
            response.put("acknowledged", result.acknowledged());
            response.put("existing", result.existing());
            response.put("total", result.total());
            return GatewayResponse.json(200, response.toString());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/audit/AuditApi.java:206", e);
            auditContext.put("error_type", e.getClass().getSimpleName());
            audit.log(
                    request,
                    AuditAction.UPDATE,
                    "audit_archive_receipt",
                    null,
                    destination,
                    false,
                    "Archive receipt acknowledgement failed",
                    auditContext);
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
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/audit/AuditApi.java:269", ignored);
                node.put("context_parse_error", true);
            }
        }
        return node;
    }

    private static ObjectNode objectBody(GatewayRequest request) throws Exception {
        JsonNode body = JSON.readTree(request.body());
        if (body == null || !body.isObject()) throw new IllegalArgumentException("JSON object body required");
        return (ObjectNode) body;
    }

    private static String requiredText(JsonNode body, String field) {
        String value = nullableText(body, field);
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required");
        return value;
    }

    private static String nullableText(JsonNode body, String field) {
        JsonNode value = body.get(field);
        if (value == null || value.isNull()) return null;
        if (!value.isTextual()) throw new IllegalArgumentException(field + " must be a string");
        return value.asText();
    }

    private static void put(ObjectNode node, String name, String value) {
        if (value == null) node.putNull(name);
        else node.put(name, value);
    }

    private static AuditAction action(String value) {
        String trimmed = trim(value);
        if (trimmed == null) return null;
        try {
            return AuditAction.valueOf(trimmed.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/audit/AuditApi.java:307", e);
            throw new IllegalArgumentException(
                    "action must be one of create,read,update,delete,execute,access,export,import");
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
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/audit/AuditApi.java:330", e);
            throw new IllegalArgumentException(name + " must be epoch milliseconds");
        }
    }

    private static int boundedInt(String value, String name, int fallback, int min, int max) {
        String trimmed = trim(value);
        if (trimmed == null) return fallback;
        try {
            int parsed = Integer.parseInt(trimmed);
            if (parsed < min || parsed > max)
                throw new IllegalArgumentException(name + " must be between " + min + " and " + max);
            return parsed;
        } catch (NumberFormatException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/audit/AuditApi.java:345", e);
            throw new IllegalArgumentException(name + " must be an integer");
        }
    }

    private static String trim(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}

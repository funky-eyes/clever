package icu.funkye.clever.configuration;

import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.management.ApiSecurity;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** ContextForge-compatible /export surface. Import is implemented separately to keep mutations auditable. */
public final class ConfigurationApi {
    private static final ObjectMapper JSON = JsonMapper.builderWithJackson2Defaults()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();
    private final AuthService auth;
    private final ConfigurationExportService exports;
    private final ConfigurationImportService imports;
    private final AuditTrailService audit;

    public ConfigurationApi(AuthService auth, ConfigurationExportService exports, ConfigurationImportService imports) {
        this(auth, exports, imports, null);
    }

    public ConfigurationApi(
            AuthService auth,
            ConfigurationExportService exports,
            ConfigurationImportService imports,
            AuditTrailService audit) {
        this.auth = auth;
        this.exports = exports;
        this.imports = imports;
        this.audit = audit;
    }

    public void register(Router router) {
        router.get("/export", ApiSecurity.permission(auth, "admin.export", this::export));
        router.post("/export/selective", ApiSecurity.permission(auth, "admin.export", this::exportSelective));
        router.post("/import", ApiSecurity.permission(auth, "admin.import", this::importConfiguration));
        router.get("/import/status/{id}", ApiSecurity.permission(auth, "admin.import", this::importStatus));
    }

    private GatewayResponse importStatus(GatewayRequest request) throws Exception {
        String raw = request.pathParam("id");
        final String importId;
        try {
            importId = java.util.UUID.fromString(raw).toString();
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/configuration/ConfigurationApi.java:58", e);
            return ApiSecurity.error(400, "Invalid import id");
        }
        var status = imports.status(request.principal(), importId);
        if (status.isEmpty()) return ApiSecurity.error(404, "Import status not found");
        return GatewayResponse.json(200, status.orElseThrow().toJson().toString());
    }

    private GatewayResponse importConfiguration(GatewayRequest request) throws Exception {
        JsonNode parsed = JSON.readTree(request.body());
        if (!(parsed instanceof ObjectNode body)) return ApiSecurity.error(400, "JSON object body required");
        JsonNode rawImport = body.get("import_data");
        if (!(rawImport instanceof ObjectNode importData))
            return ApiSecurity.error(400, "import_data must be an object");
        if (body.has("dry_run") && !body.get("dry_run").isBoolean())
            return ApiSecurity.error(400, "dry_run must be a boolean");
        boolean dryRun = body.path("dry_run").asBoolean(false);
        ConfigurationImportService.ConflictStrategy strategy = ConfigurationImportService.ConflictStrategy.parse(
                body.hasNonNull("conflict_strategy")
                        ? body.path("conflict_strategy").asText()
                        : "update");
        String rekeySecret =
                body.hasNonNull("rekey_secret") ? body.path("rekey_secret").asText() : null;
        Map<String, Set<String>> selectedEntities = parseSelections(body.get("selected_entities"));
        ObjectNode auditContext = importAuditContext(dryRun, strategy, rekeySecret, selectedEntities);
        try {
            if (dryRun) {
                ConfigurationImportService.ImportPlan plan =
                        imports.dryRun(request.principal(), importData, strategy, rekeySecret, selectedEntities);
                auditContext.put("total", plan.total());
                auditContext.put("processed", plan.processed());
                auditContext.put("would_create", plan.wouldCreate());
                auditContext.put("would_update", plan.wouldUpdate());
                auditContext.put("would_skip", plan.wouldSkip());
                audit(
                        request,
                        AuditAction.IMPORT,
                        plan.importId(),
                        plan.valid(),
                        plan.valid() ? null : String.join("; ", plan.errors()),
                        auditContext);
                return GatewayResponse.json(
                        plan.valid() ? 200 : 400, plan.toJson().toString());
            }
            ConfigurationImportService.ApplyResult result =
                    imports.apply(request.principal(), importData, strategy, rekeySecret, selectedEntities);
            auditContext.put("total", result.total());
            auditContext.put("processed", result.processed());
            auditContext.put("created", result.created());
            auditContext.put("updated", result.updated());
            auditContext.put("skipped", result.skipped());
            auditContext.put("failed", result.failed());
            boolean success = result.failed() == 0 && !"failed".equals(result.status());
            audit(
                    request,
                    AuditAction.IMPORT,
                    result.importId(),
                    success,
                    success ? null : String.join("; ", result.errors()),
                    auditContext);
            int status = "failed".equals(result.status()) ? 400 : 200;
            return GatewayResponse.json(status, result.toJson().toString());
        } catch (ConfigurationExportService.ExportSecretUnavailableException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/configuration/ConfigurationApi.java:122", e);
            audit(request, AuditAction.IMPORT, null, false, e.getMessage(), auditContext);
            return ApiSecurity.error(503, e.getMessage());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/configuration/ConfigurationApi.java:127", e);
            audit(request, AuditAction.IMPORT, null, false, e.getMessage(), auditContext);
            throw e;
        }
    }

    private static Map<String, Set<String>> parseSelections(JsonNode raw) {
        if (raw == null || raw.isNull()) return Map.of();
        if (!(raw instanceof ObjectNode object))
            throw new IllegalArgumentException("selected_entities must be an object");
        LinkedHashMap<String, Set<String>> selections = new LinkedHashMap<>();
        object.properties().iterator().forEachRemaining(entry -> {
            if (!entry.getValue().isArray()) {
                throw new IllegalArgumentException(entry.getKey() + " selected_entities value must be an array");
            }
            LinkedHashSet<String> values = new LinkedHashSet<>();
            for (JsonNode value : entry.getValue()) {
                if (!value.isTextual()) {
                    throw new IllegalArgumentException(entry.getKey() + " selected_entities values must be strings");
                }
                if (!value.asText().isBlank()) values.add(value.asText().trim());
            }
            selections.put(entry.getKey(), Set.copyOf(values));
        });
        return Map.copyOf(selections);
    }

    private GatewayResponse exportSelective(GatewayRequest request) throws Exception {
        JsonNode parsed = JSON.readTree(request.body());
        if (!(parsed instanceof ObjectNode body)) return ApiSecurity.error(400, "JSON object body required");
        java.util.LinkedHashMap<String, Set<String>> selections = new java.util.LinkedHashMap<>();
        var fields = body.properties().iterator();
        while (fields.hasNext()) {
            var entry = fields.next();
            if (!entry.getValue().isArray())
                return ApiSecurity.error(400, entry.getKey() + " selection must be an array");
            LinkedHashSet<String> values = new LinkedHashSet<>();
            for (JsonNode value : entry.getValue()) {
                if (!value.isTextual())
                    return ApiSecurity.error(400, entry.getKey() + " selection values must be strings");
                if (!value.asText().isBlank()) values.add(value.asText().trim());
            }
            selections.put(entry.getKey(), Set.copyOf(values));
        }
        boolean includeDependencies = bool(request, "include_dependencies", true);
        ObjectNode auditContext = AuditTrailService.context();
        auditContext.put("selective", true);
        auditContext.put("include_dependencies", includeDependencies);
        auditContext.set("selected_type_counts", selectionCounts(selections));
        try {
            ObjectNode result = exports.exportSelective(request.principal(), selections, includeDependencies);
            copyEntityCounts(result, auditContext);
            audit(request, AuditAction.EXPORT, "selective", true, null, auditContext);
            return GatewayResponse.json(200, result.toString());
        } catch (ConfigurationExportService.ExportSecretUnavailableException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/configuration/ConfigurationApi.java:183", e);
            audit(request, AuditAction.EXPORT, "selective", false, e.getMessage(), auditContext);
            return ApiSecurity.error(503, e.getMessage());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/configuration/ConfigurationApi.java:188", e);
            audit(request, AuditAction.EXPORT, "selective", false, e.getMessage(), auditContext);
            throw e;
        }
    }

    private GatewayResponse export(GatewayRequest request) throws Exception {
        String format = text(request, "export_format", "json");
        if (!"json".equalsIgnoreCase(format)) return ApiSecurity.error(400, "Only json export_format is supported");
        ConfigurationExportService.Options options = new ConfigurationExportService.Options(
                csv(request.queryParam("types")),
                csv(request.queryParam("exclude_types")),
                csv(request.queryParam("tags")),
                bool(request, "include_inactive", false),
                bool(request, "include_dependencies", true));
        ObjectNode auditContext = AuditTrailService.context();
        auditContext.put("selective", false);
        auditContext.put("include_inactive", options.includeInactive());
        auditContext.put("include_dependencies", options.includeDependencies());
        auditContext.set("types", stringArray(options.includeTypes()));
        auditContext.set("exclude_types", stringArray(options.excludeTypes()));
        auditContext.set("tags", stringArray(options.tags()));
        try {
            ObjectNode result = exports.export(request.principal(), options);
            copyEntityCounts(result, auditContext);
            audit(request, AuditAction.EXPORT, "full", true, null, auditContext);
            return GatewayResponse.json(200, result.toString());
        } catch (ConfigurationExportService.ExportSecretUnavailableException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/configuration/ConfigurationApi.java:217", e);
            audit(request, AuditAction.EXPORT, "full", false, e.getMessage(), auditContext);
            return ApiSecurity.error(503, e.getMessage());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/configuration/ConfigurationApi.java:222", e);
            audit(request, AuditAction.EXPORT, "full", false, e.getMessage(), auditContext);
            throw e;
        }
    }

    private void audit(
            GatewayRequest request,
            AuditAction action,
            String resourceId,
            boolean success,
            String errorMessage,
            JsonNode context) {
        if (audit == null) return;
        audit.log(
                request,
                action,
                "configuration",
                resourceId,
                action.name().toLowerCase(java.util.Locale.ROOT),
                success,
                errorMessage,
                context);
    }

    private static ObjectNode importAuditContext(
            boolean dryRun,
            ConfigurationImportService.ConflictStrategy strategy,
            String rekeySecret,
            Map<String, Set<String>> selections) {
        ObjectNode context = AuditTrailService.context();
        context.put("dry_run", dryRun);
        context.put("conflict_strategy", strategy.name().toLowerCase(java.util.Locale.ROOT));
        context.put("rekey_requested", rekeySecret != null && !rekeySecret.isBlank());
        context.set("selected_type_counts", selectionCounts(selections));
        return context;
    }

    private static ObjectNode selectionCounts(Map<String, ? extends Set<String>> selections) {
        ObjectNode counts = JSON.createObjectNode();
        selections.forEach((type, values) -> counts.put(type, values == null ? 0 : values.size()));
        return counts;
    }

    private static tools.jackson.databind.node.ArrayNode stringArray(Set<String> values) {
        var result = JSON.createArrayNode();
        values.stream().sorted().forEach(result::add);
        return result;
    }

    private static void copyEntityCounts(ObjectNode exportResult, ObjectNode auditContext) {
        JsonNode counts = exportResult.path("metadata").path("entity_counts");
        if (counts.isObject()) auditContext.set("entity_counts", counts.deepCopy());
    }

    private static String text(GatewayRequest request, String name, String fallback) {
        String value = request.queryParam(name);
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static boolean bool(GatewayRequest request, String name, boolean fallback) {
        String value = request.queryParam(name);
        if (value == null || value.isBlank()) return fallback;
        if ("true".equalsIgnoreCase(value)) return true;
        if ("false".equalsIgnoreCase(value)) return false;
        throw new IllegalArgumentException(name + " must be true or false");
    }

    private static Set<String> csv(String value) {
        if (value == null || value.isBlank()) return Set.of();
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (String part : value.split(",")) {
            String item = part.trim();
            if (!item.isEmpty()) result.add(item);
        }
        return Set.copyOf(result);
    }
}

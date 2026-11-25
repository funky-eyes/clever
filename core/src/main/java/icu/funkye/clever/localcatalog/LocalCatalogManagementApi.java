package icu.funkye.clever.localcatalog;

import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.ManagementAuditSupport;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.mcp.McpResultSemantics;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerRegistryService;
import icu.funkye.clever.servers.ServerStore;
import icu.funkye.clever.subscriptions.RegistryChangePublisher;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** ContextForge-compatible CRUD for locally-authored REST Tools, Resources and Prompts. */
public final class LocalCatalogManagementApi {
    private static final ObjectMapper JSON = JsonMapper.builderWithJackson2Defaults()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build();
    private static final BoundedJsonSchemaValidator SCHEMA_VALIDATOR = new BoundedJsonSchemaValidator();
    private final LocalCatalogStore catalog;
    private final ServerStore servers;
    private final AuthService auth;
    private final IdentityStore identities;
    private final RegistryChangePublisher changes;
    private final AuditTrailService audit;
    private final OpenApiToolImportService openApi = new OpenApiToolImportService();
    private final OpenApiSchemaCompatibilityService openApiSchemas;
    private final McpAppsPolicy mcpApps;

    public LocalCatalogManagementApi(
            LocalCatalogStore catalog,
            ServerStore servers,
            AuthService auth,
            IdentityStore identities,
            RegistryChangePublisher changes) {
        this(catalog, servers, auth, identities, changes, null, null);
    }

    public LocalCatalogManagementApi(
            LocalCatalogStore catalog,
            ServerStore servers,
            AuthService auth,
            IdentityStore identities,
            RegistryChangePublisher changes,
            AuditTrailService audit) {
        this(catalog, servers, auth, identities, changes, audit, null);
    }

    public LocalCatalogManagementApi(
            LocalCatalogStore catalog,
            ServerStore servers,
            AuthService auth,
            IdentityStore identities,
            RegistryChangePublisher changes,
            AuditTrailService audit,
            OpenApiSchemaCompatibilityService openApiSchemas) {
        this(catalog, servers, auth, identities, changes, audit, openApiSchemas, new McpAppsPolicy(false));
    }

    public LocalCatalogManagementApi(
            LocalCatalogStore catalog,
            ServerStore servers,
            AuthService auth,
            IdentityStore identities,
            RegistryChangePublisher changes,
            AuditTrailService audit,
            OpenApiSchemaCompatibilityService openApiSchemas,
            McpAppsPolicy mcpApps) {
        this.catalog = catalog;
        this.servers = servers;
        this.auth = auth;
        this.identities = identities;
        this.changes = changes;
        this.audit = audit;
        this.openApiSchemas = openApiSchemas;
        this.mcpApps = java.util.Objects.requireNonNull(mcpApps, "mcpApps");
    }

    public void register(Router router) {
        router.post("/tools", secure("tools.create", AuditAction.CREATE, "local_tool", this::createTool));
        router.post(
                "/tools/import-openapi",
                secure("tools.create", AuditAction.IMPORT, "openapi_tools", this::importOpenApi));
        router.post(
                "/v1/tools/import-openapi",
                secure("tools.create", AuditAction.IMPORT, "openapi_tools", this::importOpenApi));
        router.post("/tools/generate-schemas-from-openapi", secure("tools.create", this::generateSchemasFromOpenApi));
        router.post(
                "/v1/tools/generate-schemas-from-openapi", secure("tools.create", this::generateSchemasFromOpenApi));
        router.post(
                "/admin/tools/generate-schemas-from-openapi", secure("tools.create", this::generateSchemasFromOpenApi));
        router.get("/tools/{id}", secure("tools.read", this::getTool));
        router.put("/tools/{id}", secure("tools.update", AuditAction.UPDATE, "local_tool", this::updateTool));
        router.delete("/tools/{id}", secure("tools.delete", AuditAction.DELETE, "local_tool", this::deleteTool));

        router.post(
                "/resources", secure("resources.create", AuditAction.CREATE, "local_resource", this::createResource));
        router.get("/resources/{id}", secure("resources.read", this::getResource));
        router.put(
                "/resources/{id}",
                secure("resources.update", AuditAction.UPDATE, "local_resource", this::updateResource));
        router.delete(
                "/resources/{id}",
                secure("resources.delete", AuditAction.DELETE, "local_resource", this::deleteResource));

        router.post("/prompts", secure("prompts.create", AuditAction.CREATE, "local_prompt", this::createPrompt));
        router.get("/prompts/{id}", secure("prompts.read", this::getPrompt));
        router.put("/prompts/{id}", secure("prompts.update", AuditAction.UPDATE, "local_prompt", this::updatePrompt));
        router.delete(
                "/prompts/{id}", secure("prompts.delete", AuditAction.DELETE, "local_prompt", this::deletePrompt));
    }

    private GatewayHandler secure(String permission, GatewayHandler delegate) {
        return secure(permission, null, null, delegate);
    }

    private GatewayHandler secure(
            String permission, AuditAction auditAction, String resourceType, GatewayHandler delegate) {
        return request -> {
            Principal principal;
            try {
                principal = auth.authenticate(request);
            } catch (AuthenticationException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java:145", e);
                return unauthorized(e.getMessage());
            }
            if (!principal.authenticated()) return unauthorized("Authentication required");
            GatewayRequest authenticated = request.withPrincipal(principal);
            if (!principal.hasPermission(permission)) {
                GatewayResponse denied = error(403, "Missing permission: " + permission);
                ManagementAuditSupport.record(audit, authenticated, auditAction, resourceType, permission, denied);
                return denied;
            }
            GatewayResponse response;
            try {
                response = delegate.handle(authenticated);
            } catch (SecurityException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java:160", e);
                response = error(403, e.getMessage());
            } catch (IllegalArgumentException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java:164", e);
                response = error(400, e.getMessage());
            } catch (IllegalStateException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java:168", e);
                response = error(409, e.getMessage());
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java:172", e);
                response = error(502, "Local catalog operation failed");
            }
            ManagementAuditSupport.record(audit, authenticated, auditAction, resourceType, permission, response);
            return response;
        };
    }

    private GatewayResponse createTool(GatewayRequest request) throws Exception {
        ObjectNode body = objectBody(request);
        String name = requiredText(body, "name");
        if (catalog.findToolByName(name).isPresent()) return error(409, "Tool name already exists: " + name);
        Scope scope = createScope(request.principal(), body, "tools.create");
        long now = System.currentTimeMillis();
        Long timeout = nullableLong(first(body, "timeout_ms", "timeout"));
        String url = requiredText(body, "url");
        JsonNode extensionMetadata = objectOrNull(first(body, "extensionMetadata", "extension_metadata"));
        mcpApps.validateToolExtensionMetadata(extensionMetadata);
        String baseUrl = nullableText(body, "base_url");
        String pathTemplate = nullableText(body, "path_template");
        ObjectNode queryMapping = objectOrEmpty(body.get("query_mapping"));
        ObjectNode headerMapping = objectOrEmpty(body.get("header_mapping"));
        ObjectNode cookieMapping = objectOrEmpty(body.get("cookie_mapping"));
        String bodyMode = nullableText(body, "body_mode");
        String bodyArgument = nullableText(body, "body_argument");
        String bodyContentType = nullableText(body, "body_content_type");
        ArrayNode allowlist = arrayOrEmpty(body.get("allowlist"));
        ArrayNode pluginChainPre = arrayOrEmpty(body.get("plugin_chain_pre"));
        ArrayNode pluginChainPost = arrayOrEmpty(body.get("plugin_chain_post"));
        String jsonPathFilter = JqFilterProgram.validateForStorage(nullableText(body, "jsonpath_filter"));
        validatePassthrough(
                url,
                baseUrl,
                pathTemplate,
                queryMapping,
                headerMapping,
                cookieMapping,
                bodyMode,
                bodyArgument,
                bodyContentType,
                allowlist,
                pluginChainPre,
                pluginChainPost,
                timeout);
        LocalToolRecord record = new LocalToolRecord(
                UUID.randomUUID().toString(),
                name,
                firstText(body, "displayName", "display_name"),
                url,
                normalizeMethod(firstTextOr(body, "POST", "request_type", "requestType")),
                nullableText(body, "description"),
                objectOrEmpty(first(body, "headers")),
                objectOrDefault(first(body, "input_schema", "inputSchema"), defaultInputSchema()),
                copyOrNull(first(body, "output_schema", "outputSchema")),
                copyOrNull(body.get("annotations")),
                extensionMetadata,
                jsonPathFilter,
                arrayOrEmpty(body.get("tags")),
                nullableText(body, "auth_type"),
                objectOrNull(first(body, "auth_config", "auth_value")),
                nullableInt(body, "rate_limit"),
                timeout,
                baseUrl,
                pathTemplate,
                queryMapping,
                headerMapping,
                cookieMapping,
                bodyMode,
                bodyArgument,
                bodyContentType,
                bool(body, "expose_passthrough", true),
                allowlist,
                pluginChainPre,
                pluginChainPost,
                bool(body, "enabled", bool(body, "is_active", true)),
                scope.visibility(),
                scope.teamId(),
                scope.ownerId(),
                now,
                now,
                0L);
        validateMcpToolRecord(record);
        boolean transactionalNotification = changes != null && catalog.supportsTransactionalToolNotifications();
        LocalToolRecord created = transactionalNotification
                ? catalog.createToolAndEnqueueNotification(record)
                : catalog.createTool(record);
        if (!transactionalNotification) publishTool(created);
        return GatewayResponse.json(201, toolJson(created, false).toString());
    }

    private GatewayResponse getTool(GatewayRequest request) throws Exception {
        LocalToolRecord value = catalog.getTool(request.pathParam("id")).orElse(null);
        if (value == null
                || !PermissionPolicy.can(
                        request.principal(), "tools.read", value.visibility(), value.teamId(), value.ownerId())) {
            return error(404, "Tool not found");
        }
        return GatewayResponse.json(200, toolJson(value, false).toString());
    }

    private GatewayResponse updateTool(GatewayRequest request) throws Exception {
        LocalToolRecord existing = catalog.getTool(request.pathParam("id")).orElse(null);
        if (existing == null) return error(404, "Tool not found");
        PermissionPolicy.requireForTarget(
                request.principal(), "tools.update", existing.visibility(), existing.teamId(), existing.ownerId());
        ObjectNode body = objectBody(request);
        checkVersion(body, existing.version());
        Scope scope = updateScope(
                request.principal(),
                body,
                existing.visibility(),
                existing.teamId(),
                existing.ownerId(),
                "tools.update");
        String name = body.has("name") ? requiredText(body, "name") : existing.name();
        Optional<LocalToolRecord> conflict = catalog.findToolByName(name);
        if (conflict.isPresent() && !conflict.get().id().equals(existing.id()))
            return error(409, "Tool name already exists: " + name);
        String url = body.has("url") ? requiredText(body, "url") : existing.url();
        JsonNode extensionMetadata = hasAny(body, "extensionMetadata", "extension_metadata")
                ? objectOrNull(first(body, "extensionMetadata", "extension_metadata"))
                : existing.extensionMetadata();
        mcpApps.validateToolExtensionMetadata(extensionMetadata);
        String baseUrl = body.has("base_url") ? nullableText(body, "base_url") : existing.baseUrl();
        String pathTemplate = body.has("path_template") ? nullableText(body, "path_template") : existing.pathTemplate();
        ObjectNode queryMapping = body.has("query_mapping")
                ? objectOrEmpty(body.get("query_mapping"))
                : objectOrEmpty(existing.queryMapping());
        ObjectNode headerMapping = body.has("header_mapping")
                ? objectOrEmpty(body.get("header_mapping"))
                : objectOrEmpty(existing.headerMapping());
        ObjectNode cookieMapping = body.has("cookie_mapping")
                ? objectOrEmpty(body.get("cookie_mapping"))
                : objectOrEmpty(existing.cookieMapping());
        String bodyMode = body.has("body_mode") ? nullableText(body, "body_mode") : existing.bodyMode();
        String bodyArgument = body.has("body_argument") ? nullableText(body, "body_argument") : existing.bodyArgument();
        String bodyContentType =
                body.has("body_content_type") ? nullableText(body, "body_content_type") : existing.bodyContentType();
        ArrayNode allowlist =
                body.has("allowlist") ? arrayOrEmpty(body.get("allowlist")) : arrayOrEmpty(existing.allowlist());
        ArrayNode pluginChainPre = body.has("plugin_chain_pre")
                ? arrayOrEmpty(body.get("plugin_chain_pre"))
                : arrayOrEmpty(existing.pluginChainPre());
        ArrayNode pluginChainPost = body.has("plugin_chain_post")
                ? arrayOrEmpty(body.get("plugin_chain_post"))
                : arrayOrEmpty(existing.pluginChainPost());
        Long timeout = hasAny(body, "timeout_ms", "timeout")
                ? nullableLong(first(body, "timeout_ms", "timeout"))
                : existing.timeoutMs();
        String jsonPathFilter = body.has("jsonpath_filter")
                ? JqFilterProgram.validateForStorage(nullableText(body, "jsonpath_filter"))
                : existing.jsonPathFilter();
        validatePassthrough(
                url,
                baseUrl,
                pathTemplate,
                queryMapping,
                headerMapping,
                cookieMapping,
                bodyMode,
                bodyArgument,
                bodyContentType,
                allowlist,
                pluginChainPre,
                pluginChainPost,
                timeout);
        LocalToolRecord update = new LocalToolRecord(
                existing.id(),
                name,
                hasAny(body, "displayName", "display_name")
                        ? firstText(body, "displayName", "display_name")
                        : existing.displayName(),
                url,
                hasAny(body, "request_type", "requestType")
                        ? normalizeMethod(firstText(body, "request_type", "requestType"))
                        : existing.requestType(),
                body.has("description") ? nullableText(body, "description") : existing.description(),
                toolHeadersForUpdate(body, existing.headers()),
                hasAny(body, "input_schema", "inputSchema")
                        ? objectOrDefault(first(body, "input_schema", "inputSchema"), defaultInputSchema())
                        : existing.inputSchema(),
                hasAny(body, "output_schema", "outputSchema")
                        ? copyOrNull(first(body, "output_schema", "outputSchema"))
                        : existing.outputSchema(),
                body.has("annotations") ? copyOrNull(body.get("annotations")) : existing.annotations(),
                extensionMetadata,
                jsonPathFilter,
                body.has("tags") ? arrayOrEmpty(body.get("tags")) : existing.tags(),
                body.has("auth_type") ? nullableText(body, "auth_type") : existing.authType(),
                hasAny(body, "auth_config", "auth_value")
                        ? objectOrNull(first(body, "auth_config", "auth_value"))
                        : existing.authConfig(),
                body.has("rate_limit") ? nullableInt(body, "rate_limit") : existing.rateLimit(),
                timeout,
                baseUrl,
                pathTemplate,
                queryMapping,
                headerMapping,
                cookieMapping,
                bodyMode,
                bodyArgument,
                bodyContentType,
                body.has("expose_passthrough")
                        ? bool(body, "expose_passthrough", existing.exposePassthrough())
                        : existing.exposePassthrough(),
                allowlist,
                pluginChainPre,
                pluginChainPost,
                body.has("enabled")
                        ? bool(body, "enabled", existing.enabled())
                        : bool(body, "is_active", existing.enabled()),
                scope.visibility(),
                scope.teamId(),
                scope.ownerId(),
                existing.createdAt(),
                System.currentTimeMillis(),
                existing.version());
        validateMcpToolRecord(update);
        boolean transactionalNotification = changes != null && catalog.supportsTransactionalToolNotifications();
        LocalToolRecord written = transactionalNotification
                ? catalog.updateToolAndEnqueueNotification(update, existing.version())
                : catalog.updateTool(update, existing.version());
        if (!transactionalNotification) publishToolUpdate(existing, written);
        return GatewayResponse.json(200, toolJson(written, false).toString());
    }

    private GatewayResponse deleteTool(GatewayRequest request) throws Exception {
        LocalToolRecord existing = catalog.getTool(request.pathParam("id")).orElse(null);
        if (existing == null) return error(404, "Tool not found");
        PermissionPolicy.requireForTarget(
                request.principal(), "tools.delete", existing.visibility(), existing.teamId(), existing.ownerId());
        if (associated(EntityKind.TOOL, existing.id())) return error(409, "Tool is associated with a Virtual Server");
        boolean transactionalNotification = changes != null && catalog.supportsTransactionalToolNotifications();
        boolean deleted = transactionalNotification
                ? catalog.deleteToolIfVersionAndEnqueueNotification(existing)
                : catalog.deleteToolIfVersion(existing.id(), existing.version());
        if (!deleted) {
            if (catalog.getTool(existing.id()).isPresent()) {
                throw new IllegalStateException("Tool was modified concurrently before delete: " + existing.id());
            }
            return error(404, "Tool not found");
        }
        if (!transactionalNotification) publishTool(existing);
        return GatewayResponse.empty(204);
    }

    private GatewayResponse previewOpenApi(GatewayRequest request) throws Exception {
        OpenApiRequest parsed = parseOpenApiRequest(request);
        OpenApiToolImportService.Result generated = openApi.generate(parsed.document(), parsed.options());
        ObjectNode response = JSON.createObjectNode();
        nullable(response, "openapi_version", generated.version());
        nullable(response, "title", generated.title());
        ArrayNode tools = response.putArray("tools");
        for (OpenApiToolImportService.ToolDefinition definition : generated.tools()) {
            tools.add(openApiDefinitionJson(definition));
        }
        ArrayNode warnings = response.putArray("warnings");
        generated.warnings().forEach(warnings::add);
        response.put("count", generated.tools().size());
        return GatewayResponse.json(200, response.toString());
    }

    private GatewayResponse generateSchemasFromOpenApi(GatewayRequest request) throws Exception {
        JsonNode parsedBody;
        try {
            parsedBody = openApi.parse(request.bodyUtf8(), request.header("content-type"));
        } catch (IllegalArgumentException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java:440", invalid);
            return compatibilitySchemaError(400, invalid.getMessage());
        }
        if (!(parsedBody instanceof ObjectNode body)) return compatibilitySchemaError(400, "JSON object body required");

        // Preserve Clever's richer inline-spec preview that originally occupied this route. ContextForge-compatible
        // requests are selected by url/request_type without an embedded OpenAPI document.
        if (body.has("openapi") || body.has("swagger") || hasAny(body, "spec", "document", "openapi_document")) {
            return previewOpenApi(request);
        }
        if (openApiSchemas == null) {
            return compatibilitySchemaError(501, "Remote OpenAPI schema generation is not configured");
        }
        String toolUrl = nullableText(body, "url");
        String requestType = text(body, "request_type", "GET");
        String openApiUrl = nullableText(body, "openapi_url");
        try {
            OpenApiSchemaCompatibilityService.Result result =
                    openApiSchemas.fetchAndExtract(toolUrl, requestType, openApiUrl);
            ObjectNode response = JSON.createObjectNode();
            response.put("message", "Schemas generated successfully from OpenAPI spec");
            response.put("success", true);
            if (result.inputSchema() == null) response.putNull("input_schema");
            else response.set("input_schema", result.inputSchema());
            if (result.outputSchema() == null) response.putNull("output_schema");
            else response.set("output_schema", result.outputSchema());
            response.put("spec_url", result.specUrl());
            return GatewayResponse.json(200, response.toString());
        } catch (OpenApiSchemaCompatibilityService.OperationNotFoundException missing) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java:470", missing);
            return compatibilitySchemaError(404, missing.getMessage());
        } catch (OpenApiSchemaCompatibilityService.SpecFetchException upstream) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java:474", upstream);
            return compatibilitySchemaError(502, upstream.getMessage());
        } catch (java.io.IOException upstream) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java:478", upstream);
            return compatibilitySchemaError(502, "Failed to fetch OpenAPI spec from the provided URL");
        } catch (InterruptedException interrupted) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java:482",
                    interrupted);
            Thread.currentThread().interrupt();
            return compatibilitySchemaError(502, "Failed to fetch OpenAPI spec from the provided URL");
        } catch (IllegalArgumentException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java:488", invalid);
            return compatibilitySchemaError(400, "Security validation failed: " + invalid.getMessage());
        } catch (Exception unexpected) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java:492", unexpected);
            return compatibilitySchemaError(500, "An unexpected error occurred while processing the OpenAPI spec");
        }
    }

    private static GatewayResponse compatibilitySchemaError(int status, String message) {
        ObjectNode body = JSON.createObjectNode();
        body.put("message", message == null ? "error" : message);
        body.put("success", false);
        return GatewayResponse.json(status, body.toString());
    }

    private GatewayResponse importOpenApi(GatewayRequest request) throws Exception {
        OpenApiRequest parsed;
        try {
            parsed = parseOpenApiRequest(request);
        } catch (OpenApiSchemaCompatibilityService.SpecFetchException upstream) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java:510", upstream);
            return error(502, upstream.getMessage());
        } catch (java.io.IOException upstream) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java:514", upstream);
            return error(502, "Failed to fetch OpenAPI spec from the provided URL");
        } catch (InterruptedException interrupted) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java:518",
                    interrupted);
            Thread.currentThread().interrupt();
            return error(502, "Failed to fetch OpenAPI spec from the provided URL");
        }
        OpenApiToolImportService.Result generated = openApi.generate(parsed.document(), parsed.options());
        ObjectNode controls = parsed.controls();
        String strategy = text(controls, "conflict_strategy", "fail").toLowerCase(java.util.Locale.ROOT);
        if (!java.util.Set.of("fail", "skip", "update").contains(strategy)) {
            throw new IllegalArgumentException("conflict_strategy must be fail, skip, or update");
        }
        boolean dryRun = bool(controls, "dry_run", false);
        boolean atomicRequested = bool(controls, "atomic", true);
        boolean enableOnUpdate = bool(controls, "enable_on_update", false);
        Scope createScope = importScope(request.principal(), controls);

        if ("fail".equals(strategy)) {
            for (OpenApiToolImportService.ToolDefinition definition : generated.tools()) {
                if (catalog.findToolByName(definition.name()).isPresent()) {
                    throw new IllegalStateException("OpenAPI Tool name conflict: " + definition.name());
                }
            }
        }

        // Preflight every deterministic authorization/scope/conflict decision before the first write. JDBC/storage
        // failures can still interrupt a provider without batch transactions, but permission errors no longer leave
        // a predictable half-import behind.
        java.util.ArrayList<OpenApiImportPlan> plans = new java.util.ArrayList<>();
        int skipped = 0, disabled = 0;
        ArrayNode results = JSON.createArrayNode();
        long now = System.currentTimeMillis();
        for (OpenApiToolImportService.ToolDefinition definition : generated.tools()) {
            LocalToolRecord existing = catalog.findToolByName(definition.name()).orElse(null);
            if (existing != null && "skip".equals(strategy)) {
                skipped++;
                results.add(importResult(existing.id(), definition.name(), "skipped", existing.enabled()));
                continue;
            }
            if (existing != null && !"update".equals(strategy)) {
                throw new IllegalStateException("OpenAPI Tool name conflict: " + definition.name());
            }

            JsonNode authConfig = mergeAuthConfig(existing, definition);
            boolean deprecated = definition.annotations() != null
                    && definition
                            .annotations()
                            .path("x-clever-openapi-deprecated")
                            .asBoolean(false);
            boolean authUsable = definition.enabled() || hasUsableAuth(definition.authType(), authConfig);
            boolean usable = !deprecated && authUsable;
            if (existing == null) {
                PermissionPolicy.requireForTarget(
                        request.principal(),
                        "tools.create",
                        createScope.visibility(),
                        createScope.teamId(),
                        createScope.ownerId());
                String id = UUID.randomUUID().toString();
                LocalToolRecord value =
                        importedTool(id, definition, authConfig, usable, createScope, now, now, 0L, null, controls);
                validateMcpToolRecord(value);
                if (!usable) disabled++;
                plans.add(new OpenApiImportPlan(true, value, -1, null));
            } else {
                PermissionPolicy.requireForTarget(
                        request.principal(),
                        "tools.update",
                        existing.visibility(),
                        existing.teamId(),
                        existing.ownerId());
                Scope updateScope = importScopeExplicit(controls)
                        ? importScope(request.principal(), controls)
                        : new Scope(existing.visibility(), existing.teamId(), existing.ownerId());
                // Re-import never silently re-enables an operator-disabled Tool. The explicit enable_on_update
                // switch exists for credential/bootstrap workflows, while unusable new auth always disables.
                boolean enabled = usable && (existing.enabled() || enableOnUpdate);
                LocalToolRecord value = importedTool(
                        existing.id(),
                        definition,
                        authConfig,
                        enabled,
                        updateScope,
                        existing.createdAt(),
                        now,
                        existing.version(),
                        existing,
                        controls);
                validateMcpToolRecord(value);
                if (!enabled) disabled++;
                plans.add(new OpenApiImportPlan(false, value, existing.version(), existing));
            }
        }

        boolean atomicApplied = dryRun || plans.size() <= 1;
        boolean batchNotificationsQueued = false;
        java.util.List<LocalToolRecord> committed = null;
        if (!dryRun && plans.size() > 1 && catalog instanceof LocalCatalogBatchStore batchStore) {
            java.util.ArrayList<LocalCatalogBatchStore.ToolWrite> writes = new java.util.ArrayList<>(plans.size());
            for (OpenApiImportPlan plan : plans) {
                writes.add(
                        plan.create()
                                ? LocalCatalogBatchStore.ToolWrite.create(plan.value())
                                : LocalCatalogBatchStore.ToolWrite.update(plan.value(), plan.expectedVersion()));
            }
            boolean transactionalBatch = changes != null && batchStore.supportsTransactionalBatchNotifications();
            committed = transactionalBatch
                    ? batchStore.writeToolsAtomicallyAndEnqueueNotifications(java.util.List.copyOf(writes))
                    : batchStore.writeToolsAtomically(java.util.List.copyOf(writes));
            batchNotificationsQueued = transactionalBatch;
            if (committed.size() != plans.size()) {
                throw new IllegalStateException("Atomic LocalCatalogStore returned an unexpected Tool count");
            }
            atomicApplied = true;
        } else if (!dryRun && plans.size() > 1 && atomicRequested) {
            return error(
                    501,
                    "The active LocalCatalogStore does not support atomic multi-Tool imports; "
                            + "set atomic=false to explicitly allow best-effort sequential writes");
        }

        int created = 0, updated = 0;
        for (int index = 0; index < plans.size(); index++) {
            OpenApiImportPlan plan = plans.get(index);
            LocalToolRecord value = plan.value();
            if (!dryRun) {
                boolean singleNotificationQueued = false;
                if (committed != null) {
                    value = committed.get(index);
                    singleNotificationQueued = batchNotificationsQueued;
                } else {
                    boolean transactionalSingle = changes != null && catalog.supportsTransactionalToolNotifications();
                    if (plan.create()) {
                        value = transactionalSingle
                                ? catalog.createToolAndEnqueueNotification(value)
                                : catalog.createTool(value);
                    } else {
                        value = transactionalSingle
                                ? catalog.updateToolAndEnqueueNotification(value, plan.expectedVersion())
                                : catalog.updateTool(value, plan.expectedVersion());
                    }
                    singleNotificationQueued = transactionalSingle;
                }
                if (!singleNotificationQueued) {
                    if (plan.create()) publishTool(value);
                    else publishToolUpdate(plan.previous(), value);
                }
            }
            if (plan.create()) {
                created++;
                results.add(
                        importResult(value.id(), value.name(), dryRun ? "would_create" : "created", value.enabled()));
            } else {
                updated++;
                results.add(
                        importResult(value.id(), value.name(), dryRun ? "would_update" : "updated", value.enabled()));
            }
        }

        ObjectNode response = JSON.createObjectNode();
        nullable(response, "openapi_version", generated.version());
        nullable(response, "title", generated.title());
        nullable(response, "source_url", parsed.sourceUrl());
        response.put("dry_run", dryRun);
        response.put("atomic", atomicApplied);
        response.put("created", created);
        response.put("updated", updated);
        response.put("skipped", skipped);
        response.put("disabled", disabled);
        response.set("tools", results);
        ArrayNode warnings = response.putArray("warnings");
        generated.warnings().forEach(warnings::add);
        if (!dryRun && plans.size() > 1 && !atomicApplied) {
            warnings.add(
                    "atomic=false: provider writes are best-effort and a storage failure can leave a partial import");
        }
        return GatewayResponse.json(dryRun ? 200 : 201, response.toString());
    }

    private LocalToolRecord importedTool(
            String id,
            OpenApiToolImportService.ToolDefinition definition,
            JsonNode authConfig,
            boolean enabled,
            Scope scope,
            long createdAt,
            long updatedAt,
            long version,
            LocalToolRecord existing,
            ObjectNode controls) {
        JsonNode headers = existing == null ? copyOrNull(definition.headers()) : copyOrNull(existing.headers());
        String jsonPath = existing == null ? null : existing.jsonPathFilter();
        Integer rateLimit = existing == null ? null : existing.rateLimit();
        Long timeout = definition.timeoutMs();
        if (existing != null && !controls.has("timeout_ms")) timeout = existing.timeoutMs();
        boolean exposePassthrough = definition.exposePassthrough();
        if (existing != null && !controls.has("expose_passthrough")) exposePassthrough = existing.exposePassthrough();
        JsonNode pluginPre = existing == null ? JSON.createArrayNode() : copyOrNull(existing.pluginChainPre());
        JsonNode pluginPost = existing == null ? JSON.createArrayNode() : copyOrNull(existing.pluginChainPost());
        return new LocalToolRecord(
                id,
                definition.name(),
                definition.displayName(),
                definition.url(),
                definition.requestType(),
                definition.description(),
                headers,
                copyOrNull(definition.inputSchema()),
                copyOrNull(definition.outputSchema()),
                copyOrNull(definition.annotations()),
                jsonPath,
                copyOrNull(definition.tags()),
                definition.authType(),
                copyOrNull(authConfig),
                rateLimit,
                timeout,
                definition.baseUrl(),
                definition.pathTemplate(),
                copyOrNull(definition.queryMapping()),
                copyOrNull(definition.headerMapping()),
                copyOrNull(definition.cookieMapping()),
                definition.bodyMode(),
                definition.bodyArgument(),
                definition.bodyContentType(),
                exposePassthrough,
                copyOrNull(definition.allowlist()),
                pluginPre,
                pluginPost,
                enabled,
                scope.visibility(),
                scope.teamId(),
                scope.ownerId(),
                createdAt,
                updatedAt,
                version);
    }

    private OpenApiRequest parseOpenApiRequest(GatewayRequest request) throws Exception {
        String contentType = request.header("content-type");
        JsonNode root = openApi.parse(request.bodyUtf8(), contentType);
        if (!(root instanceof ObjectNode object))
            throw new IllegalArgumentException("OpenAPI request must be an object");
        JsonNode document;
        ObjectNode controls;
        String sourceUrl = null;
        if (object.has("openapi") || object.has("swagger")) {
            document = object;
            controls = JSON.createObjectNode();
        } else {
            JsonNode supplied = first(object, "spec", "document", "openapi_document");
            String remoteUrl = firstText(object, "openapi_url", "spec_url", "source_url");
            if (supplied != null && !supplied.isNull() && remoteUrl != null && !remoteUrl.isBlank()) {
                throw new IllegalArgumentException(
                        "inline spec/document and openapi_url/spec_url/source_url are mutually exclusive");
            }
            if ((supplied == null || supplied.isNull()) && (remoteUrl == null || remoteUrl.isBlank())) {
                throw new IllegalArgumentException("spec/document or openapi_url is required");
            }
            if (supplied != null && !supplied.isNull()) {
                if (supplied.isTextual()) {
                    document = openApi.parse(supplied.asText(), nullableText(object, "document_content_type"));
                } else {
                    document = supplied.deepCopy();
                }
            } else {
                if (openApiSchemas == null) {
                    throw new IllegalStateException("Remote OpenAPI import is not configured");
                }
                OpenApiSchemaCompatibilityService.FetchedDocument fetched = openApiSchemas.fetchDocument(remoteUrl);
                document = fetched.document();
                sourceUrl = fetched.specUrl();
            }
            controls = object.has("options") ? objectOrRequired(object.get("options")) : JSON.createObjectNode();
            for (String field : java.util.List.of(
                    "conflict_strategy",
                    "dry_run",
                    "visibility",
                    "team_id",
                    "owner_id",
                    "owner_email",
                    "base_url",
                    "name_prefix",
                    "include_deprecated",
                    "auth_overrides",
                    "tags",
                    "timeout_ms",
                    "expose_passthrough",
                    "enable_on_update",
                    "max_tools",
                    "atomic",
                    "include_operations",
                    "include_operation_ids",
                    "exclude_operations",
                    "exclude_operation_ids",
                    "include_tags",
                    "exclude_tags",
                    "document_base_url")) {
                if (object.has(field) && !controls.has(field)) controls.set(field, object.get(field));
            }
        }
        JsonNode rawAuthOverrides = controls.get("auth_overrides");
        ObjectNode authOverrides = rawAuthOverrides == null || rawAuthOverrides.isNull()
                ? JSON.createObjectNode()
                : objectOrRequired(rawAuthOverrides);
        OpenApiToolImportService.Options options = new OpenApiToolImportService.Options(
                nullableText(controls, "base_url"),
                nullableText(controls, "name_prefix"),
                bool(controls, "include_deprecated", false),
                authOverrides,
                arrayOrEmpty(controls.get("tags")),
                nullableLong(controls.get("timeout_ms")),
                bool(controls, "expose_passthrough", true),
                intValue(controls, "max_tools", 2048),
                stringSet(first(controls, "include_operations", "include_operation_ids"), "include_operations"),
                stringSet(first(controls, "exclude_operations", "exclude_operation_ids"), "exclude_operations"),
                stringSet(controls.get("include_tags"), "include_tags"),
                stringSet(controls.get("exclude_tags"), "exclude_tags"),
                sourceUrl != null ? sourceUrl : nullableText(controls, "document_base_url"));
        return new OpenApiRequest(document, controls, options, sourceUrl);
    }

    private Scope importScope(Principal principal, ObjectNode controls) throws Exception {
        Visibility visibility = Visibility.parse(text(controls, "visibility", "private"));
        String teamId = nullableText(controls, "team_id");
        String ownerId = resolveOwner(controls, visibility == Visibility.PRIVATE ? principal.subject() : null);
        ServerRegistryService.validateScope(visibility, teamId, ownerId);
        return new Scope(visibility, teamId, ownerId);
    }

    private static boolean importScopeExplicit(ObjectNode controls) {
        return hasAny(controls, "visibility", "team_id", "owner_id", "owner_email");
    }

    static JsonNode mergeAuthConfig(LocalToolRecord existing, OpenApiToolImportService.ToolDefinition definition) {
        if (existing != null
                && "composite".equalsIgnoreCase(definition.authType())
                && "composite".equalsIgnoreCase(existing.authType())) {
            return mergeCompositeAuth(existing.authConfig(), definition.authConfig());
        }
        ObjectNode merged = JSON.createObjectNode();
        if (existing != null
                && definition.authType() != null
                && definition.authType().equalsIgnoreCase(existing.authType())
                && existing.authConfig() != null
                && existing.authConfig().isObject()) {
            merged.setAll((ObjectNode) existing.authConfig());
        }
        if (definition.authConfig() != null && definition.authConfig().isObject()) {
            merged.setAll((ObjectNode) definition.authConfig());
        }
        return merged;
    }

    private static JsonNode mergeCompositeAuth(JsonNode existingConfig, JsonNode definitionConfig) {
        if (definitionConfig == null || !definitionConfig.isObject()) return JSON.createObjectNode();
        ObjectNode result = ((ObjectNode) definitionConfig).deepCopy();
        JsonNode definitionSchemes = definitionConfig.get("schemes");
        if (definitionSchemes == null || !definitionSchemes.isArray()) return result;
        java.util.Map<String, JsonNode> existingByScheme = new java.util.LinkedHashMap<>();
        if (existingConfig != null
                && existingConfig.isObject()
                && existingConfig.path("schemes").isArray()) {
            for (JsonNode scheme : existingConfig.path("schemes")) {
                String name = firstNonBlank(scheme, "scheme");
                if (name != null && scheme.isObject()) existingByScheme.put(name, scheme);
            }
        }
        ArrayNode mergedSchemes = JSON.createArrayNode();
        for (JsonNode raw : definitionSchemes) {
            if (!raw.isObject()) {
                mergedSchemes.add(raw.deepCopy());
                continue;
            }
            ObjectNode definitionScheme = ((ObjectNode) raw).deepCopy();
            String name = firstNonBlank(definitionScheme, "scheme");
            String type = firstNonBlank(definitionScheme, "auth_type", "type");
            JsonNode existingScheme = name == null ? null : existingByScheme.get(name);
            if (existingScheme != null
                    && type != null
                    && type.equalsIgnoreCase(firstNonBlank(existingScheme, "auth_type", "type"))) {
                ObjectNode auth = JSON.createObjectNode();
                JsonNode oldAuth = existingScheme.get("auth_config");
                if (oldAuth != null && oldAuth.isObject()) auth.setAll((ObjectNode) oldAuth);
                JsonNode newAuth = definitionScheme.get("auth_config");
                if (newAuth != null && newAuth.isObject()) auth.setAll((ObjectNode) newAuth);
                definitionScheme.set("auth_config", auth);
            }
            mergedSchemes.add(definitionScheme);
        }
        result.set("schemes", mergedSchemes);
        return result;
    }

    static boolean hasUsableAuth(String rawType, JsonNode config) {
        String type = rawType == null ? "open" : rawType.toLowerCase(java.util.Locale.ROOT);
        if ("open".equals(type) || "none".equals(type)) return true;
        if (config == null || !config.isObject()) return false;
        return switch (type) {
            case "bearer" -> firstNonBlank(config, "token", "access_token", "value") != null;
            case "basic" ->
                firstNonBlank(config, "username", "user") != null && firstNonBlank(config, "password", "pass") != null;
            case "api_key", "apikey" ->
                firstNonBlank(config, "name", "header") != null
                        && firstNonBlank(config, "value", "key", "token") != null;
            case "oauth_client_credentials", "client_credentials" -> {
                String method = firstNonBlank(config, "token_endpoint_auth_method");
                if (method == null) method = "client_secret_basic";
                yield firstNonBlank(config, "token_url") != null
                        && firstNonBlank(config, "client_id") != null
                        && (!config.path("_clever_token_url_requires_trust").asBoolean(false)
                                || config.path("trust_token_url").asBoolean(false))
                        && ("none".equalsIgnoreCase(method) || firstNonBlank(config, "client_secret") != null);
            }
            case "composite" -> {
                JsonNode schemes = config.get("schemes");
                if (schemes == null || !schemes.isArray() || schemes.isEmpty() || schemes.size() > 8) yield false;
                boolean all = true;
                for (JsonNode scheme : schemes) {
                    if (!scheme.isObject()) {
                        all = false;
                        break;
                    }
                    String childType = firstNonBlank(scheme, "auth_type", "type");
                    JsonNode childConfig = scheme.get("auth_config");
                    if (childConfig == null) childConfig = scheme.get("config");
                    if (childType == null
                            || "composite".equalsIgnoreCase(childType)
                            || !hasUsableAuth(childType, childConfig)) {
                        all = false;
                        break;
                    }
                }
                yield all;
            }
            default -> false;
        };
    }

    private static String firstNonBlank(JsonNode object, String... names) {
        for (String name : names) {
            JsonNode value = object.get(name);
            if (value != null && value.isValueNode() && !value.asText().isBlank()) return value.asText();
        }
        return null;
    }

    private static ObjectNode importResult(String id, String name, String action, boolean enabled) {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", id);
        node.put("name", name);
        node.put("action", action);
        node.put("enabled", enabled);
        return node;
    }

    private static ObjectNode openApiDefinitionJson(OpenApiToolImportService.ToolDefinition value) {
        ObjectNode node = JSON.createObjectNode();
        node.put("name", value.name());
        nullable(node, "displayName", value.displayName());
        node.put("url", value.url());
        node.put("integration_type", "REST");
        node.put("request_type", value.requestType());
        nullable(node, "description", value.description());
        node.set("inputSchema", value.inputSchema());
        if (value.outputSchema() != null) node.set("outputSchema", value.outputSchema());
        node.set("annotations", value.annotations());
        node.set("tags", value.tags());
        nullable(node, "auth_type", value.authType());
        node.put("auth_configured", hasUsableAuth(value.authType(), value.authConfig()));
        nullable(node, "base_url", value.baseUrl());
        nullable(node, "path_template", value.pathTemplate());
        node.set("query_mapping", value.queryMapping());
        node.set("header_mapping", value.headerMapping());
        node.set("cookie_mapping", value.cookieMapping());
        nullable(node, "body_mode", value.bodyMode());
        nullable(node, "body_argument", value.bodyArgument());
        nullable(node, "body_content_type", value.bodyContentType());
        node.set("allowlist", value.allowlist());
        node.put("enabled", value.enabled());
        return node;
    }

    private GatewayResponse createResource(GatewayRequest request) throws Exception {
        ObjectNode body = objectBody(request);
        String uri = requiredText(body, "uri");
        if (catalog.findResourceByUri(uri).isPresent()) return error(409, "Resource URI already exists: " + uri);
        Scope scope = createScope(request.principal(), body, "resources.create");
        long now = System.currentTimeMillis();
        String mimeType = firstText(body, "mime_type", "mimeType");
        JsonNode extensionMetadata = objectOrNull(first(body, "extensionMetadata", "extension_metadata"));
        mcpApps.validateUiResource(uri, mimeType, extensionMetadata);
        LocalResourceRecord candidate = new LocalResourceRecord(
                UUID.randomUUID().toString(),
                uri,
                requiredText(body, "name"),
                nullableText(body, "description"),
                mimeType,
                nullableText(body, "content"),
                extensionMetadata,
                arrayOrEmpty(body.get("tags")),
                bool(body, "enabled", bool(body, "is_active", true)),
                scope.visibility(),
                scope.teamId(),
                scope.ownerId(),
                now,
                now,
                0L);
        validateMcpResourceRecord(candidate);
        boolean transactionalNotification = changes != null && catalog.supportsTransactionalResourceNotifications();
        LocalResourceRecord created = transactionalNotification
                ? catalog.createResourceAndEnqueueNotification(candidate)
                : catalog.createResource(candidate);
        if (!transactionalNotification) publishResource(created);
        return GatewayResponse.json(201, resourceJson(created, false).toString());
    }

    private GatewayResponse getResource(GatewayRequest request) throws Exception {
        LocalResourceRecord value = catalog.getResource(request.pathParam("id")).orElse(null);
        if (value == null
                || !PermissionPolicy.can(
                        request.principal(), "resources.read", value.visibility(), value.teamId(), value.ownerId())) {
            return error(404, "Resource not found");
        }
        return GatewayResponse.json(200, resourceJson(value, true).toString());
    }

    private GatewayResponse updateResource(GatewayRequest request) throws Exception {
        LocalResourceRecord existing =
                catalog.getResource(request.pathParam("id")).orElse(null);
        if (existing == null) return error(404, "Resource not found");
        PermissionPolicy.requireForTarget(
                request.principal(), "resources.update", existing.visibility(), existing.teamId(), existing.ownerId());
        ObjectNode body = objectBody(request);
        checkVersion(body, existing.version());
        Scope scope = updateScope(
                request.principal(),
                body,
                existing.visibility(),
                existing.teamId(),
                existing.ownerId(),
                "resources.update");
        String uri = body.has("uri") ? requiredText(body, "uri") : existing.uri();
        String mimeType =
                hasAny(body, "mime_type", "mimeType") ? firstText(body, "mime_type", "mimeType") : existing.mimeType();
        JsonNode extensionMetadata = hasAny(body, "extensionMetadata", "extension_metadata")
                ? objectOrNull(first(body, "extensionMetadata", "extension_metadata"))
                : existing.extensionMetadata();
        mcpApps.validateUiResource(uri, mimeType, extensionMetadata);
        Optional<LocalResourceRecord> conflict = catalog.findResourceByUri(uri);
        if (conflict.isPresent() && !conflict.get().id().equals(existing.id()))
            return error(409, "Resource URI already exists: " + uri);
        LocalResourceRecord update = new LocalResourceRecord(
                existing.id(),
                uri,
                body.has("name") ? requiredText(body, "name") : existing.name(),
                body.has("description") ? nullableText(body, "description") : existing.description(),
                mimeType,
                body.has("content") ? nullableText(body, "content") : existing.content(),
                extensionMetadata,
                body.has("tags") ? arrayOrEmpty(body.get("tags")) : existing.tags(),
                body.has("enabled")
                        ? bool(body, "enabled", existing.enabled())
                        : bool(body, "is_active", existing.enabled()),
                scope.visibility(),
                scope.teamId(),
                scope.ownerId(),
                existing.createdAt(),
                System.currentTimeMillis(),
                existing.version());
        validateMcpResourceRecord(update);
        boolean transactionalNotification = changes != null && catalog.supportsTransactionalResourceNotifications();
        LocalResourceRecord written = transactionalNotification
                ? catalog.updateResourceAndEnqueueNotification(update, existing.version())
                : catalog.updateResource(update, existing.version());
        if (!transactionalNotification) publishResourceUpdate(existing, written);
        return GatewayResponse.json(200, resourceJson(written, false).toString());
    }

    private GatewayResponse deleteResource(GatewayRequest request) throws Exception {
        LocalResourceRecord existing =
                catalog.getResource(request.pathParam("id")).orElse(null);
        if (existing == null) return error(404, "Resource not found");
        PermissionPolicy.requireForTarget(
                request.principal(), "resources.delete", existing.visibility(), existing.teamId(), existing.ownerId());
        if (associated(EntityKind.RESOURCE, existing.id()))
            return error(409, "Resource is associated with a Virtual Server");
        boolean transactionalNotification = changes != null && catalog.supportsTransactionalResourceNotifications();
        boolean deleted = transactionalNotification
                ? catalog.deleteResourceIfVersionAndEnqueueNotification(existing)
                : catalog.deleteResourceIfVersion(existing.id(), existing.version());
        if (!deleted) {
            if (catalog.getResource(existing.id()).isPresent()) {
                throw new IllegalStateException("Resource was modified concurrently before delete: " + existing.id());
            }
            return error(404, "Resource not found");
        }
        if (!transactionalNotification) publishResource(existing);
        return GatewayResponse.empty(204);
    }

    private GatewayResponse createPrompt(GatewayRequest request) throws Exception {
        ObjectNode body = objectBody(request);
        String name = requiredText(body, "name");
        if (catalog.findPromptByName(name).isPresent()) return error(409, "Prompt name already exists: " + name);
        Scope scope = createScope(request.principal(), body, "prompts.create");
        long now = System.currentTimeMillis();
        LocalPromptRecord candidate = new LocalPromptRecord(
                UUID.randomUUID().toString(),
                name,
                firstText(body, "display_name", "displayName"),
                nullableText(body, "description"),
                requiredText(body, "template"),
                arrayOrEmpty(body.get("arguments")),
                arrayOrEmpty(body.get("tags")),
                bool(body, "enabled", bool(body, "is_active", true)),
                scope.visibility(),
                scope.teamId(),
                scope.ownerId(),
                now,
                now,
                0L);
        validateMcpPromptRecord(candidate);
        boolean transactionalNotification = changes != null && catalog.supportsTransactionalPromptNotifications();
        LocalPromptRecord created = transactionalNotification
                ? catalog.createPromptAndEnqueueNotification(candidate)
                : catalog.createPrompt(candidate);
        if (!transactionalNotification) publishPrompt(created);
        return GatewayResponse.json(201, promptJson(created, false).toString());
    }

    private GatewayResponse getPrompt(GatewayRequest request) throws Exception {
        LocalPromptRecord value = catalog.getPrompt(request.pathParam("id")).orElse(null);
        if (value == null
                || !PermissionPolicy.can(
                        request.principal(), "prompts.read", value.visibility(), value.teamId(), value.ownerId())) {
            return error(404, "Prompt not found");
        }
        return GatewayResponse.json(200, promptJson(value, true).toString());
    }

    private GatewayResponse updatePrompt(GatewayRequest request) throws Exception {
        LocalPromptRecord existing = catalog.getPrompt(request.pathParam("id")).orElse(null);
        if (existing == null) return error(404, "Prompt not found");
        PermissionPolicy.requireForTarget(
                request.principal(), "prompts.update", existing.visibility(), existing.teamId(), existing.ownerId());
        ObjectNode body = objectBody(request);
        checkVersion(body, existing.version());
        Scope scope = updateScope(
                request.principal(),
                body,
                existing.visibility(),
                existing.teamId(),
                existing.ownerId(),
                "prompts.update");
        String name = body.has("name") ? requiredText(body, "name") : existing.name();
        Optional<LocalPromptRecord> conflict = catalog.findPromptByName(name);
        if (conflict.isPresent() && !conflict.get().id().equals(existing.id()))
            return error(409, "Prompt name already exists: " + name);
        LocalPromptRecord update = new LocalPromptRecord(
                existing.id(),
                name,
                hasAny(body, "display_name", "displayName")
                        ? firstText(body, "display_name", "displayName")
                        : existing.displayName(),
                body.has("description") ? nullableText(body, "description") : existing.description(),
                body.has("template") ? requiredText(body, "template") : existing.template(),
                body.has("arguments") ? arrayOrEmpty(body.get("arguments")) : existing.arguments(),
                body.has("tags") ? arrayOrEmpty(body.get("tags")) : existing.tags(),
                body.has("enabled")
                        ? bool(body, "enabled", existing.enabled())
                        : bool(body, "is_active", existing.enabled()),
                scope.visibility(),
                scope.teamId(),
                scope.ownerId(),
                existing.createdAt(),
                System.currentTimeMillis(),
                existing.version());
        validateMcpPromptRecord(update);
        boolean transactionalNotification = changes != null && catalog.supportsTransactionalPromptNotifications();
        LocalPromptRecord written = transactionalNotification
                ? catalog.updatePromptAndEnqueueNotification(update, existing.version())
                : catalog.updatePrompt(update, existing.version());
        if (!transactionalNotification) publishPromptUpdate(existing, written);
        return GatewayResponse.json(200, promptJson(written, false).toString());
    }

    private GatewayResponse deletePrompt(GatewayRequest request) throws Exception {
        LocalPromptRecord existing = catalog.getPrompt(request.pathParam("id")).orElse(null);
        if (existing == null) return error(404, "Prompt not found");
        PermissionPolicy.requireForTarget(
                request.principal(), "prompts.delete", existing.visibility(), existing.teamId(), existing.ownerId());
        if (associated(EntityKind.PROMPT, existing.id()))
            return error(409, "Prompt is associated with a Virtual Server");
        boolean transactionalNotification = changes != null && catalog.supportsTransactionalPromptNotifications();
        boolean deleted = transactionalNotification
                ? catalog.deletePromptIfVersionAndEnqueueNotification(existing)
                : catalog.deletePromptIfVersion(existing.id(), existing.version());
        if (!deleted) {
            if (catalog.getPrompt(existing.id()).isPresent()) {
                throw new IllegalStateException("Prompt was modified concurrently before delete: " + existing.id());
            }
            return error(404, "Prompt not found");
        }
        if (!transactionalNotification) publishPrompt(existing);
        return GatewayResponse.empty(204);
    }

    private boolean associated(EntityKind type, String id) throws Exception {
        if (servers == null) return false;
        for (ServerRecord server : servers.list()) {
            boolean found =
                    switch (type) {
                        case TOOL -> server.toolIds().contains(id);
                        case RESOURCE -> server.resourceIds().contains(id);
                        case PROMPT -> server.promptIds().contains(id);
                    };
            if (found) return true;
        }
        return false;
    }

    private Scope createScope(Principal principal, ObjectNode body, String permission) throws Exception {
        Visibility visibility = Visibility.parse(text(body, "visibility", "public"));
        String teamId = nullableText(body, "team_id");
        String ownerId = resolveOwner(body, visibility == Visibility.PRIVATE ? principal.subject() : null);
        ServerRegistryService.validateScope(visibility, teamId, ownerId);
        PermissionPolicy.requireForTarget(principal, permission, visibility, teamId, ownerId);
        return new Scope(visibility, teamId, ownerId);
    }

    private Scope updateScope(
            Principal principal,
            ObjectNode body,
            Visibility currentVisibility,
            String currentTeam,
            String currentOwner,
            String permission)
            throws Exception {
        Visibility visibility = body.has("visibility")
                ? Visibility.parse(body.path("visibility").asText())
                : currentVisibility;
        String teamId = body.has("team_id") ? nullableText(body, "team_id") : currentTeam;
        String ownerId = hasAny(body, "owner_id", "owner_email") ? resolveOwner(body, currentOwner) : currentOwner;
        if (visibility == Visibility.PRIVATE && ownerId == null) ownerId = principal.subject();
        ServerRegistryService.validateScope(visibility, teamId, ownerId);
        PermissionPolicy.requireForTarget(principal, permission, visibility, teamId, ownerId);
        return new Scope(visibility, teamId, ownerId);
    }

    private String resolveOwner(ObjectNode body, String fallback) throws Exception {
        if (body.has("owner_id")) return nullableText(body, "owner_id");
        if (body.has("owner_email")) {
            String login = nullableText(body, "owner_email");
            if (login == null) return null;
            return identities
                    .findUserByLogin(login)
                    .orElseThrow(() -> new IllegalArgumentException("Unknown owner_email"))
                    .id();
        }
        return fallback;
    }

    static void validateMcpToolRecord(LocalToolRecord value) {
        ObjectNode descriptor = JSON.createObjectNode();
        descriptor.put("name", value.name());
        if (value.description() != null) descriptor.put("description", value.description());
        descriptor.set(
                "inputSchema",
                value.inputSchema() == null
                        ? defaultInputSchema()
                        : value.inputSchema().deepCopy());
        if (value.outputSchema() != null)
            descriptor.set("outputSchema", value.outputSchema().deepCopy());
        if (value.annotations() != null)
            descriptor.set("annotations", value.annotations().deepCopy());
        try {
            McpResultSemantics.validateToolDescriptor(descriptor);
        } catch (McpServiceException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java:1296", invalid);
            throw new IllegalArgumentException("Invalid MCP Tool definition: " + invalid.getMessage(), invalid);
        }

        BoundedJsonSchemaValidator.Validation input = SCHEMA_VALIDATOR.validateSchema(descriptor.get("inputSchema"));
        if (!input.valid()) {
            throw new IllegalArgumentException("Invalid MCP Tool inputSchema: " + input.summary());
        }
        JsonNode outputSchema = descriptor.get("outputSchema");
        if (outputSchema != null) {
            BoundedJsonSchemaValidator.Validation output = SCHEMA_VALIDATOR.validateSchema(outputSchema);
            if (!output.valid()) {
                throw new IllegalArgumentException("Invalid MCP Tool outputSchema: " + output.summary());
            }
        }
    }

    private ObjectNode toolJson(LocalToolRecord value, boolean revealSecrets) throws Exception {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", value.id());
        node.put("name", value.name());
        node.put("integration_type", "REST");
        node.put("request_type", value.requestType());
        node.put("url", value.url());
        nullable(node, "displayName", value.displayName());
        nullable(node, "description", value.description());
        node.set("inputSchema", value.inputSchema());
        if (value.outputSchema() != null) node.set("outputSchema", value.outputSchema());
        if (value.annotations() != null) node.set("annotations", value.annotations());
        if (value.extensionMetadata() != null) node.set("extensionMetadata", value.extensionMetadata());
        nullable(node, "jsonpath_filter", value.jsonPathFilter());
        node.set("tags", value.tags() == null ? JSON.createArrayNode() : value.tags());
        nullable(node, "auth_type", value.authType());
        node.put(
                "auth_configured",
                value.authConfig() != null
                        && !value.authConfig().isNull()
                        && !value.authConfig().isEmpty());
        if (value.headers() != null && value.headers().isObject()) {
            ObjectNode headers = node.putObject("headers");
            value.headers()
                    .properties()
                    .iterator()
                    .forEachRemaining(entry -> headers.put(
                            entry.getKey(), revealSecrets ? entry.getValue().asText() : "********"));
        }
        if (value.rateLimit() != null) node.put("rate_limit", value.rateLimit());
        if (value.timeoutMs() != null) {
            node.put("timeout", value.timeoutMs());
            node.put("timeout_ms", value.timeoutMs());
        }
        nullable(node, "base_url", value.baseUrl());
        nullable(node, "path_template", value.pathTemplate());
        node.set("query_mapping", value.queryMapping() == null ? JSON.createObjectNode() : value.queryMapping());
        node.set("header_mapping", value.headerMapping() == null ? JSON.createObjectNode() : value.headerMapping());
        node.set("cookie_mapping", value.cookieMapping() == null ? JSON.createObjectNode() : value.cookieMapping());
        nullable(node, "body_mode", value.bodyMode());
        nullable(node, "body_argument", value.bodyArgument());
        nullable(node, "body_content_type", value.bodyContentType());
        node.put("expose_passthrough", value.exposePassthrough());
        node.set("allowlist", value.allowlist() == null ? JSON.createArrayNode() : value.allowlist());
        node.set("plugin_chain_pre", value.pluginChainPre() == null ? JSON.createArrayNode() : value.pluginChainPre());
        node.set(
                "plugin_chain_post",
                value.pluginChainPost() == null ? JSON.createArrayNode() : value.pluginChainPost());
        appendScope(
                node,
                value.enabled(),
                value.visibility(),
                value.teamId(),
                value.ownerId(),
                value.createdAt(),
                value.updatedAt(),
                value.version());
        return node;
    }

    static void validateMcpResourceRecord(LocalResourceRecord value) {
        ObjectNode descriptor = JSON.createObjectNode();
        descriptor.put("uri", value.uri());
        descriptor.put("name", value.name() == null ? value.uri() : value.name());
        if (value.description() != null) descriptor.put("description", value.description());
        if (value.mimeType() != null) descriptor.put("mimeType", value.mimeType());
        try {
            McpResultSemantics.validateResourceDescriptor(descriptor);
        } catch (McpServiceException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java:1383", invalid);
            throw new IllegalArgumentException("Invalid MCP Resource definition: " + invalid.getMessage(), invalid);
        }
    }

    static void validateMcpPromptRecord(LocalPromptRecord value) {
        ObjectNode descriptor = JSON.createObjectNode();
        descriptor.put("name", value.name());
        if (value.description() != null) descriptor.put("description", value.description());
        if (value.arguments() != null)
            descriptor.set("arguments", value.arguments().deepCopy());
        try {
            McpResultSemantics.validatePromptDescriptor(descriptor);
        } catch (McpServiceException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java:1398", invalid);
            throw new IllegalArgumentException("Invalid MCP Prompt definition: " + invalid.getMessage(), invalid);
        }
    }

    private ObjectNode resourceJson(LocalResourceRecord value, boolean revealContent) throws Exception {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", value.id());
        node.put("uri", value.uri());
        nullable(node, "name", value.name());
        nullable(node, "description", value.description());
        nullable(node, "mimeType", value.mimeType());
        if (value.extensionMetadata() != null) node.set("extensionMetadata", value.extensionMetadata());
        if (revealContent) nullable(node, "content", value.content());
        node.set("tags", value.tags() == null ? JSON.createArrayNode() : value.tags());
        appendScope(
                node,
                value.enabled(),
                value.visibility(),
                value.teamId(),
                value.ownerId(),
                value.createdAt(),
                value.updatedAt(),
                value.version());
        return node;
    }

    private ObjectNode promptJson(LocalPromptRecord value, boolean revealTemplate) throws Exception {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", value.id());
        node.put("name", value.name());
        nullable(node, "display_name", value.displayName());
        nullable(node, "description", value.description());
        if (revealTemplate) node.put("template", value.template());
        node.set("arguments", value.arguments() == null ? JSON.createArrayNode() : value.arguments());
        node.set("tags", value.tags() == null ? JSON.createArrayNode() : value.tags());
        appendScope(
                node,
                value.enabled(),
                value.visibility(),
                value.teamId(),
                value.ownerId(),
                value.createdAt(),
                value.updatedAt(),
                value.version());
        return node;
    }

    private void appendScope(
            ObjectNode node,
            boolean enabled,
            Visibility visibility,
            String teamId,
            String ownerId,
            long createdAt,
            long updatedAt,
            long version)
            throws Exception {
        node.put("enabled", enabled);
        node.put("visibility", visibility.wireValue());
        nullable(node, "team_id", teamId);
        nullable(node, "owner_id", ownerId);
        if (ownerId != null) {
            Optional<UserRecord> owner = identities.findUserById(ownerId);
            nullable(node, "owner_email", owner.map(UserRecord::email).orElse(null));
        } else node.putNull("owner_email");
        node.put("created_at", createdAt);
        node.put("updated_at", updatedAt);
        node.put("version", version);
    }

    private void publishToolUpdate(LocalToolRecord before, LocalToolRecord after) {
        if (scopeChanged(
                before.visibility(),
                before.teamId(),
                before.ownerId(),
                after.visibility(),
                after.teamId(),
                after.ownerId())) publishTool(before);
        publishTool(after);
    }

    private void publishResourceUpdate(LocalResourceRecord before, LocalResourceRecord after) {
        if (scopeChanged(
                before.visibility(),
                before.teamId(),
                before.ownerId(),
                after.visibility(),
                after.teamId(),
                after.ownerId())) publishResource(before);
        publishResource(after);
    }

    private void publishPromptUpdate(LocalPromptRecord before, LocalPromptRecord after) {
        if (scopeChanged(
                before.visibility(),
                before.teamId(),
                before.ownerId(),
                after.visibility(),
                after.teamId(),
                after.ownerId())) publishPrompt(before);
        publishPrompt(after);
    }

    private static boolean scopeChanged(
            Visibility beforeVisibility,
            String beforeTeamId,
            String beforeOwnerId,
            Visibility afterVisibility,
            String afterTeamId,
            String afterOwnerId) {
        return beforeVisibility != afterVisibility
                || !java.util.Objects.equals(beforeTeamId, afterTeamId)
                || !java.util.Objects.equals(beforeOwnerId, afterOwnerId);
    }

    private void publishTool(LocalToolRecord value) {
        if (changes != null)
            try {
                changes.localToolChanged(value);
            } catch (Exception ignored) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java:1520",
                        ignored);
            }
    }

    private void publishResource(LocalResourceRecord value) {
        if (changes != null)
            try {
                changes.localResourceChanged(value);
            } catch (Exception ignored) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java:1531",
                        ignored);
            }
    }

    private void publishPrompt(LocalPromptRecord value) {
        if (changes != null)
            try {
                changes.localPromptChanged(value);
            } catch (Exception ignored) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java:1542",
                        ignored);
            }
    }

    private static ObjectNode objectBody(GatewayRequest request) throws Exception {
        JsonNode body = JSON.readTree(request.body());
        if (!(body instanceof ObjectNode object)) throw new IllegalArgumentException("JSON object body required");
        return object;
    }

    private static ObjectNode defaultInputSchema() {
        return JSON.createObjectNode().put("type", "object").set("properties", JSON.createObjectNode());
    }

    private static ObjectNode objectOrEmpty(JsonNode value) {
        return value != null && value.isObject() ? ((ObjectNode) value).deepCopy() : JSON.createObjectNode();
    }

    private static JsonNode toolHeadersForUpdate(ObjectNode body, JsonNode existing) {
        boolean patchRequested = body.has("headers_patch") || body.has("headers_remove");
        if (!patchRequested) return body.has("headers") ? objectOrEmpty(body.get("headers")) : copyOrNull(existing);
        if (body.has("headers"))
            throw new IllegalArgumentException("headers cannot be combined with headers_patch or headers_remove");

        ObjectNode merged = objectOrEmpty(existing);
        JsonNode removals = body.get("headers_remove");
        if (removals != null) {
            if (!removals.isArray()) throw new IllegalArgumentException("headers_remove must be an array");
            for (JsonNode item : removals) {
                if (!item.isTextual() || !validHttpFieldName(item.asText()))
                    throw new IllegalArgumentException("headers_remove entries must be HTTP field names");
                removeHeaderCaseInsensitive(merged, item.asText());
            }
        }

        JsonNode patch = body.get("headers_patch");
        if (patch != null) {
            if (!patch.isObject()) throw new IllegalArgumentException("headers_patch must be an object");
            if (patch.size() > 128) throw new IllegalArgumentException("headers_patch may contain at most 128 entries");
            patch.properties().iterator().forEachRemaining(entry -> {
                String name = entry.getKey();
                JsonNode value = entry.getValue();
                if (!validHttpFieldName(name)
                        || !value.isTextual()
                        || value.asText().contains("\r")
                        || value.asText().contains("\n"))
                    throw new IllegalArgumentException("headers_patch must contain valid HTTP names and string values");
                removeHeaderCaseInsensitive(merged, name);
                merged.put(name, value.asText());
            });
        }
        if (merged.size() > 128) throw new IllegalArgumentException("headers may contain at most 128 entries");
        return merged.isEmpty() ? null : merged;
    }

    private static void removeHeaderCaseInsensitive(ObjectNode headers, String name) {
        java.util.ArrayList<String> matches = new java.util.ArrayList<>();
        headers.properties().iterator().forEachRemaining(entry -> {
            if (entry.getKey().equalsIgnoreCase(name)) matches.add(entry.getKey());
        });
        matches.forEach(headers::remove);
    }

    private static boolean validHttpFieldName(String name) {
        return name != null && name.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+");
    }

    private static ObjectNode objectOrDefault(JsonNode value, ObjectNode fallback) {
        return value == null || value.isNull() ? fallback : objectOrRequired(value);
    }

    private static ObjectNode objectOrRequired(JsonNode value) {
        if (!value.isObject()) throw new IllegalArgumentException("Expected JSON object");
        return ((ObjectNode) value).deepCopy();
    }

    private static ObjectNode objectOrNull(JsonNode value) {
        if (value == null || value.isNull()) return null;
        return objectOrRequired(value);
    }

    private static ArrayNode arrayOrEmpty(JsonNode value) {
        if (value == null || value.isNull()) return JSON.createArrayNode();
        if (!value.isArray()) throw new IllegalArgumentException("Expected JSON array");
        return ((ArrayNode) value).deepCopy();
    }

    private static java.util.Set<String> stringSet(JsonNode value, String field) {
        if (value == null || value.isNull()) return java.util.Set.of();
        if (!value.isArray()) throw new IllegalArgumentException(field + " must be an array");
        java.util.LinkedHashSet<String> result = new java.util.LinkedHashSet<>();
        for (JsonNode item : value) {
            if (!item.isTextual() || item.asText().isBlank()) {
                throw new IllegalArgumentException(field + " must contain only non-empty strings");
            }
            result.add(item.asText().trim());
        }
        return java.util.Collections.unmodifiableSet(result);
    }

    private static JsonNode copyOrNull(JsonNode value) {
        return value == null || value.isNull() ? null : value.deepCopy();
    }

    private static JsonNode first(ObjectNode body, String... names) {
        for (String name : names) if (body.has(name)) return body.get(name);
        return null;
    }

    private static boolean hasAny(ObjectNode body, String... names) {
        for (String name : names) if (body.has(name)) return true;
        return false;
    }

    private static String firstText(ObjectNode body, String... names) {
        JsonNode v = first(body, names);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static String firstTextOr(ObjectNode body, String fallback, String... names) {
        String v = firstText(body, names);
        return v == null || v.isBlank() ? fallback : v;
    }

    private static String requiredText(ObjectNode body, String field) {
        String v = nullableText(body, field);
        if (v == null || v.isBlank()) throw new IllegalArgumentException(field + " is required");
        return v;
    }

    private static String nullableText(ObjectNode body, String field) {
        JsonNode v = body.get(field);
        return v == null || v.isNull() ? null : (v.asText().isBlank() ? null : v.asText());
    }

    private static String text(ObjectNode body, String field, String fallback) {
        String v = nullableText(body, field);
        return v == null ? fallback : v;
    }

    private static boolean bool(ObjectNode body, String field, boolean fallback) {
        JsonNode v = body.get(field);
        if (v == null || v.isNull()) return fallback;
        if (!v.isBoolean()) throw new IllegalArgumentException(field + " must be boolean");
        return v.asBoolean();
    }

    private static Integer nullableInt(ObjectNode body, String field) {
        JsonNode v = body.get(field);
        if (v == null || v.isNull()) return null;
        if (!v.canConvertToInt()) throw new IllegalArgumentException(field + " must be integer");
        return v.asInt();
    }

    private static int intValue(ObjectNode body, String field, int fallback) {
        JsonNode v = body.get(field);
        if (v == null || v.isNull()) return fallback;
        if (!v.canConvertToInt()) throw new IllegalArgumentException(field + " must be integer");
        return v.asInt();
    }

    private static Long nullableLong(JsonNode value) {
        if (value == null || value.isNull()) return null;
        if (!value.canConvertToLong()) throw new IllegalArgumentException("timeout must be integer");
        return value.asLong();
    }

    private static String normalizeMethod(String value) {
        String v = value.toUpperCase(java.util.Locale.ROOT);
        if (!java.util.Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")
                .contains(v))
            throw new IllegalArgumentException("request_type must be GET, POST, PUT, PATCH, DELETE, HEAD or OPTIONS");
        return v;
    }

    private static void validatePassthrough(
            String url,
            String baseUrl,
            String pathTemplate,
            ObjectNode queryMapping,
            ObjectNode headerMapping,
            ObjectNode cookieMapping,
            String bodyMode,
            String bodyArgument,
            String bodyContentType,
            ArrayNode allowlist,
            ArrayNode pluginChainPre,
            ArrayNode pluginChainPost,
            Long timeoutMs) {
        validateHttpUrl("url", url);
        if (baseUrl != null) validateHttpUrl("base_url", baseUrl);
        if (pathTemplate != null && !pathTemplate.startsWith("/"))
            throw new IllegalArgumentException("path_template must start with '/'");
        validateParameterMapping(
                "query_mapping",
                queryMapping,
                java.util.Set.of("form", "spaceDelimited", "pipeDelimited", "deepObject"));
        validateParameterMapping("header_mapping", headerMapping, java.util.Set.of("simple"));
        validateParameterMapping("cookie_mapping", cookieMapping, java.util.Set.of("form"));
        if (bodyMode != null
                && !java.util.Set.of(
                                "none",
                                "json",
                                "form",
                                "form_urlencoded",
                                "application/x-www-form-urlencoded",
                                "multipart",
                                "multipart_form",
                                "multipart/form-data",
                                "raw",
                                "text")
                        .contains(bodyMode.toLowerCase(java.util.Locale.ROOT))) {
            throw new IllegalArgumentException("unsupported body_mode: " + bodyMode);
        }
        if (bodyArgument != null && bodyArgument.isBlank())
            throw new IllegalArgumentException("body_argument must not be blank");
        if (bodyContentType != null && (bodyContentType.indexOf('\r') >= 0 || bodyContentType.indexOf('\n') >= 0)) {
            throw new IllegalArgumentException("body_content_type contains invalid characters");
        }
        validateStringArray("allowlist", allowlist);
        validateStringArray("plugin_chain_pre", pluginChainPre);
        validateStringArray("plugin_chain_post", pluginChainPost);
        if (!pluginChainPre.isEmpty())
            throw new IllegalArgumentException(
                    "plugin_chain_pre is not supported by Clever yet; configuration is rejected rather than silently bypassing policy");
        if (!pluginChainPost.isEmpty())
            throw new IllegalArgumentException(
                    "plugin_chain_post is not supported by Clever yet; configuration is rejected rather than silently bypassing policy");
        if (timeoutMs != null && timeoutMs <= 0) throw new IllegalArgumentException("timeout_ms must be positive");
    }

    private static void validateHttpUrl(String field, String value) {
        try {
            java.net.URI uri = java.net.URI.create(value);
            if (uri.getHost() == null
                    || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) {
                throw new IllegalArgumentException(field + " must be an absolute http/https URL");
            }
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java:1783", e);
            if (e.getMessage() != null && e.getMessage().startsWith(field + " must")) throw e;
            throw new IllegalArgumentException(field + " must be an absolute http/https URL");
        }
    }

    private static void validateParameterMapping(String field, JsonNode mapping, java.util.Set<String> allowedStyles) {
        if (mapping == null || mapping.isNull()) return;
        if (!mapping.isObject()) throw new IllegalArgumentException(field + " must be an object");
        mapping.properties().iterator().forEachRemaining(entry -> {
            JsonNode value = entry.getValue();
            if (value.isTextual() && !value.textValue().isBlank()) return;
            if (!value.isObject())
                throw new IllegalArgumentException(field + " values must be non-empty strings or mapping objects");
            JsonNode name = value.get("name");
            if (name == null || !name.isTextual() || name.textValue().isBlank()) {
                throw new IllegalArgumentException(field + " mapping object requires non-empty name");
            }
            if (name.textValue().indexOf('\r') >= 0 || name.textValue().indexOf('\n') >= 0) {
                throw new IllegalArgumentException(field + " mapping name contains invalid characters");
            }
            JsonNode style = value.get("style");
            if (style != null && (!style.isTextual() || !allowedStyles.contains(style.asText()))) {
                throw new IllegalArgumentException(field + " has unsupported style: " + style);
            }
            JsonNode explode = value.get("explode");
            if (explode != null && !explode.isBoolean())
                throw new IllegalArgumentException(field + " explode must be boolean");
            JsonNode allowReserved =
                    value.has("allow_reserved") ? value.get("allow_reserved") : value.get("allowReserved");
            if (allowReserved != null && !allowReserved.isBoolean()) {
                throw new IllegalArgumentException(field + " allow_reserved must be boolean");
            }
        });
    }

    private static void validateStringArray(String field, ArrayNode values) {
        for (JsonNode value : values)
            if (!value.isTextual() || value.textValue().isBlank()) {
                throw new IllegalArgumentException(field + " must contain only non-empty strings");
            }
    }

    private static void checkVersion(ObjectNode body, long current) {
        if (body.has("version") && body.path("version").asLong(-1) != current)
            throw new IllegalStateException("Entity version does not match current version " + current);
    }

    private static void nullable(ObjectNode node, String field, String value) {
        if (value == null) node.putNull(field);
        else node.put(field, value);
    }

    private static GatewayResponse error(int status, String message) {
        return GatewayResponse.json(
                status,
                JSON.createObjectNode()
                        .put("detail", message == null ? "error" : message)
                        .toString());
    }

    private static GatewayResponse unauthorized(String message) {
        ObjectNode body = JSON.createObjectNode().put("detail", message == null ? "Unauthorized" : message);
        return new GatewayResponse(
                401,
                Map.of(
                        "content-type",
                        "application/json; charset=utf-8",
                        "www-authenticate",
                        "Bearer realm=\"clever-management\""),
                body.toString().getBytes(StandardCharsets.UTF_8));
    }

    private enum EntityKind {
        TOOL,
        RESOURCE,
        PROMPT
    }

    private record Scope(Visibility visibility, String teamId, String ownerId) {}

    private record OpenApiRequest(
            JsonNode document, ObjectNode controls, OpenApiToolImportService.Options options, String sourceUrl) {}

    private record OpenApiImportPlan(
            boolean create, LocalToolRecord value, long expectedVersion, LocalToolRecord previous) {}
}

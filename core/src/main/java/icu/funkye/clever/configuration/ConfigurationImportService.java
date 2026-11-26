package icu.funkye.clever.configuration;

import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.a2a.A2AAgentStore;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.grpc.GrpcReflectionService;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.grpc.GrpcServiceStore;
import icu.funkye.clever.grpc.GrpcTarget;
import icu.funkye.clever.localcatalog.LocalCatalogStore;
import icu.funkye.clever.localcatalog.LocalPromptRecord;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.localcatalog.LocalToolRecord;
import icu.funkye.clever.registry.GatewayMode;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.GatewayRegistryService;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.roots.RootService;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerRegistryService;
import icu.funkye.clever.servers.ServerStore;
import icu.funkye.clever.subscriptions.RegistryChangePublisher;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Validation/planning phase for ContextForge-compatible configuration imports. */
public final class ConfigurationImportService {
    public enum ConflictStrategy {
        SKIP,
        UPDATE,
        RENAME,
        FAIL;

        public static ConflictStrategy parse(String value) {
            try {
                return valueOf((value == null ? "update" : value).trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:58", e);
                throw new IllegalArgumentException("conflict_strategy must be skip, update, rename, or fail");
            }
        }
    }

    public record ImportPlan(
            String importId,
            int total,
            int processed,
            int wouldCreate,
            int wouldUpdate,
            int wouldSkip,
            int conflicts,
            List<String> errors,
            List<String> warnings) {
        public boolean valid() {
            return errors.isEmpty();
        }

        public ObjectNode toJson() {
            ObjectNode root = JSON.createObjectNode();
            root.put("import_id", importId);
            root.put("status", valid() ? "validated" : "failed");
            root.put("dry_run", true);
            ObjectNode progress = root.putObject("progress");
            progress.put("total", total);
            progress.put("processed", processed);
            progress.put("created", 0);
            progress.put("updated", 0);
            progress.put("skipped", 0);
            progress.put("failed", errors.size());
            progress.put("would_create", wouldCreate);
            progress.put("would_update", wouldUpdate);
            progress.put("would_skip", wouldSkip);
            progress.put("conflicts", conflicts);
            ArrayNode errorArray = root.putArray("errors");
            errors.forEach(errorArray::add);
            ArrayNode warningArray = root.putArray("warnings");
            warnings.forEach(warningArray::add);
            root.put("validated_at", Instant.now().toString());
            return root;
        }
    }

    public record ApplyResult(
            String importId,
            String status,
            int total,
            int processed,
            int created,
            int updated,
            int skipped,
            int failed,
            List<String> errors,
            List<String> warnings) {
        public ObjectNode toJson() {
            ObjectNode root = JSON.createObjectNode();
            root.put("import_id", importId);
            root.put("status", status);
            root.put("dry_run", false);
            ObjectNode progress = root.putObject("progress");
            progress.put("total", total);
            progress.put("processed", processed);
            progress.put("created", created);
            progress.put("updated", updated);
            progress.put("skipped", skipped);
            progress.put("failed", failed);
            ArrayNode errorArray = root.putArray("errors");
            errors.forEach(errorArray::add);
            ArrayNode warningArray = root.putArray("warnings");
            warnings.forEach(warningArray::add);
            root.put("completed_at", Instant.now().toString());
            return root;
        }
    }

    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final Set<String> KNOWN_TYPES = ConfigurationExportService.ENTITY_TYPES;
    private static final Set<String> SELECTABLE_TYPES;

    static {
        LinkedHashSet<String> types = new LinkedHashSet<>(KNOWN_TYPES);
        types.add("a2a_agents");
        types.add("grpc_services");
        SELECTABLE_TYPES = Set.copyOf(types);
    }

    private final RegistryStore registry;
    private final ServerStore servers;
    private final IdentityStore identities;
    private final RootService roots;
    private final Optional<String> localExportSecret;
    private final GatewayRegistryService gatewayRegistry;
    private final ServerRegistryService serverRegistry;
    private final RegistryChangePublisher changes;
    private final ImportStatusStore statuses;
    private final LocalCatalogStore localCatalog;
    private final A2AAgentStore a2aAgents;
    private final GrpcServiceStore grpcServices;
    private final UpstreamTargetPolicy grpcTargetPolicy;
    private final GrpcReflectionService grpcReflection;

    public ConfigurationImportService(
            RegistryStore registry,
            ServerStore servers,
            IdentityStore identities,
            RootService roots,
            Optional<String> localExportSecret) {
        this(registry, servers, identities, roots, localExportSecret, null, null, null, null);
    }

    public ConfigurationImportService(
            RegistryStore registry,
            ServerStore servers,
            IdentityStore identities,
            RootService roots,
            Optional<String> localExportSecret,
            GatewayRegistryService gatewayRegistry,
            ServerRegistryService serverRegistry) {
        this(registry, servers, identities, roots, localExportSecret, gatewayRegistry, serverRegistry, null, null);
    }

    public ConfigurationImportService(
            RegistryStore registry,
            ServerStore servers,
            IdentityStore identities,
            RootService roots,
            Optional<String> localExportSecret,
            GatewayRegistryService gatewayRegistry,
            ServerRegistryService serverRegistry,
            RegistryChangePublisher changes) {
        this(registry, servers, identities, roots, localExportSecret, gatewayRegistry, serverRegistry, changes, null);
    }

    public ConfigurationImportService(
            RegistryStore registry,
            ServerStore servers,
            IdentityStore identities,
            RootService roots,
            Optional<String> localExportSecret,
            GatewayRegistryService gatewayRegistry,
            ServerRegistryService serverRegistry,
            RegistryChangePublisher changes,
            ImportStatusStore statuses) {
        this(
                registry,
                servers,
                identities,
                roots,
                localExportSecret,
                gatewayRegistry,
                serverRegistry,
                changes,
                statuses,
                null);
    }

    public ConfigurationImportService(
            RegistryStore registry,
            ServerStore servers,
            IdentityStore identities,
            RootService roots,
            Optional<String> localExportSecret,
            GatewayRegistryService gatewayRegistry,
            ServerRegistryService serverRegistry,
            RegistryChangePublisher changes,
            ImportStatusStore statuses,
            LocalCatalogStore localCatalog) {
        this(
                registry,
                servers,
                identities,
                roots,
                localExportSecret,
                gatewayRegistry,
                serverRegistry,
                changes,
                statuses,
                localCatalog,
                null);
    }

    public ConfigurationImportService(
            RegistryStore registry,
            ServerStore servers,
            IdentityStore identities,
            RootService roots,
            Optional<String> localExportSecret,
            GatewayRegistryService gatewayRegistry,
            ServerRegistryService serverRegistry,
            RegistryChangePublisher changes,
            ImportStatusStore statuses,
            LocalCatalogStore localCatalog,
            A2AAgentStore a2aAgents) {
        this(
                registry,
                servers,
                identities,
                roots,
                localExportSecret,
                gatewayRegistry,
                serverRegistry,
                changes,
                statuses,
                localCatalog,
                a2aAgents,
                null,
                null,
                null);
    }

    public ConfigurationImportService(
            RegistryStore registry,
            ServerStore servers,
            IdentityStore identities,
            RootService roots,
            Optional<String> localExportSecret,
            GatewayRegistryService gatewayRegistry,
            ServerRegistryService serverRegistry,
            RegistryChangePublisher changes,
            ImportStatusStore statuses,
            LocalCatalogStore localCatalog,
            A2AAgentStore a2aAgents,
            GrpcServiceStore grpcServices,
            UpstreamTargetPolicy grpcTargetPolicy,
            GrpcReflectionService grpcReflection) {
        this.registry = registry;
        this.servers = servers;
        this.identities = identities;
        this.roots = roots;
        this.localExportSecret = localExportSecret == null ? Optional.empty() : localExportSecret;
        this.gatewayRegistry = gatewayRegistry;
        this.serverRegistry = serverRegistry;
        this.changes = changes;
        this.statuses = statuses;
        this.localCatalog = localCatalog;
        this.a2aAgents = a2aAgents;
        this.grpcServices = grpcServices;
        this.grpcTargetPolicy = grpcTargetPolicy;
        this.grpcReflection = grpcReflection;
    }

    public ImportPlan dryRun(Principal principal, ObjectNode importData, ConflictStrategy strategy, String rekeySecret)
            throws Exception {
        return dryRun(principal, importData, strategy, rekeySecret, null);
    }

    public ImportPlan dryRun(
            Principal principal,
            ObjectNode importData,
            ConflictStrategy strategy,
            String rekeySecret,
            Map<String, Set<String>> selectedEntities)
            throws Exception {
        Map<String, Set<String>> selection = normalizeSelection(selectedEntities);
        ImportPlan plan = plan(principal, importData, strategy, rekeySecret, selection);
        persistPlan(principal, strategy, plan);
        return plan;
    }

    private ImportPlan plan(
            Principal principal,
            ObjectNode importData,
            ConflictStrategy strategy,
            String rekeySecret,
            Map<String, Set<String>> selectedEntities)
            throws Exception {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        validateEnvelope(importData, errors);
        validateAllEntities(importData, errors);
        validateCleverExtensions(importData, errors);
        if (principal.subject() == null || principal.subject().isBlank()) {
            errors.add("Authenticated import identity has no stable subject");
        }
        if (rekeySecret != null && !rekeySecret.isEmpty()) {
            warnings.add(
                    "rekey_secret is accepted for ContextForge API compatibility; Clever persists imported secrets with CLEVER_ENCRYPTION_KEY");
        }
        JsonNode entityNode = importData.get("entities");
        ObjectNode entities = entityNode instanceof ObjectNode object ? object : JSON.createObjectNode();
        int total = 0, processed = 0, creates = 0, updates = 0, skips = 0, conflicts = 0;
        Set<String> incomingGatewayNames = names(selectedArray(entities, "gateways", selectedEntities, errors));
        Set<String> incomingLocalToolNames = names(selectedArray(entities, "tools", selectedEntities, errors));
        Set<String> incomingLocalResourceUris =
                values(selectedArray(entities, "resources", selectedEntities, errors), "uri");
        Set<String> incomingLocalPromptNames = names(selectedArray(entities, "prompts", selectedEntities, errors));
        ArrayNode selectedA2A = selectedA2AAgents(importData, selectedEntities, errors);
        Set<String> incomingA2AAgentNames = names(selectedA2A);
        ArrayNode selectedGrpc = selectedGrpcServices(importData, selectedEntities, errors);
        Set<String> incomingGrpcServiceNames = names(selectedGrpc);

        for (String type : KNOWN_TYPES) {
            total += selectedArray(entities, type, selectedEntities, errors).size();
        }
        total += selectedA2A.size();
        total += selectedGrpc.size();

        for (JsonNode item : selectedArray(entities, "gateways", selectedEntities, errors)) {
            processed++;
            if (!item.isObject()) {
                errors.add("Gateway import item must be an object");
                continue;
            }
            try {
                String name = requiredText(item, "name");
                requiredText(item, "url");
                String transport = text(item, "transport", "STREAMABLEHTTP");
                if (!"STREAMABLEHTTP".equals(normalizeTransport(transport))) {
                    throw new IllegalArgumentException(
                            "Only STREAMABLEHTTP gateways can be imported into MCP 2026 Clever");
                }
                validateSecretEnvelope(item, rekeySecret);
                Visibility visibility = Visibility.PRIVATE;
                String teamId = null;
                String ownerId = principal.subject();
                warnings.add(
                        "Imported Gateway scope metadata is ignored; apply defaults to private ownership by the importer");
                GatewayRecord existing = registry.listGateways().stream()
                        .filter(g -> g.name().equals(name))
                        .findFirst()
                        .orElse(null);
                GatewayMode importedMode = GatewayMode.parse(text(
                        item,
                        "gateway_mode",
                        existing == null ? "catalog" : existing.mode().wireValue()));
                if (existing == null) {
                    PermissionPolicy.requireForTarget(principal, "gateways.create", visibility, teamId, ownerId);
                    creates++;
                } else {
                    conflicts++;
                    switch (strategy) {
                        case SKIP -> skips++;
                        case RENAME -> {
                            PermissionPolicy.requireForTarget(
                                    principal, "gateways.create", visibility, teamId, ownerId);
                            creates++;
                        }
                        case FAIL -> errors.add("Gateway name conflict: " + name);
                        case UPDATE -> {
                            if (importedMode != existing.mode()) {
                                errors.add("Gateway mode cannot be changed after creation: " + name);
                            } else if (!PermissionPolicy.can(
                                    principal,
                                    "gateways.update",
                                    existing.visibility(),
                                    existing.teamId(),
                                    existing.ownerId())) {
                                errors.add("No permission to update existing Gateway: " + name);
                            } else {
                                PermissionPolicy.requireForTarget(
                                        principal, "gateways.update", visibility, teamId, ownerId);
                                updates++;
                            }
                        }
                    }
                }
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:419", e);
                errors.add("Gateway validation failed: " + safeMessage(e));
            }
        }

        PlanDelta local =
                planLocalCatalog(principal, entities, strategy, rekeySecret, selectedEntities, errors, warnings);
        processed += local.processed();
        creates += local.creates();
        updates += local.updates();
        skips += local.skips();
        conflicts += local.conflicts();

        PlanDelta a2a = planA2AAgents(principal, selectedA2A, strategy, rekeySecret, errors, warnings);
        processed += a2a.processed();
        creates += a2a.creates();
        updates += a2a.updates();
        skips += a2a.skips();
        conflicts += a2a.conflicts();

        PlanDelta grpc = planGrpcServices(principal, selectedGrpc, strategy, rekeySecret, errors, warnings);
        processed += grpc.processed();
        creates += grpc.creates();
        updates += grpc.updates();
        skips += grpc.skips();
        conflicts += grpc.conflicts();

        for (JsonNode item : selectedArray(entities, "servers", selectedEntities, errors)) {
            processed++;
            if (!item.isObject()) {
                errors.add("Server import item must be an object");
                continue;
            }
            try {
                String name = requiredText(item, "name");
                Visibility visibility = Visibility.PRIVATE;
                String teamId = null;
                String ownerId = principal.subject();
                warnings.add(
                        "Imported Server scope metadata is ignored; apply defaults to private ownership by the importer");
                validateServerAssociations(
                        item,
                        incomingGatewayNames,
                        incomingLocalToolNames,
                        incomingLocalResourceUris,
                        incomingLocalPromptNames,
                        incomingA2AAgentNames,
                        incomingGrpcServiceNames,
                        warnings);
                ServerRecord existing = conflictingPrivateServer(name, ownerId);
                if (existing == null) {
                    PermissionPolicy.requireForTarget(principal, "servers.create", visibility, teamId, ownerId);
                    creates++;
                } else {
                    conflicts++;
                    switch (strategy) {
                        case SKIP -> skips++;
                        case RENAME -> {
                            PermissionPolicy.requireForTarget(principal, "servers.create", visibility, teamId, ownerId);
                            creates++;
                        }
                        case FAIL -> errors.add("Server name conflict: " + name);
                        case UPDATE -> {
                            if (!PermissionPolicy.can(
                                    principal,
                                    "servers.update",
                                    existing.visibility(),
                                    existing.teamId(),
                                    existing.ownerId())) {
                                errors.add("No permission to update existing Server: " + name);
                            } else {
                                PermissionPolicy.requireForTarget(
                                        principal, "servers.update", visibility, teamId, ownerId);
                                updates++;
                            }
                        }
                    }
                }
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:499", e);
                errors.add("Server validation failed: " + safeMessage(e));
            }
        }

        ArrayNode rootItems = selectedArray(entities, "roots", selectedEntities, errors);
        if (!rootItems.isEmpty() && (!principal.managementSession() || !principal.adminBypass())) {
            errors.add("Import including roots requires an unrestricted interactive platform administrator");
        }
        for (JsonNode item : rootItems) {
            processed++;
            try {
                if (!item.isObject()) throw new IllegalArgumentException("Root import item must be an object");
                var canonical = roots.validate(requiredText(item, "uri"), nullableText(item, "name"));
                boolean exists =
                        roots.list().stream().anyMatch(root -> root.uri().equals(canonical.uri()));
                if (!exists) creates++;
                else {
                    conflicts++;
                    switch (strategy) {
                        case SKIP -> skips++;
                        case RENAME -> errors.add("Root URIs cannot be renamed during import");
                        case FAIL ->
                            errors.add("Root URI conflict: " + item.path("uri").asText());
                        case UPDATE -> updates++;
                    }
                }
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:528", e);
                errors.add("Root validation failed: " + safeMessage(e));
            }
        }

        return new ImportPlan(
                java.util.UUID.randomUUID().toString(),
                total,
                processed,
                creates,
                updates,
                skips,
                conflicts,
                List.copyOf(errors),
                List.copyOf(warnings));
    }

    private PlanDelta planLocalCatalog(
            Principal principal,
            ObjectNode entities,
            ConflictStrategy strategy,
            String rekeySecret,
            Map<String, Set<String>> selectedEntities,
            List<String> errors,
            List<String> warnings)
            throws Exception {
        int processed = 0, creates = 0, updates = 0, skips = 0, conflicts = 0;
        ArrayNode tools = selectedArray(entities, "tools", selectedEntities, errors);
        ArrayNode resources = selectedArray(entities, "resources", selectedEntities, errors);
        ArrayNode prompts = selectedArray(entities, "prompts", selectedEntities, errors);
        int requested = tools.size() + resources.size() + prompts.size();
        if (requested == 0) return new PlanDelta(0, 0, 0, 0, 0);
        if (localCatalog == null) {
            errors.add(
                    "Selected import contains locally-authored tools/resources/prompts but the active storage backend does not provide LocalCatalogStore");
            return new PlanDelta(requested, 0, 0, 0, 0);
        }
        String ownerId = principal.subject();
        warnings.add(
                "Imported local Tool/Resource/Prompt scope metadata is ignored; apply defaults to private ownership by the importer");

        for (JsonNode item : tools) {
            processed++;
            try {
                String name = requiredText(item, "name");
                String integration = text(item, "integration_type", "REST");
                if (!"REST".equalsIgnoreCase(integration)) {
                    throw new IllegalArgumentException(
                            "Local Tool integration_type must be REST; federated MCP snapshots must be rediscovered from gateways");
                }
                validateLocalToolSecretEnvelope(item, rekeySecret);
                LocalToolRecord existing = localCatalog.findToolByName(name).orElse(null);
                String requestType = text(item, "request_type", existing == null ? "GET" : existing.requestType())
                        .toUpperCase(Locale.ROOT);
                if (!Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")
                        .contains(requestType)) {
                    throw new IllegalArgumentException(
                            "Local Tool request_type must be GET, POST, PUT, PATCH, DELETE, HEAD, or OPTIONS");
                }
                String toolUrl = item.has("url")
                        ? requiredText(item, "url")
                        : existing == null ? requiredText(item, "url") : existing.url();
                String baseUrl = item.has("base_url")
                        ? nullableText(item, "base_url")
                        : existing == null ? null : existing.baseUrl();
                String pathTemplate = item.has("path_template")
                        ? nullableText(item, "path_template")
                        : existing == null ? null : existing.pathTemplate();
                JsonNode queryMapping = jsonObjectValue(
                        item.get("query_mapping"), existing == null ? null : existing.queryMapping(), "query_mapping");
                JsonNode headerMapping = jsonObjectValue(
                        item.get("header_mapping"),
                        existing == null ? null : existing.headerMapping(),
                        "header_mapping");
                JsonNode cookieMapping = jsonObjectValue(
                        item.get("cookie_mapping"),
                        existing == null ? null : existing.cookieMapping(),
                        "cookie_mapping");
                String bodyMode = item.has("body_mode")
                        ? nullableText(item, "body_mode")
                        : existing == null ? null : existing.bodyMode();
                String bodyArgument = item.has("body_argument")
                        ? nullableText(item, "body_argument")
                        : existing == null ? null : existing.bodyArgument();
                String bodyContentType = item.has("body_content_type")
                        ? nullableText(item, "body_content_type")
                        : existing == null ? null : existing.bodyContentType();
                JsonNode allowlist = jsonArrayValue(
                        item.get("allowlist"), existing == null ? null : existing.allowlist(), "allowlist");
                JsonNode pluginChainPre = jsonArrayValue(
                        item.get("plugin_chain_pre"),
                        existing == null ? null : existing.pluginChainPre(),
                        "plugin_chain_pre");
                JsonNode pluginChainPost = jsonArrayValue(
                        item.get("plugin_chain_post"),
                        existing == null ? null : existing.pluginChainPost(),
                        "plugin_chain_post");
                Long timeout = nullableLong(
                        first(item, "timeout", "timeout_ms"),
                        existing == null ? null : existing.timeoutMs(),
                        "timeout");
                validateRestPassthrough(
                        toolUrl,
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
                if (existing == null) {
                    PermissionPolicy.requireForTarget(principal, "tools.create", Visibility.PRIVATE, null, ownerId);
                    creates++;
                } else {
                    conflicts++;
                    switch (strategy) {
                        case SKIP -> skips++;
                        case RENAME -> {
                            PermissionPolicy.requireForTarget(
                                    principal, "tools.create", Visibility.PRIVATE, null, ownerId);
                            creates++;
                        }
                        case FAIL -> errors.add("Local Tool name conflict: " + name);
                        case UPDATE -> {
                            if (!PermissionPolicy.can(
                                    principal,
                                    "tools.update",
                                    existing.visibility(),
                                    existing.teamId(),
                                    existing.ownerId())) {
                                errors.add("No permission to update existing local Tool: " + name);
                            } else {
                                PermissionPolicy.requireForTarget(
                                        principal, "tools.update", Visibility.PRIVATE, null, ownerId);
                                updates++;
                            }
                        }
                    }
                }
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:674", e);
                errors.add("Local Tool validation failed: " + safeMessage(e));
            }
        }

        for (JsonNode item : resources) {
            processed++;
            try {
                String uri = requiredText(item, "uri");
                requiredText(item, "name");
                LocalResourceRecord existing =
                        localCatalog.findResourceByUri(uri).orElse(null);
                if (existing == null) {
                    PermissionPolicy.requireForTarget(principal, "resources.create", Visibility.PRIVATE, null, ownerId);
                    creates++;
                } else {
                    conflicts++;
                    switch (strategy) {
                        case SKIP -> skips++;
                        case RENAME -> errors.add("Local Resource URI conflicts cannot be safely auto-renamed: " + uri);
                        case FAIL -> errors.add("Local Resource URI conflict: " + uri);
                        case UPDATE -> {
                            if (!PermissionPolicy.can(
                                    principal,
                                    "resources.update",
                                    existing.visibility(),
                                    existing.teamId(),
                                    existing.ownerId())) {
                                errors.add("No permission to update existing local Resource: " + uri);
                            } else {
                                PermissionPolicy.requireForTarget(
                                        principal, "resources.update", Visibility.PRIVATE, null, ownerId);
                                updates++;
                            }
                        }
                    }
                }
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:713", e);
                errors.add("Local Resource validation failed: " + safeMessage(e));
            }
        }

        for (JsonNode item : prompts) {
            processed++;
            try {
                String name = requiredText(item, "name");
                requiredText(item, "template");
                LocalPromptRecord existing = localCatalog.findPromptByName(name).orElse(null);
                if (existing == null) {
                    PermissionPolicy.requireForTarget(principal, "prompts.create", Visibility.PRIVATE, null, ownerId);
                    creates++;
                } else {
                    conflicts++;
                    switch (strategy) {
                        case SKIP -> skips++;
                        case RENAME -> {
                            PermissionPolicy.requireForTarget(
                                    principal, "prompts.create", Visibility.PRIVATE, null, ownerId);
                            creates++;
                        }
                        case FAIL -> errors.add("Local Prompt name conflict: " + name);
                        case UPDATE -> {
                            if (!PermissionPolicy.can(
                                    principal,
                                    "prompts.update",
                                    existing.visibility(),
                                    existing.teamId(),
                                    existing.ownerId())) {
                                errors.add("No permission to update existing local Prompt: " + name);
                            } else {
                                PermissionPolicy.requireForTarget(
                                        principal, "prompts.update", Visibility.PRIVATE, null, ownerId);
                                updates++;
                            }
                        }
                    }
                }
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:755", e);
                errors.add("Local Prompt validation failed: " + safeMessage(e));
            }
        }
        return new PlanDelta(processed, creates, updates, skips, conflicts);
    }

    private PlanDelta planA2AAgents(
            Principal principal,
            ArrayNode agents,
            ConflictStrategy strategy,
            String rekeySecret,
            List<String> errors,
            List<String> warnings)
            throws Exception {
        if (agents.isEmpty()) return new PlanDelta(0, 0, 0, 0, 0);
        if (a2aAgents == null) {
            errors.add(
                    "Selected import contains Clever A2A extensions but the active storage backend does not provide A2AAgentStore");
            return new PlanDelta(agents.size(), 0, 0, 0, 0);
        }
        int processed = 0, creates = 0, updates = 0, skips = 0, conflicts = 0;
        String ownerId = principal.subject();
        warnings.add(
                "Imported A2A Agent scope metadata is ignored; apply defaults to private ownership by the importer");
        for (JsonNode item : agents) {
            processed++;
            try {
                String name = requiredText(item, "name");
                validateA2AItem(item, rekeySecret);
                A2AAgentRecord existing = a2aAgents.findByName(name).orElse(null);
                if (existing == null) {
                    PermissionPolicy.requireForTarget(principal, "a2a.create", Visibility.PRIVATE, null, ownerId);
                    creates++;
                } else {
                    conflicts++;
                    switch (strategy) {
                        case SKIP -> skips++;
                        case RENAME -> {
                            PermissionPolicy.requireForTarget(
                                    principal, "a2a.create", Visibility.PRIVATE, null, ownerId);
                            creates++;
                        }
                        case FAIL -> errors.add("A2A Agent name conflict: " + name);
                        case UPDATE -> {
                            if (!PermissionPolicy.can(
                                    principal,
                                    "a2a.update",
                                    existing.visibility(),
                                    existing.teamId(),
                                    existing.ownerId())) {
                                errors.add("No permission to update existing A2A Agent: " + name);
                            } else {
                                PermissionPolicy.requireForTarget(
                                        principal, "a2a.update", Visibility.PRIVATE, null, ownerId);
                                updates++;
                            }
                        }
                    }
                }
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:817", e);
                errors.add("A2A Agent validation failed: " + safeMessage(e));
            }
        }
        return new PlanDelta(processed, creates, updates, skips, conflicts);
    }

    private PlanDelta planGrpcServices(
            Principal principal,
            ArrayNode services,
            ConflictStrategy strategy,
            String rekeySecret,
            List<String> errors,
            List<String> warnings)
            throws Exception {
        if (services.isEmpty()) return new PlanDelta(0, 0, 0, 0, 0);
        if (grpcServices == null) {
            errors.add(
                    "Selected import contains Clever gRPC extensions but the active storage backend does not provide GrpcServiceStore");
            return new PlanDelta(services.size(), 0, 0, 0, 0);
        }
        int processed = 0, creates = 0, updates = 0, skips = 0, conflicts = 0;
        String ownerId = principal.subject();
        warnings.add(
                "Imported gRPC Service scope metadata is ignored; apply defaults to private ownership by the importer");
        for (JsonNode item : services) {
            processed++;
            try {
                String name = requiredText(item, "name");
                validateGrpcItem(item, rekeySecret);
                GrpcServiceRecord existing = grpcServices.findByName(name).orElse(null);
                if (existing == null) {
                    PermissionPolicy.requireForTarget(principal, "grpc.create", Visibility.PRIVATE, null, ownerId);
                    creates++;
                } else {
                    conflicts++;
                    switch (strategy) {
                        case SKIP -> skips++;
                        case RENAME -> {
                            PermissionPolicy.requireForTarget(
                                    principal, "grpc.create", Visibility.PRIVATE, null, ownerId);
                            creates++;
                        }
                        case FAIL -> errors.add("gRPC Service name conflict: " + name);
                        case UPDATE -> {
                            if (!PermissionPolicy.can(
                                    principal,
                                    "grpc.update",
                                    existing.visibility(),
                                    existing.teamId(),
                                    existing.ownerId())) {
                                errors.add("No permission to update existing gRPC Service: " + name);
                            } else {
                                PermissionPolicy.requireForTarget(
                                        principal, "grpc.update", Visibility.PRIVATE, null, ownerId);
                                updates++;
                            }
                        }
                    }
                }
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:879", e);
                errors.add("gRPC Service validation failed: " + safeMessage(e));
            }
        }
        return new PlanDelta(processed, creates, updates, skips, conflicts);
    }

    public Optional<ImportStatusRecord> status(Principal principal, String importId) throws Exception {
        if (statuses == null) return Optional.empty();
        Optional<ImportStatusRecord> value = statuses.get(importId);
        if (value.isEmpty()) return value;
        ImportStatusRecord record = value.orElseThrow();
        if (principal.adminBypass() || record.subjectId().equals(principal.subject())) return value;
        return Optional.empty();
    }

    public ApplyResult apply(Principal principal, ObjectNode importData, ConflictStrategy strategy, String rekeySecret)
            throws Exception {
        return apply(principal, importData, strategy, rekeySecret, null);
    }

    public ApplyResult apply(
            Principal principal,
            ObjectNode importData,
            ConflictStrategy strategy,
            String rekeySecret,
            Map<String, Set<String>> selectedEntities)
            throws Exception {
        if (gatewayRegistry == null || serverRegistry == null) {
            throw new IllegalStateException("Configuration apply services are unavailable");
        }
        Map<String, Set<String>> selection = normalizeSelection(selectedEntities);
        // Apply reuses the exact same validation/planning logic but does not persist a synthetic dry-run
        // state for the same import id before transitioning it to running.
        ImportPlan plan = plan(principal, importData, strategy, rekeySecret, selection);
        long startedAt = System.currentTimeMillis();
        if (!plan.valid()) {
            ApplyResult failedPlan = new ApplyResult(
                    plan.importId(),
                    "failed",
                    plan.total(),
                    0,
                    0,
                    0,
                    0,
                    plan.errors().size(),
                    plan.errors(),
                    plan.warnings());
            List<String> persistenceWarnings = new ArrayList<>(failedPlan.warnings());
            persistApplyStatusBestEffort(principal, strategy, failedPlan, startedAt, true, persistenceWarnings);
            if (!persistenceWarnings.equals(failedPlan.warnings())) {
                failedPlan = new ApplyResult(
                        plan.importId(),
                        "failed",
                        plan.total(),
                        0,
                        0,
                        0,
                        0,
                        plan.errors().size(),
                        plan.errors(),
                        List.copyOf(persistenceWarnings));
            }
            return failedPlan;
        }
        ObjectNode entities = (ObjectNode) importData.path("entities");
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>(plan.warnings());
        int processed = 0, created = 0, updated = 0, skipped = 0, failed = 0;
        Map<String, GatewayRecord> importedGateways = new LinkedHashMap<>();
        Map<String, String> importedLocalTools = new LinkedHashMap<>();
        Map<String, String> importedLocalResources = new LinkedHashMap<>();
        Map<String, String> importedLocalPrompts = new LinkedHashMap<>();
        Map<String, String> importedA2AAgents = new LinkedHashMap<>();
        Map<String, String> importedGrpcServices = new LinkedHashMap<>();
        Set<String> selectedGatewaySources = names(selectedArray(entities, "gateways", selection, errors));
        Set<String> selectedLocalToolSources = names(selectedArray(entities, "tools", selection, errors));
        Set<String> selectedLocalResourceSources =
                values(selectedArray(entities, "resources", selection, errors), "uri");
        Set<String> selectedLocalPromptSources = names(selectedArray(entities, "prompts", selection, errors));
        ArrayNode selectedA2AItems = selectedA2AAgents(importData, selection, errors);
        Set<String> selectedA2ASources = names(selectedA2AItems);
        ArrayNode selectedGrpcItems = selectedGrpcServices(importData, selection, errors);
        Set<String> selectedGrpcSources = names(selectedGrpcItems);
        persistApplyStatus(
                principal,
                strategy,
                new ApplyResult(
                        plan.importId(), "running", plan.total(), 0, 0, 0, 0, 0, List.of(), List.copyOf(warnings)),
                startedAt,
                false);

        for (JsonNode item : selectedArray(entities, "gateways", selection, errors)) {
            processed++;
            String sourceName = item.path("name").asText("gateway");
            try {
                GatewayApply applied = applyGateway(principal, item, strategy, warnings);
                if (applied.action == ApplyAction.SKIPPED) skipped++;
                else if (applied.action == ApplyAction.CREATED) created++;
                else updated++;
                if (applied.gateway != null) importedGateways.put(sourceName, applied.gateway);
                if (applied.renamedFrom != null)
                    warnings.add("Renamed Gateway " + applied.renamedFrom + " to " + applied.gateway.name());
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:984", e);
                failed++;
                errors.add("Gateway apply failed for " + sourceName + ": " + safeMessage(e));
            }
            persistProgressBestEffort(
                    principal,
                    strategy,
                    plan.importId(),
                    plan.total(),
                    processed,
                    created,
                    updated,
                    skipped,
                    failed,
                    errors,
                    warnings,
                    startedAt);
        }

        for (JsonNode item : selectedArray(entities, "tools", selection, errors)) {
            processed++;
            String sourceName = item.path("name").asText("tool");
            try {
                LocalApply applied = applyLocalTool(principal, item, strategy, warnings);
                importedLocalTools.put(sourceName, applied.entityId());
                if (applied.action() == ApplyAction.SKIPPED) skipped++;
                else if (applied.action() == ApplyAction.CREATED) created++;
                else updated++;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:1014", e);
                failed++;
                errors.add("Local Tool apply failed for " + sourceName + ": " + safeMessage(e));
            }
            persistProgressBestEffort(
                    principal,
                    strategy,
                    plan.importId(),
                    plan.total(),
                    processed,
                    created,
                    updated,
                    skipped,
                    failed,
                    errors,
                    warnings,
                    startedAt);
        }

        for (JsonNode item : selectedArray(entities, "resources", selection, errors)) {
            processed++;
            String sourceUri = item.path("uri").asText("resource");
            try {
                LocalApply applied = applyLocalResource(principal, item, strategy, warnings);
                importedLocalResources.put(sourceUri, applied.entityId());
                if (applied.action() == ApplyAction.SKIPPED) skipped++;
                else if (applied.action() == ApplyAction.CREATED) created++;
                else updated++;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:1044", e);
                failed++;
                errors.add("Local Resource apply failed for " + sourceUri + ": " + safeMessage(e));
            }
            persistProgressBestEffort(
                    principal,
                    strategy,
                    plan.importId(),
                    plan.total(),
                    processed,
                    created,
                    updated,
                    skipped,
                    failed,
                    errors,
                    warnings,
                    startedAt);
        }

        for (JsonNode item : selectedArray(entities, "prompts", selection, errors)) {
            processed++;
            String sourceName = item.path("name").asText("prompt");
            try {
                LocalApply applied = applyLocalPrompt(principal, item, strategy, warnings);
                importedLocalPrompts.put(sourceName, applied.entityId());
                if (applied.action() == ApplyAction.SKIPPED) skipped++;
                else if (applied.action() == ApplyAction.CREATED) created++;
                else updated++;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:1074", e);
                failed++;
                errors.add("Local Prompt apply failed for " + sourceName + ": " + safeMessage(e));
            }
            persistProgressBestEffort(
                    principal,
                    strategy,
                    plan.importId(),
                    plan.total(),
                    processed,
                    created,
                    updated,
                    skipped,
                    failed,
                    errors,
                    warnings,
                    startedAt);
        }

        for (JsonNode item : selectedA2AItems) {
            processed++;
            String sourceName = item.path("name").asText("a2a-agent");
            try {
                A2AApply applied = applyA2AAgent(principal, item, strategy, warnings);
                importedA2AAgents.put(sourceName, applied.entityId());
                if (applied.action() == ApplyAction.SKIPPED) skipped++;
                else if (applied.action() == ApplyAction.CREATED) created++;
                else updated++;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:1104", e);
                failed++;
                errors.add("A2A Agent apply failed for " + sourceName + ": " + safeMessage(e));
            }
            persistProgressBestEffort(
                    principal,
                    strategy,
                    plan.importId(),
                    plan.total(),
                    processed,
                    created,
                    updated,
                    skipped,
                    failed,
                    errors,
                    warnings,
                    startedAt);
        }

        for (JsonNode item : selectedGrpcItems) {
            processed++;
            String sourceName = item.path("name").asText("grpc-service");
            try {
                GrpcApply applied = applyGrpcService(principal, item, strategy, warnings);
                importedGrpcServices.put(sourceName, applied.entityId());
                if (applied.action() == ApplyAction.SKIPPED) skipped++;
                else if (applied.action() == ApplyAction.CREATED) created++;
                else updated++;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:1134", e);
                failed++;
                errors.add("gRPC Service apply failed for " + sourceName + ": " + safeMessage(e));
            }
            persistProgressBestEffort(
                    principal,
                    strategy,
                    plan.importId(),
                    plan.total(),
                    processed,
                    created,
                    updated,
                    skipped,
                    failed,
                    errors,
                    warnings,
                    startedAt);
        }

        for (JsonNode item : selectedArray(entities, "servers", selection, errors)) {
            processed++;
            String sourceName = item.path("name").asText("server");
            try {
                ServerApply applied = applyServer(
                        principal,
                        item,
                        strategy,
                        importedGateways,
                        selectedGatewaySources,
                        importedLocalTools,
                        selectedLocalToolSources,
                        importedLocalResources,
                        selectedLocalResourceSources,
                        importedLocalPrompts,
                        selectedLocalPromptSources,
                        importedA2AAgents,
                        selectedA2ASources,
                        importedGrpcServices,
                        selectedGrpcSources,
                        warnings);
                if (applied.action == ApplyAction.SKIPPED) skipped++;
                else if (applied.action == ApplyAction.CREATED) created++;
                else updated++;
                if (applied.renamedFrom != null)
                    warnings.add("Renamed Server " + applied.renamedFrom + " to " + applied.server.name());
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:1181", e);
                failed++;
                errors.add("Server apply failed for " + sourceName + ": " + safeMessage(e));
            }
            persistProgressBestEffort(
                    principal,
                    strategy,
                    plan.importId(),
                    plan.total(),
                    processed,
                    created,
                    updated,
                    skipped,
                    failed,
                    errors,
                    warnings,
                    startedAt);
        }

        for (JsonNode item : selectedArray(entities, "roots", selection, errors)) {
            processed++;
            String uri = item.path("uri").asText("root");
            try {
                ApplyAction action = applyRoot(item, strategy);
                if (action == ApplyAction.SKIPPED) skipped++;
                else if (action == ApplyAction.CREATED) created++;
                else updated++;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:1210", e);
                failed++;
                errors.add("Root apply failed for " + uri + ": " + safeMessage(e));
            }
            persistProgressBestEffort(
                    principal,
                    strategy,
                    plan.importId(),
                    plan.total(),
                    processed,
                    created,
                    updated,
                    skipped,
                    failed,
                    errors,
                    warnings,
                    startedAt);
        }

        String status =
                failed == 0 ? "completed" : (created + updated + skipped == 0 ? "failed" : "completed_with_errors");
        ApplyResult result = new ApplyResult(
                plan.importId(),
                status,
                plan.total(),
                processed,
                created,
                updated,
                skipped,
                failed,
                List.copyOf(errors),
                List.copyOf(warnings));
        persistApplyStatusBestEffort(principal, strategy, result, startedAt, true, warnings);
        if (!warnings.equals(result.warnings())) {
            result = new ApplyResult(
                    plan.importId(),
                    status,
                    plan.total(),
                    processed,
                    created,
                    updated,
                    skipped,
                    failed,
                    List.copyOf(errors),
                    List.copyOf(warnings));
        }
        return result;
    }

    private GatewayApply applyGateway(
            Principal principal, JsonNode item, ConflictStrategy strategy, List<String> warnings) throws Exception {
        String sourceName = requiredText(item, "name");
        GatewayRecord existing = registry.listGateways().stream()
                .filter(g -> g.name().equals(sourceName))
                .findFirst()
                .orElse(null);
        if (existing != null && strategy == ConflictStrategy.SKIP)
            return new GatewayApply(existing, ApplyAction.SKIPPED, null);
        if (existing != null && strategy == ConflictStrategy.FAIL)
            throw new IllegalArgumentException("Gateway name conflict: " + sourceName);

        String name = sourceName;
        String renamedFrom = null;
        if (existing != null && strategy == ConflictStrategy.RENAME) {
            renamedFrom = sourceName;
            name = uniqueGatewayName(sourceName);
            existing = null;
        }
        long now = System.currentTimeMillis();
        Visibility visibility = Visibility.PRIVATE;
        String ownerId = principal.subject();
        SecretMaterial secret = decodeGatewaySecrets(item);
        String url = requiredText(item, "url");
        String transport = normalizeTransport(text(item, "transport", "STREAMABLEHTTP"));
        String authType = text(item, "auth_type", existing == null ? "open" : existing.authType());
        GatewayMode mode = GatewayMode.parse(text(
                item,
                "gateway_mode",
                existing == null ? "catalog" : existing.mode().wireValue()));
        if (existing != null && mode != existing.mode()) {
            throw new IllegalArgumentException("Gateway mode cannot be changed after creation");
        }
        boolean enabled = booleanValue(item, existing == null ? true : existing.enabled(), "enabled", "is_active");
        List<String> removeHeaders =
                stringList(item.get("remove_headers"), existing == null ? List.of() : existing.removeHeaders());
        Map<String, String> addHeaders =
                secret.present ? secret.addHeaders : existing == null ? Map.of() : existing.addHeaders();
        JsonNode oauthConfig = secret.present ? secret.oauthConfig : existing == null ? null : existing.oauthConfig();
        PermissionPolicy.requireForTarget(
                principal, existing == null ? "gateways.create" : "gateways.update", visibility, null, ownerId);

        if (existing == null) {
            String id = importId(item, registry::getGateway);
            GatewayRecord candidate = new GatewayRecord(
                    id,
                    name,
                    url,
                    transport,
                    authType,
                    oauthConfig,
                    enabled,
                    visibility,
                    null,
                    ownerId,
                    addHeaders,
                    removeHeaders,
                    now,
                    now,
                    0,
                    0,
                    0,
                    0,
                    mode);
            return new GatewayApply(gatewayRegistry.createAndRefresh(candidate), ApplyAction.CREATED, renamedFrom);
        }
        if (!PermissionPolicy.can(
                principal, "gateways.update", existing.visibility(), existing.teamId(), existing.ownerId())) {
            throw new SecurityException("No permission to update existing Gateway: " + existing.name());
        }
        GatewayRecord candidate = new GatewayRecord(
                existing.id(),
                name,
                url,
                transport,
                authType,
                oauthConfig,
                enabled,
                visibility,
                null,
                ownerId,
                addHeaders,
                removeHeaders,
                existing.createdAt(),
                now,
                existing.version(),
                existing.toolCount(),
                existing.promptCount(),
                existing.resourceCount(),
                existing.mode());
        boolean audienceChanged = existing.enabled() != candidate.enabled()
                || existing.visibility() != candidate.visibility()
                || !java.util.Objects.equals(existing.teamId(), candidate.teamId())
                || !java.util.Objects.equals(existing.ownerId(), candidate.ownerId());
        boolean transactionalNotification = changes != null && registry.supportsTransactionalNotificationOutbox();
        RegistryChangePublisher.GatewayImpact oldImpact =
                audienceChanged && changes != null && !transactionalNotification
                        ? changes.captureGatewayImpact(existing.id())
                        : null;
        gatewayRegistry.validateConfiguration(candidate);
        GatewayRecord written = transactionalNotification
                ? registry.updateGatewayAndEnqueueNotifications(candidate)
                : registry.updateGateway(candidate);
        try {
            GatewayRecord refreshed = gatewayRegistry.refresh(written.id());
            if (oldImpact != null) {
                publishGatewayImpactBestEffort(existing, oldImpact, warnings);
                publishGatewayImpactBestEffort(refreshed, oldImpact, warnings);
            }
            return new GatewayApply(refreshed, ApplyAction.UPDATED, renamedFrom);
        } catch (Exception failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:1371", failure);
            rollbackGateway(existing);
            throw failure;
        }
    }

    private void rollbackGateway(GatewayRecord previous) throws Exception {
        GatewayRecord current = registry.getGateway(previous.id()).orElse(null);
        if (current == null) return;
        GatewayRecord rollback = new GatewayRecord(
                previous.id(),
                previous.name(),
                previous.url(),
                previous.transport(),
                previous.authType(),
                previous.oauthConfig(),
                previous.enabled(),
                previous.visibility(),
                previous.teamId(),
                previous.ownerId(),
                previous.addHeaders(),
                previous.removeHeaders(),
                previous.createdAt(),
                System.currentTimeMillis(),
                current.version(),
                current.toolCount(),
                current.promptCount(),
                current.resourceCount(),
                previous.mode());
        if (changes != null && registry.supportsTransactionalNotificationOutbox()) {
            registry.updateGatewayAndEnqueueNotifications(rollback);
        } else {
            registry.updateGateway(rollback);
        }
    }

    private LocalApply applyLocalTool(
            Principal principal, JsonNode item, ConflictStrategy strategy, List<String> warnings) throws Exception {
        requireLocalCatalog();
        String sourceName = requiredText(item, "name");
        LocalToolRecord existing = localCatalog.findToolByName(sourceName).orElse(null);
        if (existing != null && strategy == ConflictStrategy.SKIP)
            return new LocalApply(existing.id(), ApplyAction.SKIPPED);
        if (existing != null && strategy == ConflictStrategy.FAIL)
            throw new IllegalArgumentException("Local Tool name conflict: " + sourceName);
        String name = sourceName;
        if (existing != null && strategy == ConflictStrategy.RENAME) {
            name = uniqueLocalToolName(sourceName);
            existing = null;
            warnings.add("Renamed local Tool " + sourceName + " to " + name);
        }
        if (!"REST".equalsIgnoreCase(text(item, "integration_type", "REST"))) {
            throw new IllegalArgumentException("Local Tool integration_type must be REST");
        }
        String requestType = text(item, "request_type", existing == null ? "GET" : existing.requestType())
                .toUpperCase(Locale.ROOT);
        if (!Set.of("GET", "POST", "PUT", "PATCH", "DELETE").contains(requestType)) {
            throw new IllegalArgumentException("Local Tool request_type must be GET, POST, PUT, PATCH, or DELETE");
        }
        String ownerId = principal.subject();
        PermissionPolicy.requireForTarget(
                principal, existing == null ? "tools.create" : "tools.update", Visibility.PRIVATE, null, ownerId);
        if (existing != null
                && !PermissionPolicy.can(
                        principal, "tools.update", existing.visibility(), existing.teamId(), existing.ownerId())) {
            throw new SecurityException("No permission to update existing local Tool: " + sourceName);
        }
        LocalToolSecret secret = decodeLocalToolSecrets(item);
        long now = System.currentTimeMillis();
        JsonNode inputSchema = first(item, "input_schema", "inputSchema");
        if (inputSchema == null || inputSchema.isNull())
            inputSchema = existing == null ? JSON.createObjectNode().put("type", "object") : existing.inputSchema();
        JsonNode outputSchema = first(item, "output_schema", "outputSchema");
        if ((outputSchema == null || outputSchema.isNull())
                && existing != null
                && !item.has("output_schema")
                && !item.has("outputSchema")) outputSchema = existing.outputSchema();
        JsonNode annotations = item.get("annotations");
        if ((annotations == null || annotations.isNull()) && existing != null && !item.has("annotations"))
            annotations = existing.annotations();
        JsonNode tags = item.get("tags");
        if ((tags == null || tags.isNull()) && existing != null) tags = existing.tags();
        if (tags == null || tags.isNull()) tags = JSON.createArrayNode();
        if (!tags.isArray()) throw new IllegalArgumentException("tags must be an array");
        JsonNode headers = secret.present() ? secret.headers() : existing == null ? null : existing.headers();
        JsonNode authConfig = secret.present() ? secret.authConfig() : existing == null ? null : existing.authConfig();
        String authType = text(item, "auth_type", existing == null ? null : existing.authType());
        Integer rateLimit =
                nullableInt(item.get("rate_limit"), existing == null ? null : existing.rateLimit(), "rate_limit");
        Long timeout = nullableLong(
                first(item, "timeout", "timeout_ms"), existing == null ? null : existing.timeoutMs(), "timeout");
        String toolUrl = item.has("url")
                ? requiredText(item, "url")
                : existing == null ? requiredText(item, "url") : existing.url();
        String baseUrl =
                item.has("base_url") ? nullableText(item, "base_url") : existing == null ? null : existing.baseUrl();
        String pathTemplate = item.has("path_template")
                ? nullableText(item, "path_template")
                : existing == null ? null : existing.pathTemplate();
        JsonNode queryMapping = jsonObjectValue(
                item.get("query_mapping"), existing == null ? null : existing.queryMapping(), "query_mapping");
        JsonNode headerMapping = jsonObjectValue(
                item.get("header_mapping"), existing == null ? null : existing.headerMapping(), "header_mapping");
        JsonNode cookieMapping = jsonObjectValue(
                item.get("cookie_mapping"), existing == null ? null : existing.cookieMapping(), "cookie_mapping");
        String bodyMode =
                item.has("body_mode") ? nullableText(item, "body_mode") : existing == null ? null : existing.bodyMode();
        String bodyArgument = item.has("body_argument")
                ? nullableText(item, "body_argument")
                : existing == null ? null : existing.bodyArgument();
        String bodyContentType = item.has("body_content_type")
                ? nullableText(item, "body_content_type")
                : existing == null ? null : existing.bodyContentType();
        JsonNode allowlist =
                jsonArrayValue(item.get("allowlist"), existing == null ? null : existing.allowlist(), "allowlist");
        JsonNode pluginChainPre = jsonArrayValue(
                item.get("plugin_chain_pre"), existing == null ? null : existing.pluginChainPre(), "plugin_chain_pre");
        JsonNode pluginChainPost = jsonArrayValue(
                item.get("plugin_chain_post"),
                existing == null ? null : existing.pluginChainPost(),
                "plugin_chain_post");
        boolean exposePassthrough =
                booleanValue(item, existing == null || existing.exposePassthrough(), "expose_passthrough");
        validateRestPassthrough(
                toolUrl,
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
        boolean enabled = booleanValue(item, existing == null || existing.enabled(), "enabled", "is_active");
        if (existing == null) {
            LocalToolRecord created = new LocalToolRecord(
                    importLocalId(item, LocalKind.TOOL),
                    name,
                    nullableText(item, "displayName"),
                    toolUrl,
                    requestType,
                    nullableText(item, "description"),
                    headers,
                    inputSchema.deepCopy(),
                    copyOrNull(outputSchema),
                    copyOrNull(annotations),
                    nullableText(item, "jsonpath_filter"),
                    tags.deepCopy(),
                    authType,
                    copyOrNull(authConfig),
                    rateLimit,
                    timeout,
                    baseUrl,
                    pathTemplate,
                    copyOrNull(queryMapping),
                    copyOrNull(headerMapping),
                    copyOrNull(cookieMapping),
                    bodyMode,
                    bodyArgument,
                    bodyContentType,
                    exposePassthrough,
                    copyOrNull(allowlist),
                    copyOrNull(pluginChainPre),
                    copyOrNull(pluginChainPost),
                    enabled,
                    Visibility.PRIVATE,
                    null,
                    ownerId,
                    now,
                    now,
                    0L);
            boolean transactionalNotification =
                    changes != null && localCatalog.supportsTransactionalToolNotifications();
            LocalToolRecord written = transactionalNotification
                    ? localCatalog.createToolAndEnqueueNotification(created)
                    : localCatalog.createTool(created);
            if (!transactionalNotification) publishLocalToolBestEffort(written, warnings);
            return new LocalApply(written.id(), ApplyAction.CREATED);
        }
        LocalToolRecord update = new LocalToolRecord(
                existing.id(),
                name,
                item.has("displayName") ? nullableText(item, "displayName") : existing.displayName(),
                toolUrl,
                requestType,
                item.has("description") ? nullableText(item, "description") : existing.description(),
                headers,
                inputSchema.deepCopy(),
                copyOrNull(outputSchema),
                copyOrNull(annotations),
                item.has("jsonpath_filter") ? nullableText(item, "jsonpath_filter") : existing.jsonPathFilter(),
                tags.deepCopy(),
                authType,
                copyOrNull(authConfig),
                rateLimit,
                timeout,
                baseUrl,
                pathTemplate,
                copyOrNull(queryMapping),
                copyOrNull(headerMapping),
                copyOrNull(cookieMapping),
                bodyMode,
                bodyArgument,
                bodyContentType,
                exposePassthrough,
                copyOrNull(allowlist),
                copyOrNull(pluginChainPre),
                copyOrNull(pluginChainPost),
                enabled,
                Visibility.PRIVATE,
                null,
                ownerId,
                existing.createdAt(),
                now,
                existing.version());
        boolean transactionalNotification = changes != null && localCatalog.supportsTransactionalToolNotifications();
        LocalToolRecord written = transactionalNotification
                ? localCatalog.updateToolAndEnqueueNotification(update, existing.version())
                : localCatalog.updateTool(update, existing.version());
        if (!transactionalNotification) {
            if (notificationScopeChanged(
                    existing.visibility(),
                    existing.teamId(),
                    existing.ownerId(),
                    written.visibility(),
                    written.teamId(),
                    written.ownerId())) {
                publishLocalToolBestEffort(existing, warnings);
            }
            publishLocalToolBestEffort(written, warnings);
        }
        return new LocalApply(written.id(), ApplyAction.UPDATED);
    }

    private LocalApply applyLocalResource(
            Principal principal, JsonNode item, ConflictStrategy strategy, List<String> warnings) throws Exception {
        requireLocalCatalog();
        String uri = requiredText(item, "uri");
        LocalResourceRecord existing = localCatalog.findResourceByUri(uri).orElse(null);
        if (existing != null && strategy == ConflictStrategy.SKIP)
            return new LocalApply(existing.id(), ApplyAction.SKIPPED);
        if (existing != null && strategy == ConflictStrategy.FAIL)
            throw new IllegalArgumentException("Local Resource URI conflict: " + uri);
        if (existing != null && strategy == ConflictStrategy.RENAME) {
            throw new IllegalArgumentException("Local Resource URI conflicts cannot be safely auto-renamed: " + uri);
        }
        String ownerId = principal.subject();
        PermissionPolicy.requireForTarget(
                principal,
                existing == null ? "resources.create" : "resources.update",
                Visibility.PRIVATE,
                null,
                ownerId);
        if (existing != null
                && !PermissionPolicy.can(
                        principal, "resources.update", existing.visibility(), existing.teamId(), existing.ownerId())) {
            throw new SecurityException("No permission to update existing local Resource: " + uri);
        }
        JsonNode tags = item.get("tags");
        if ((tags == null || tags.isNull()) && existing != null) tags = existing.tags();
        if (tags == null || tags.isNull()) tags = JSON.createArrayNode();
        if (!tags.isArray()) throw new IllegalArgumentException("tags must be an array");
        long now = System.currentTimeMillis();
        boolean enabled = booleanValue(item, existing == null || existing.enabled(), "enabled", "is_active");
        if (existing == null) {
            LocalResourceRecord candidate = new LocalResourceRecord(
                    importLocalId(item, LocalKind.RESOURCE),
                    uri,
                    requiredText(item, "name"),
                    nullableText(item, "description"),
                    firstText(item, "mime_type", "mimeType"),
                    nullableText(item, "content"),
                    tags.deepCopy(),
                    enabled,
                    Visibility.PRIVATE,
                    null,
                    ownerId,
                    now,
                    now,
                    0L);
            boolean transactionalNotification =
                    changes != null && localCatalog.supportsTransactionalResourceNotifications();
            LocalResourceRecord written = transactionalNotification
                    ? localCatalog.createResourceAndEnqueueNotification(candidate)
                    : localCatalog.createResource(candidate);
            if (!transactionalNotification) publishLocalResourceBestEffort(written, warnings);
            return new LocalApply(written.id(), ApplyAction.CREATED);
        }
        LocalResourceRecord candidate = new LocalResourceRecord(
                existing.id(),
                uri,
                item.has("name") ? requiredText(item, "name") : existing.name(),
                item.has("description") ? nullableText(item, "description") : existing.description(),
                hasAny(item, "mime_type", "mimeType") ? firstText(item, "mime_type", "mimeType") : existing.mimeType(),
                item.has("content") ? nullableText(item, "content") : existing.content(),
                tags.deepCopy(),
                enabled,
                Visibility.PRIVATE,
                null,
                ownerId,
                existing.createdAt(),
                now,
                existing.version());
        boolean transactionalNotification =
                changes != null && localCatalog.supportsTransactionalResourceNotifications();
        LocalResourceRecord written = transactionalNotification
                ? localCatalog.updateResourceAndEnqueueNotification(candidate, existing.version())
                : localCatalog.updateResource(candidate, existing.version());
        if (!transactionalNotification) {
            if (notificationScopeChanged(
                    existing.visibility(),
                    existing.teamId(),
                    existing.ownerId(),
                    written.visibility(),
                    written.teamId(),
                    written.ownerId())) {
                publishLocalResourceBestEffort(existing, warnings);
            }
            publishLocalResourceBestEffort(written, warnings);
        }
        return new LocalApply(written.id(), ApplyAction.UPDATED);
    }

    private LocalApply applyLocalPrompt(
            Principal principal, JsonNode item, ConflictStrategy strategy, List<String> warnings) throws Exception {
        requireLocalCatalog();
        String sourceName = requiredText(item, "name");
        LocalPromptRecord existing = localCatalog.findPromptByName(sourceName).orElse(null);
        if (existing != null && strategy == ConflictStrategy.SKIP)
            return new LocalApply(existing.id(), ApplyAction.SKIPPED);
        if (existing != null && strategy == ConflictStrategy.FAIL)
            throw new IllegalArgumentException("Local Prompt name conflict: " + sourceName);
        String name = sourceName;
        if (existing != null && strategy == ConflictStrategy.RENAME) {
            name = uniqueLocalPromptName(sourceName);
            existing = null;
            warnings.add("Renamed local Prompt " + sourceName + " to " + name);
        }
        String ownerId = principal.subject();
        PermissionPolicy.requireForTarget(
                principal, existing == null ? "prompts.create" : "prompts.update", Visibility.PRIVATE, null, ownerId);
        if (existing != null
                && !PermissionPolicy.can(
                        principal, "prompts.update", existing.visibility(), existing.teamId(), existing.ownerId())) {
            throw new SecurityException("No permission to update existing local Prompt: " + sourceName);
        }
        JsonNode arguments = item.get("arguments");
        if ((arguments == null || arguments.isNull()) && item.has("input_schema")) arguments = item.get("input_schema");
        if ((arguments == null || arguments.isNull()) && existing != null) arguments = existing.arguments();
        if (arguments == null || arguments.isNull()) arguments = JSON.createArrayNode();
        JsonNode tags = item.get("tags");
        if ((tags == null || tags.isNull()) && existing != null) tags = existing.tags();
        if (tags == null || tags.isNull()) tags = JSON.createArrayNode();
        if (!tags.isArray()) throw new IllegalArgumentException("tags must be an array");
        long now = System.currentTimeMillis();
        boolean enabled = booleanValue(item, existing == null || existing.enabled(), "enabled", "is_active");
        if (existing == null) {
            LocalPromptRecord candidate = new LocalPromptRecord(
                    importLocalId(item, LocalKind.PROMPT),
                    name,
                    firstText(item, "display_name", "displayName"),
                    nullableText(item, "description"),
                    requiredText(item, "template"),
                    arguments.deepCopy(),
                    tags.deepCopy(),
                    enabled,
                    Visibility.PRIVATE,
                    null,
                    ownerId,
                    now,
                    now,
                    0L);
            boolean transactionalNotification =
                    changes != null && localCatalog.supportsTransactionalPromptNotifications();
            LocalPromptRecord written = transactionalNotification
                    ? localCatalog.createPromptAndEnqueueNotification(candidate)
                    : localCatalog.createPrompt(candidate);
            if (!transactionalNotification) publishLocalPromptBestEffort(written, warnings);
            return new LocalApply(written.id(), ApplyAction.CREATED);
        }
        LocalPromptRecord candidate = new LocalPromptRecord(
                existing.id(),
                name,
                hasAny(item, "display_name", "displayName")
                        ? firstText(item, "display_name", "displayName")
                        : existing.displayName(),
                item.has("description") ? nullableText(item, "description") : existing.description(),
                item.has("template") ? requiredText(item, "template") : existing.template(),
                arguments.deepCopy(),
                tags.deepCopy(),
                enabled,
                Visibility.PRIVATE,
                null,
                ownerId,
                existing.createdAt(),
                now,
                existing.version());
        boolean transactionalNotification = changes != null && localCatalog.supportsTransactionalPromptNotifications();
        LocalPromptRecord written = transactionalNotification
                ? localCatalog.updatePromptAndEnqueueNotification(candidate, existing.version())
                : localCatalog.updatePrompt(candidate, existing.version());
        if (!transactionalNotification) {
            if (notificationScopeChanged(
                    existing.visibility(),
                    existing.teamId(),
                    existing.ownerId(),
                    written.visibility(),
                    written.teamId(),
                    written.ownerId())) {
                publishLocalPromptBestEffort(existing, warnings);
            }
            publishLocalPromptBestEffort(written, warnings);
        }
        return new LocalApply(written.id(), ApplyAction.UPDATED);
    }

    private A2AApply applyA2AAgent(Principal principal, JsonNode item, ConflictStrategy strategy, List<String> warnings)
            throws Exception {
        requireA2AStore();
        String sourceName = requiredText(item, "name");
        A2AAgentRecord existing = a2aAgents.findByName(sourceName).orElse(null);
        if (existing != null && strategy == ConflictStrategy.SKIP)
            return new A2AApply(existing.id(), ApplyAction.SKIPPED);
        if (existing != null && strategy == ConflictStrategy.FAIL)
            throw new IllegalArgumentException("A2A Agent name conflict: " + sourceName);
        String name = sourceName;
        if (existing != null && strategy == ConflictStrategy.RENAME) {
            name = uniqueA2AName(sourceName);
            existing = null;
            warnings.add("Renamed A2A Agent " + sourceName + " to " + name);
        }
        String ownerId = principal.subject();
        PermissionPolicy.requireForTarget(
                principal, existing == null ? "a2a.create" : "a2a.update", Visibility.PRIVATE, null, ownerId);
        if (existing != null
                && !PermissionPolicy.can(
                        principal, "a2a.update", existing.visibility(), existing.teamId(), existing.ownerId())) {
            throw new SecurityException("No permission to update existing A2A Agent: " + sourceName);
        }
        validateA2AItem(item, null);
        A2ASecret secret = decodeA2ASecrets(item);
        String authType = text(item, "auth_type", existing == null ? null : existing.authType());
        JsonNode authConfig = secret.present() ? secret.authConfig() : existing == null ? null : existing.authConfig();
        List<String> passthrough = stringList(
                item.get("passthrough_headers"), existing == null ? List.of() : existing.passthroughHeaders());
        List<String> tags = stringList(item.get("tags"), existing == null ? List.of() : existing.tags());
        Long timeout =
                nullableLong(item.get("timeout_ms"), existing == null ? null : existing.timeoutMs(), "timeout_ms");
        boolean enabled = booleanValue(item, existing == null || existing.enabled(), "enabled", "is_active");
        long now = System.currentTimeMillis();
        if (existing == null) {
            A2AAgentRecord created = new A2AAgentRecord(
                    importA2AId(item),
                    name,
                    requiredText(item, "endpoint_url"),
                    text(item, "agent_type", "jsonrpc"),
                    text(item, "protocol_version", "1.0"),
                    nullableText(item, "description"),
                    passthrough,
                    authType,
                    copyOrNull(authConfig),
                    tags,
                    timeout,
                    enabled,
                    Visibility.PRIVATE,
                    null,
                    ownerId,
                    now,
                    now,
                    0L);
            boolean transactionalNotification = changes != null && a2aAgents.supportsTransactionalNotifications();
            A2AAgentRecord written = transactionalNotification
                    ? a2aAgents.createAndEnqueueNotification(created)
                    : a2aAgents.create(created);
            if (!transactionalNotification) publishA2ABestEffort(written, warnings);
            return new A2AApply(written.id(), ApplyAction.CREATED);
        }
        A2AAgentRecord update = new A2AAgentRecord(
                existing.id(),
                name,
                item.has("endpoint_url") ? requiredText(item, "endpoint_url") : existing.endpointUrl(),
                item.has("agent_type") ? text(item, "agent_type", "jsonrpc") : existing.agentType(),
                item.has("protocol_version") ? text(item, "protocol_version", "1.0") : existing.protocolVersion(),
                item.has("description") ? nullableText(item, "description") : existing.description(),
                passthrough,
                authType,
                copyOrNull(authConfig),
                tags,
                timeout,
                enabled,
                Visibility.PRIVATE,
                null,
                ownerId,
                existing.createdAt(),
                now,
                existing.version());
        boolean transactionalNotification = changes != null && a2aAgents.supportsTransactionalNotifications();
        A2AAgentRecord written = transactionalNotification
                ? a2aAgents.updateAndEnqueueNotification(update, existing.version())
                : a2aAgents.update(update, existing.version());
        if (!transactionalNotification) {
            if (notificationScopeChanged(
                    existing.visibility(),
                    existing.teamId(),
                    existing.ownerId(),
                    written.visibility(),
                    written.teamId(),
                    written.ownerId())) {
                publishA2ABestEffort(existing, warnings);
            }
            publishA2ABestEffort(written, warnings);
        }
        return new A2AApply(written.id(), ApplyAction.UPDATED);
    }

    private GrpcApply applyGrpcService(
            Principal principal, JsonNode item, ConflictStrategy strategy, List<String> warnings) throws Exception {
        requireGrpcStore();
        String sourceName = requiredText(item, "name");
        GrpcServiceRecord existing = grpcServices.findByName(sourceName).orElse(null);
        if (existing != null && strategy == ConflictStrategy.SKIP)
            return new GrpcApply(existing.id(), ApplyAction.SKIPPED);
        if (existing != null && strategy == ConflictStrategy.FAIL)
            throw new IllegalArgumentException("gRPC Service name conflict: " + sourceName);
        String name = sourceName;
        if (existing != null && strategy == ConflictStrategy.RENAME) {
            name = uniqueGrpcName(sourceName);
            existing = null;
            warnings.add("Renamed gRPC Service " + sourceName + " to " + name);
        }
        String ownerId = principal.subject();
        PermissionPolicy.requireForTarget(
                principal, existing == null ? "grpc.create" : "grpc.update", Visibility.PRIVATE, null, ownerId);
        if (existing != null
                && !PermissionPolicy.can(
                        principal, "grpc.update", existing.visibility(), existing.teamId(), existing.ownerId())) {
            throw new SecurityException("No permission to update existing gRPC Service: " + sourceName);
        }
        validateGrpcItem(item, null);
        GrpcTarget target = validateGrpcTarget(
                item.has("target")
                        ? requiredText(item, "target")
                        : existing == null ? requiredText(item, "target") : existing.target());
        JsonNode metadata = decodeGrpcMetadata(item, existing == null ? null : existing.grpcMetadata());
        List<String> tags = grpcTags(item.get("tags"), existing == null ? List.of() : existing.tags());
        Long timeout = grpcBoundedLong(
                item.get("timeout_ms"),
                existing == null ? 30_000L : existing.timeoutMs(),
                "timeout_ms",
                5L * 60 * 1000);
        Long maxMessage = grpcBoundedLong(
                item.get("max_message_bytes"),
                existing == null ? 4L * 1024 * 1024 : existing.maxMessageBytes(),
                "max_message_bytes",
                64L * 1024 * 1024);
        boolean reflectionEnabled =
                booleanValue(item, existing == null || existing.reflectionEnabled(), "reflection_enabled");
        boolean tlsEnabled = booleanValue(item, existing != null && existing.tlsEnabled(), "tls_enabled");
        boolean enabled = booleanValue(item, existing == null || existing.enabled(), "enabled", "is_active");
        String description = item.has("description")
                ? nullableText(item, "description")
                : existing == null ? null : existing.description();
        String cert = item.has("tls_cert_path")
                ? nullableText(item, "tls_cert_path")
                : existing == null ? null : existing.tlsCertPath();
        String key = item.has("tls_key_path")
                ? nullableText(item, "tls_key_path")
                : existing == null ? null : existing.tlsKeyPath();
        long now = System.currentTimeMillis();
        GrpcServiceRecord candidate = existing == null
                ? new GrpcServiceRecord(
                        importGrpcId(item),
                        name,
                        target.authority(),
                        description,
                        reflectionEnabled,
                        tlsEnabled,
                        cert,
                        key,
                        copyOrNull(metadata),
                        tags,
                        timeout,
                        maxMessage,
                        enabled,
                        Visibility.PRIVATE,
                        null,
                        ownerId,
                        now,
                        now,
                        0L)
                : new GrpcServiceRecord(
                        existing.id(),
                        name,
                        target.authority(),
                        description,
                        reflectionEnabled,
                        tlsEnabled,
                        cert,
                        key,
                        copyOrNull(metadata),
                        tags,
                        timeout,
                        maxMessage,
                        enabled,
                        Visibility.PRIVATE,
                        null,
                        ownerId,
                        existing.createdAt(),
                        now,
                        existing.version());
        boolean transactionalNotification = changes != null && grpcServices.supportsTransactionalNotifications();
        GrpcServiceRecord written;
        if (existing == null) {
            written = transactionalNotification
                    ? grpcServices.createAndEnqueueNotification(candidate)
                    : grpcServices.create(candidate);
        } else {
            written = transactionalNotification
                    ? grpcServices.updateAndEnqueueNotification(candidate, existing.version())
                    : grpcServices.update(candidate, existing.version());
        }
        if (grpcReflection != null) grpcReflection.refreshBestEffort(written);
        if (!transactionalNotification) {
            if (existing != null
                    && notificationScopeChanged(
                            existing.visibility(),
                            existing.teamId(),
                            existing.ownerId(),
                            written.visibility(),
                            written.teamId(),
                            written.ownerId())) {
                publishGrpcBestEffort(existing, warnings);
            }
            publishGrpcBestEffort(written, warnings);
        }
        return new GrpcApply(written.id(), existing == null ? ApplyAction.CREATED : ApplyAction.UPDATED);
    }

    private ServerApply applyServer(
            Principal principal,
            JsonNode item,
            ConflictStrategy strategy,
            Map<String, GatewayRecord> importedGateways,
            Set<String> selectedGatewaySources,
            Map<String, String> importedLocalTools,
            Set<String> selectedLocalToolSources,
            Map<String, String> importedLocalResources,
            Set<String> selectedLocalResourceSources,
            Map<String, String> importedLocalPrompts,
            Set<String> selectedLocalPromptSources,
            Map<String, String> importedA2AAgents,
            Set<String> selectedA2ASources,
            Map<String, String> importedGrpcServices,
            Set<String> selectedGrpcSources,
            List<String> warnings)
            throws Exception {
        String sourceName = requiredText(item, "name");
        String ownerId = principal.subject();
        ServerRecord existing = conflictingPrivateServer(sourceName, ownerId);
        if (existing != null && strategy == ConflictStrategy.SKIP)
            return new ServerApply(existing, ApplyAction.SKIPPED, null);
        if (existing != null && strategy == ConflictStrategy.FAIL)
            throw new IllegalArgumentException("Server name conflict: " + sourceName);
        String name = sourceName;
        String renamedFrom = null;
        if (existing != null && strategy == ConflictStrategy.RENAME) {
            renamedFrom = sourceName;
            name = uniqueServerName(sourceName, ownerId);
            existing = null;
        }
        Set<String> tools = resolveAssociations(
                item, "tools", importedGateways, selectedGatewaySources, importedLocalTools, selectedLocalToolSources);
        Set<String> resources = resolveAssociations(
                item,
                "resources",
                importedGateways,
                selectedGatewaySources,
                importedLocalResources,
                selectedLocalResourceSources);
        Set<String> prompts = resolveAssociations(
                item,
                "prompts",
                importedGateways,
                selectedGatewaySources,
                importedLocalPrompts,
                selectedLocalPromptSources);
        Set<String> agents = resolveA2AAssociations(item, importedA2AAgents, selectedA2ASources);
        Set<String> grpc = resolveGrpcAssociations(item, importedGrpcServices, selectedGrpcSources);
        if (item.get("clever_associations") == null) {
            tools = idSet(first(item, "associated_tools", "tool_ids"), tools);
            resources = idSet(item.get("associated_resources"), resources);
            prompts = idSet(item.get("associated_prompts"), prompts);
            agents = idSet(item.get("associated_a2a_agents"), agents);
            grpc = idSet(item.get("associated_grpc_services"), grpc);
        }
        long now = System.currentTimeMillis();
        List<String> tags = stringList(item.get("tags"), existing == null ? List.of() : existing.tags());
        boolean enabled = booleanValue(item, existing == null ? true : existing.enabled(), "enabled", "is_active");
        if (existing == null) {
            String id = importServerId(item);
            ServerRecord candidate = new ServerRecord(
                    id,
                    name,
                    nullableText(item, "description"),
                    nullableText(item, "icon"),
                    tags,
                    enabled,
                    Visibility.PRIVATE,
                    null,
                    ownerId,
                    tools,
                    resources,
                    prompts,
                    agents,
                    grpc,
                    now,
                    now,
                    0);
            return new ServerApply(serverRegistry.create(candidate, principal), ApplyAction.CREATED, renamedFrom);
        }
        ServerRecord candidate = new ServerRecord(
                existing.id(),
                name,
                item.has("description") ? nullableText(item, "description") : existing.description(),
                item.has("icon") ? nullableText(item, "icon") : existing.icon(),
                tags,
                enabled,
                Visibility.PRIVATE,
                null,
                ownerId,
                tools,
                resources,
                prompts,
                agents,
                grpc,
                existing.createdAt(),
                now,
                existing.version());
        ServerRecord updated = serverRegistry.update(candidate, principal);
        if (!servers.supportsTransactionalNotificationOutbox()) {
            publishServerImpactBestEffort(existing, updated, warnings);
        }
        return new ServerApply(updated, ApplyAction.UPDATED, renamedFrom);
    }

    private ApplyAction applyRoot(JsonNode item, ConflictStrategy strategy) {
        String uri = requiredText(item, "uri");
        String name = nullableText(item, "name");
        var canonical = roots.validate(uri, name);
        boolean exists = roots.list().stream().anyMatch(root -> root.uri().equals(canonical.uri()));
        if (!exists) {
            roots.add(canonical.uri(), canonical.name());
            return ApplyAction.CREATED;
        }
        return switch (strategy) {
            case SKIP -> ApplyAction.SKIPPED;
            case FAIL -> throw new IllegalArgumentException("Root URI conflict: " + canonical.uri());
            case RENAME -> throw new IllegalArgumentException("Root URIs cannot be renamed during import");
            case UPDATE -> {
                roots.update(canonical.uri(), canonical.name());
                yield ApplyAction.UPDATED;
            }
        };
    }

    private SecretMaterial decodeGatewaySecrets(JsonNode item) throws Exception {
        JsonNode envelope = item.get("clever_secret_envelope");
        JsonNode authValue = item.get("auth_value");
        if ((envelope == null || envelope.isNull()) && (authValue == null || authValue.isNull())) {
            if (item.has("oauth_config") && !item.path("oauth_config").isEmpty()) {
                throw new IllegalArgumentException("OAuth import requires an encrypted Clever secret envelope");
            }
            return new SecretMaterial(Map.of(), null, false);
        }
        ConfigurationExportCrypto crypto = sourceCrypto();
        Map<String, String> headers = new LinkedHashMap<>();
        JsonNode oauth = null;
        if (envelope != null && !envelope.isNull()) {
            JsonNode decoded = JSON.readTree(crypto.decrypt(envelope.asText()));
            JsonNode rawHeaders = decoded.get("add_headers");
            if (rawHeaders != null) headers.putAll(stringMap(rawHeaders));
            JsonNode rawOauth = decoded.get("oauth_config");
            if (rawOauth != null && !rawOauth.isNull()) oauth = rawOauth.deepCopy();
        } else if (authValue != null && !authValue.isNull()) {
            headers.putAll(stringMap(JSON.readTree(crypto.decrypt(authValue.asText()))));
        }
        return new SecretMaterial(Map.copyOf(headers), oauth, true);
    }

    private Set<String> resolveAssociations(
            JsonNode server,
            String type,
            Map<String, GatewayRecord> importedGateways,
            Set<String> selectedGatewaySources,
            Map<String, String> importedLocalEntities,
            Set<String> selectedLocalSources)
            throws Exception {
        JsonNode root = server.get("clever_associations");
        if (root == null || !root.isObject()) return Set.of();
        JsonNode values = root.get(type);
        if (values == null || !values.isArray()) return Set.of();
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (JsonNode descriptor : values) {
            String provider = nullableText(descriptor, "provider");
            String gatewayName = nullableText(descriptor, "gateway_name");
            String gatewayIdHint = nullableText(descriptor, "gateway_id");
            boolean local = "local".equalsIgnoreCase(provider)
                    || (provider == null && gatewayName == null && gatewayIdHint == null);
            if (local) {
                ids.add(resolveLocalAssociation(type, descriptor, importedLocalEntities, selectedLocalSources));
                continue;
            }
            if (provider != null && !Set.of("gateway", "federated").contains(provider.toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException("Unknown association provider: " + provider);
            }
            GatewayRecord gateway = gatewayName == null ? null : importedGateways.get(gatewayName);
            if (gateway == null && gatewayName != null && selectedGatewaySources.contains(gatewayName)) {
                throw new IllegalArgumentException(
                        "Selected Gateway dependency did not apply successfully: " + gatewayName);
            }
            if (gateway == null && gatewayName != null)
                gateway = registry.listGateways().stream()
                        .filter(g -> g.name().equals(gatewayName))
                        .findFirst()
                        .orElse(null);
            String gatewayId = gateway == null ? gatewayIdHint : gateway.id();
            if (gatewayId == null) throw new IllegalArgumentException("Association has no resolvable Gateway");
            String displayGateway = gatewayName == null ? gatewayId : gatewayName;
            switch (type) {
                case "tools" -> {
                    String name = requiredText(descriptor, "name");
                    ToolRecord item = registry.findToolsByName(name).stream()
                            .filter(v -> gatewayId.equals(v.gatewayId()))
                            .findFirst()
                            .orElseThrow(() -> new IllegalArgumentException(
                                    "Tool not found after Gateway refresh: " + displayGateway + "/" + name));
                    ids.add(item.id());
                }
                case "resources" -> {
                    String uri = requiredText(descriptor, "uri");
                    ResourceRecord item = registry.findResourcesByUri(uri).stream()
                            .filter(v -> gatewayId.equals(v.gatewayId()))
                            .findFirst()
                            .orElseThrow(() -> new IllegalArgumentException(
                                    "Resource not found after Gateway refresh: " + displayGateway + "/" + uri));
                    ids.add(item.id());
                }
                case "prompts" -> {
                    String name = requiredText(descriptor, "name");
                    PromptRecord item = registry.findPromptsByName(name).stream()
                            .filter(v -> gatewayId.equals(v.gatewayId()))
                            .findFirst()
                            .orElseThrow(() -> new IllegalArgumentException(
                                    "Prompt not found after Gateway refresh: " + displayGateway + "/" + name));
                    ids.add(item.id());
                }
                default -> throw new IllegalArgumentException("Unknown association type: " + type);
            }
        }
        return Set.copyOf(ids);
    }

    private String resolveLocalAssociation(
            String type,
            JsonNode descriptor,
            Map<String, String> importedLocalEntities,
            Set<String> selectedLocalSources)
            throws Exception {
        requireLocalCatalog();
        String key =
                switch (type) {
                    case "tools", "prompts" -> requiredText(descriptor, "name");
                    case "resources" -> requiredText(descriptor, "uri");
                    default -> throw new IllegalArgumentException("Unknown association type: " + type);
                };
        String importedId = importedLocalEntities.get(key);
        if (importedId != null) return importedId;
        if (selectedLocalSources.contains(key)) {
            throw new IllegalArgumentException(
                    "Selected local " + type + " dependency did not apply successfully: " + key);
        }
        return switch (type) {
            case "tools" ->
                localCatalog
                        .findToolByName(key)
                        .orElseThrow(
                                () -> new IllegalArgumentException("Local Tool not found before Server import: " + key))
                        .id();
            case "resources" ->
                localCatalog
                        .findResourceByUri(key)
                        .orElseThrow(() ->
                                new IllegalArgumentException("Local Resource not found before Server import: " + key))
                        .id();
            case "prompts" ->
                localCatalog
                        .findPromptByName(key)
                        .orElseThrow(() ->
                                new IllegalArgumentException("Local Prompt not found before Server import: " + key))
                        .id();
            default -> throw new IllegalArgumentException("Unknown association type: " + type);
        };
    }

    private Set<String> resolveA2AAssociations(
            JsonNode server, Map<String, String> importedA2AAgents, Set<String> selectedA2ASources) throws Exception {
        JsonNode root = server.get("clever_associations");
        if (root == null || !root.isObject()) return Set.of();
        JsonNode values = root.get("a2a_agents");
        if (values == null || !values.isArray() || values.isEmpty()) return Set.of();
        requireA2AStore();
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (JsonNode descriptor : values) {
            String provider = nullableText(descriptor, "provider");
            if (provider != null && !"a2a".equalsIgnoreCase(provider)) {
                throw new IllegalArgumentException("Unknown A2A association provider: " + provider);
            }
            String name = requiredText(descriptor, "name");
            String importedId = importedA2AAgents.get(name);
            if (importedId != null) {
                ids.add(importedId);
                continue;
            }
            if (selectedA2ASources.contains(name)) {
                throw new IllegalArgumentException("Selected A2A Agent dependency did not apply successfully: " + name);
            }
            ids.add(a2aAgents
                    .findByName(name)
                    .orElseThrow(
                            () -> new IllegalArgumentException("A2A Agent not found before Server import: " + name))
                    .id());
        }
        return Set.copyOf(ids);
    }

    private Set<String> resolveGrpcAssociations(
            JsonNode server, Map<String, String> importedGrpcServices, Set<String> selectedGrpcSources)
            throws Exception {
        JsonNode root = server.get("clever_associations");
        if (root == null || !root.isObject()) return Set.of();
        JsonNode values = root.get("grpc_services");
        if (values == null || !values.isArray() || values.isEmpty()) return Set.of();
        requireGrpcStore();
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (JsonNode descriptor : values) {
            String provider = nullableText(descriptor, "provider");
            if (provider != null && !"grpc".equalsIgnoreCase(provider)) {
                throw new IllegalArgumentException("Unknown gRPC association provider: " + provider);
            }
            String name = requiredText(descriptor, "name");
            String importedId = importedGrpcServices.get(name);
            if (importedId != null) {
                ids.add(importedId);
                continue;
            }
            if (selectedGrpcSources.contains(name)) {
                throw new IllegalArgumentException(
                        "Selected gRPC Service dependency did not apply successfully: " + name);
            }
            ids.add(grpcServices
                    .findByName(name)
                    .orElseThrow(
                            () -> new IllegalArgumentException("gRPC Service not found before Server import: " + name))
                    .id());
        }
        return Set.copyOf(ids);
    }

    private ServerRecord conflictingPrivateServer(String name, String ownerId) throws Exception {
        for (ServerRecord server : servers.list()) {
            if (!server.name().equals(name)) continue;
            if (server.visibility() == Visibility.PUBLIC) return server;
            if (server.visibility() == Visibility.PRIVATE && java.util.Objects.equals(server.ownerId(), ownerId))
                return server;
        }
        return null;
    }

    private void requireLocalCatalog() {
        if (localCatalog == null)
            throw new IllegalStateException("Active storage backend does not provide LocalCatalogStore");
    }

    private void requireA2AStore() {
        if (a2aAgents == null) throw new IllegalStateException("Active storage backend does not provide A2AAgentStore");
    }

    private void requireGrpcStore() {
        if (grpcServices == null)
            throw new IllegalStateException("Active storage backend does not provide GrpcServiceStore");
    }

    private String uniqueGrpcName(String base) throws Exception {
        requireGrpcStore();
        Set<String> names = grpcServices.list(true).stream()
                .map(GrpcServiceRecord::name)
                .collect(java.util.stream.Collectors.toSet());
        return uniqueName(base, names);
    }

    private String importGrpcId(JsonNode item) throws Exception {
        requireGrpcStore();
        String raw = nullableText(item, "id");
        if (raw != null) {
            try {
                String id = java.util.UUID.fromString(raw).toString();
                if (grpcServices.get(id).isEmpty()) return id;
            } catch (IllegalArgumentException ignored) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:2384",
                        ignored);
            }
        }
        return java.util.UUID.randomUUID().toString();
    }

    private String uniqueA2AName(String base) throws Exception {
        requireA2AStore();
        Set<String> names =
                a2aAgents.list(true).stream().map(A2AAgentRecord::name).collect(java.util.stream.Collectors.toSet());
        return uniqueName(base, names);
    }

    private String importA2AId(JsonNode item) throws Exception {
        requireA2AStore();
        String raw = nullableText(item, "id");
        if (raw != null) {
            try {
                String id = java.util.UUID.fromString(raw).toString();
                if (a2aAgents.get(id).isEmpty()) return id;
            } catch (IllegalArgumentException ignored) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:2407",
                        ignored);
            }
        }
        return java.util.UUID.randomUUID().toString();
    }

    private String uniqueLocalToolName(String base) throws Exception {
        Set<String> names = localCatalog.listTools(true).stream()
                .map(LocalToolRecord::name)
                .collect(java.util.stream.Collectors.toSet());
        return uniqueName(base, names);
    }

    private String uniqueLocalPromptName(String base) throws Exception {
        Set<String> names = localCatalog.listPrompts(true).stream()
                .map(LocalPromptRecord::name)
                .collect(java.util.stream.Collectors.toSet());
        return uniqueName(base, names);
    }

    private String importLocalId(JsonNode item, LocalKind kind) throws Exception {
        String raw = nullableText(item, "id");
        if (raw != null) {
            try {
                String id = java.util.UUID.fromString(raw).toString();
                boolean absent =
                        switch (kind) {
                            case TOOL -> localCatalog.getTool(id).isEmpty();
                            case RESOURCE -> localCatalog.getResource(id).isEmpty();
                            case PROMPT -> localCatalog.getPrompt(id).isEmpty();
                        };
                if (absent) return id;
            } catch (IllegalArgumentException ignored) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:2442",
                        ignored);
            }
        }
        return java.util.UUID.randomUUID().toString();
    }

    private void validateLocalToolSecretEnvelope(JsonNode item, String rekeySecret) throws Exception {
        validateSecretEnvelope(item, rekeySecret);
        JsonNode rawAuth = item.get("auth_config");
        if (rawAuth != null
                && !rawAuth.isNull()
                && !rawAuth.isEmpty()
                && (item.get("clever_secret_envelope") == null
                        || item.path("clever_secret_envelope").isNull())) {
            throw new IllegalArgumentException(
                    "Local Tool auth_config must be carried in an encrypted Clever secret envelope");
        }
    }

    private LocalToolSecret decodeLocalToolSecrets(JsonNode item) throws Exception {
        JsonNode envelope = item.get("clever_secret_envelope");
        JsonNode authValue = item.get("auth_value");
        JsonNode headers = item.get("headers"); // ContextForge-compatible plaintext non-envelope imports.
        JsonNode authConfig = null;
        boolean present = headers != null && !headers.isNull();
        if (headers != null && !headers.isNull() && !headers.isObject())
            throw new IllegalArgumentException("headers must be an object");
        if (envelope != null && !envelope.isNull()) {
            JsonNode decoded = JSON.readTree(sourceCrypto().decrypt(envelope.asText()));
            if (!decoded.isObject())
                throw new IllegalArgumentException("clever_secret_envelope does not contain a JSON object");
            JsonNode protectedHeaders = decoded.get("headers");
            if (protectedHeaders != null && !protectedHeaders.isNull()) {
                if (!protectedHeaders.isObject())
                    throw new IllegalArgumentException("Encrypted headers must be an object");
                headers = protectedHeaders;
                present = true;
            }
            JsonNode protectedAuth = decoded.get("auth_config");
            if (protectedAuth != null && !protectedAuth.isNull()) {
                authConfig = protectedAuth;
                present = true;
            }
        } else if (authValue != null && !authValue.isNull()) {
            authConfig = JSON.readTree(sourceCrypto().decrypt(authValue.asText()));
            if (!authConfig.isObject()) throw new IllegalArgumentException("auth_value does not contain a JSON object");
            present = true;
        }
        return new LocalToolSecret(copyOrNull(headers), copyOrNull(authConfig), present);
    }

    private static JsonNode copyOrNull(JsonNode value) {
        return value == null || value.isNull() ? null : value.deepCopy();
    }

    private static boolean hasAny(JsonNode item, String... fields) {
        for (String field : fields) if (item.has(field)) return true;
        return false;
    }

    private static String firstText(JsonNode item, String first, String second) {
        JsonNode node = first(item, first, second);
        if (node == null || node.isNull()) return null;
        if (!node.isTextual()) throw new IllegalArgumentException(first + "/" + second + " must be a string");
        return node.asText();
    }

    private static Integer nullableInt(JsonNode node, Integer fallback, String field) {
        if (node == null || node.isNull()) return fallback;
        if (!node.canConvertToInt()) throw new IllegalArgumentException(field + " must be an integer");
        return node.asInt();
    }

    private static Long nullableLong(JsonNode node, Long fallback, String field) {
        if (node == null || node.isNull()) return fallback;
        if (!node.isIntegralNumber()) throw new IllegalArgumentException(field + " must be an integer");
        return node.asLong();
    }

    private static JsonNode jsonObjectValue(JsonNode node, JsonNode fallback, String field) {
        JsonNode value = node == null || node.isNull() ? fallback : node;
        if (value == null || value.isNull()) return JSON.createObjectNode();
        if (!value.isObject()) throw new IllegalArgumentException(field + " must be an object");
        return value.deepCopy();
    }

    private static JsonNode jsonArrayValue(JsonNode node, JsonNode fallback, String field) {
        JsonNode value = node == null || node.isNull() ? fallback : node;
        if (value == null || value.isNull()) return JSON.createArrayNode();
        if (!value.isArray()) throw new IllegalArgumentException(field + " must be an array");
        return value.deepCopy();
    }

    private static void validateRestPassthrough(
            String url,
            String baseUrl,
            String pathTemplate,
            JsonNode queryMapping,
            JsonNode headerMapping,
            JsonNode cookieMapping,
            String bodyMode,
            String bodyArgument,
            String bodyContentType,
            JsonNode allowlist,
            JsonNode pluginChainPre,
            JsonNode pluginChainPost,
            Long timeoutMs) {
        validateHttpUrl("url", url);
        if (baseUrl != null) validateHttpUrl("base_url", baseUrl);
        if (pathTemplate != null && !pathTemplate.startsWith("/")) {
            throw new IllegalArgumentException("path_template must start with '/'");
        }
        validateParameterMapping(
                "query_mapping",
                queryMapping,
                java.util.Set.of("form", "spaceDelimited", "pipeDelimited", "deepObject"));
        validateParameterMapping("header_mapping", headerMapping, java.util.Set.of("simple"));
        validateParameterMapping("cookie_mapping", cookieMapping, java.util.Set.of("form"));
        if (bodyMode != null
                && !Set.of(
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
                        .contains(bodyMode.toLowerCase(Locale.ROOT))) {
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
        if (pluginChainPre != null && !pluginChainPre.isEmpty()) {
            throw new IllegalArgumentException(
                    "plugin_chain_pre is not supported by Clever yet; import is rejected rather than silently bypassing policy");
        }
        if (pluginChainPost != null && !pluginChainPost.isEmpty()) {
            throw new IllegalArgumentException(
                    "plugin_chain_post is not supported by Clever yet; import is rejected rather than silently bypassing policy");
        }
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
                    "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:2604", e);
            if (e.getMessage() != null && e.getMessage().startsWith(field + " must")) throw e;
            throw new IllegalArgumentException(field + " must be an absolute http/https URL");
        }
    }

    private static void validateParameterMapping(String field, JsonNode mapping, Set<String> allowedStyles) {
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

    private static void validateStringArray(String field, JsonNode values) {
        if (values == null || values.isNull()) return;
        if (!values.isArray()) throw new IllegalArgumentException(field + " must be an array");
        for (JsonNode value : values) {
            if (!value.isTextual() || value.textValue().isBlank()) {
                throw new IllegalArgumentException(field + " must contain only non-empty strings");
            }
        }
    }

    private String uniqueGatewayName(String base) throws Exception {
        Set<String> names =
                registry.listGateways().stream().map(GatewayRecord::name).collect(java.util.stream.Collectors.toSet());
        return uniqueName(base, names);
    }

    private String uniqueServerName(String base, String ownerId) throws Exception {
        Set<String> names = new LinkedHashSet<>();
        for (ServerRecord server : servers.list()) {
            if (server.visibility() == Visibility.PUBLIC
                    || (server.visibility() == Visibility.PRIVATE
                            && java.util.Objects.equals(ownerId, server.ownerId()))) names.add(server.name());
        }
        return uniqueName(base, names);
    }

    private static String uniqueName(String base, Set<String> existing) {
        long suffix = System.currentTimeMillis();
        String candidate = base + "_imported_" + suffix;
        int i = 1;
        while (existing.contains(candidate)) candidate = base + "_imported_" + suffix + "_" + i++;
        return candidate;
    }

    private String importServerId(JsonNode item) throws Exception {
        String raw = nullableText(item, "id");
        if (raw != null) {
            try {
                String id = java.util.UUID.fromString(raw).toString();
                if (servers.get(id).isEmpty()) return id;
            } catch (IllegalArgumentException ignored) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:2682",
                        ignored);
            }
        }
        return java.util.UUID.randomUUID().toString();
    }

    private String importId(JsonNode item, CheckedLookup lookup) throws Exception {
        String raw = nullableText(item, "id");
        if (raw != null) {
            try {
                String id = java.util.UUID.fromString(raw).toString();
                if (lookup.get(id).isEmpty()) return id;
            } catch (IllegalArgumentException ignored) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:2697",
                        ignored);
            }
        }
        return java.util.UUID.randomUUID().toString();
    }

    private static JsonNode first(JsonNode node, String first, String second) {
        JsonNode value = node.get(first);
        return value == null || value.isNull() ? node.get(second) : value;
    }

    private static Set<String> idSet(JsonNode node, Set<String> fallback) {
        if (node == null || node.isNull()) return fallback;
        if (!node.isArray()) throw new IllegalArgumentException("Association IDs must be an array");
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (JsonNode value : node) {
            if (!value.isTextual()) throw new IllegalArgumentException("Association IDs must be strings");
            result.add(value.asText());
        }
        return Set.copyOf(result);
    }

    private static List<String> stringList(JsonNode node, List<String> fallback) {
        if (node == null || node.isNull()) return fallback;
        if (!node.isArray()) throw new IllegalArgumentException("Expected string array");
        List<String> result = new ArrayList<>();
        for (JsonNode value : node) {
            if (!value.isTextual()) throw new IllegalArgumentException("Expected string array");
            result.add(value.asText());
        }
        return List.copyOf(result);
    }

    private static Map<String, String> stringMap(JsonNode node) {
        if (node == null || !node.isObject())
            throw new IllegalArgumentException("Expected JSON object of string values");
        LinkedHashMap<String, String> result = new LinkedHashMap<>();
        node.properties().iterator().forEachRemaining(entry -> {
            if (!entry.getValue().isTextual())
                throw new IllegalArgumentException("Secret header values must be strings");
            result.put(entry.getKey(), entry.getValue().asText());
        });
        return Map.copyOf(result);
    }

    private static boolean booleanValue(JsonNode item, boolean fallback, String... fields) {
        for (String field : fields) {
            JsonNode value = item.get(field);
            if (value == null || value.isNull()) continue;
            if (!value.isBoolean()) throw new IllegalArgumentException(field + " must be a boolean");
            return value.asBoolean();
        }
        return fallback;
    }

    private void persistPlan(Principal principal, ConflictStrategy strategy, ImportPlan plan) throws Exception {
        if (statuses == null
                || principal.subject() == null
                || principal.subject().isBlank()) return;
        long now = System.currentTimeMillis();
        statuses.upsert(new ImportStatusRecord(
                plan.importId(),
                principal.subject(),
                plan.valid() ? "validated" : "failed",
                true,
                strategy.name().toLowerCase(Locale.ROOT),
                plan.total(),
                plan.processed(),
                0,
                0,
                plan.wouldSkip(),
                plan.valid() ? 0 : plan.errors().size(),
                plan.errors(),
                plan.warnings(),
                now,
                now,
                now));
    }

    private void persistProgressBestEffort(
            Principal principal,
            ConflictStrategy strategy,
            String importId,
            int total,
            int processed,
            int created,
            int updated,
            int skipped,
            int failed,
            List<String> errors,
            List<String> warnings,
            long startedAt) {
        persistApplyStatusBestEffort(
                principal,
                strategy,
                new ApplyResult(
                        importId,
                        "running",
                        total,
                        processed,
                        created,
                        updated,
                        skipped,
                        failed,
                        List.copyOf(errors),
                        List.copyOf(warnings)),
                startedAt,
                false,
                warnings);
    }

    private void persistApplyStatusBestEffort(
            Principal principal,
            ConflictStrategy strategy,
            ApplyResult result,
            long startedAt,
            boolean completed,
            List<String> warnings) {
        try {
            persistApplyStatus(principal, strategy, result, startedAt, completed);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:2820", e);
            if (warnings != null) warnings.add("Import status persistence failed: " + safeMessage(e));
        }
    }

    private void persistApplyStatus(
            Principal principal, ConflictStrategy strategy, ApplyResult result, long startedAt, boolean completed)
            throws Exception {
        if (statuses == null) return;
        long now = System.currentTimeMillis();
        statuses.upsert(new ImportStatusRecord(
                result.importId(),
                principal.subject(),
                result.status(),
                false,
                strategy.name().toLowerCase(Locale.ROOT),
                result.total(),
                result.processed(),
                result.created(),
                result.updated(),
                result.skipped(),
                result.failed(),
                result.errors(),
                result.warnings(),
                startedAt,
                now,
                completed ? now : null));
    }

    private void publishLocalToolBestEffort(LocalToolRecord tool, List<String> warnings) {
        if (changes == null) return;
        try {
            changes.localToolChanged(tool);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:2855", e);
            warnings.add("Local Tool change committed but list_changed publication failed for " + tool.name() + ": "
                    + safeMessage(e));
        }
    }

    private void publishLocalResourceBestEffort(LocalResourceRecord resource, List<String> warnings) {
        if (changes == null) return;
        try {
            changes.localResourceChanged(resource);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:2867", e);
            warnings.add("Local Resource change committed but list_changed publication failed for " + resource.uri()
                    + ": " + safeMessage(e));
        }
    }

    private void publishLocalPromptBestEffort(LocalPromptRecord prompt, List<String> warnings) {
        if (changes == null) return;
        try {
            changes.localPromptChanged(prompt);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:2879", e);
            warnings.add("Local Prompt change committed but list_changed publication failed for " + prompt.name() + ": "
                    + safeMessage(e));
        }
    }

    private void publishA2ABestEffort(A2AAgentRecord agent, List<String> warnings) {
        if (changes == null) return;
        try {
            changes.a2aAgentChanged(agent);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:2891", e);
            warnings.add("A2A Agent change committed but tools/list_changed publication failed for " + agent.name()
                    + ": " + safeMessage(e));
        }
    }

    private void publishGrpcBestEffort(GrpcServiceRecord service, List<String> warnings) {
        if (changes == null) return;
        try {
            changes.grpcServiceChanged(service);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:2903", e);
            warnings.add("gRPC Service change committed but tools/list_changed publication failed for " + service.name()
                    + ": " + safeMessage(e));
        }
    }

    private static boolean notificationScopeChanged(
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

    private void publishGatewayImpactBestEffort(
            GatewayRecord gateway, RegistryChangePublisher.GatewayImpact impact, List<String> warnings) {
        try {
            changes.publishGatewayImpact(gateway, impact);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:2927", e);
            warnings.add("Gateway change committed but list_changed publication failed for " + gateway.name() + ": "
                    + safeMessage(e));
        }
    }

    private void publishServerImpactBestEffort(ServerRecord before, ServerRecord after, List<String> warnings) {
        if (changes == null) return;
        boolean scopeChanged = before.enabled() != after.enabled()
                || before.visibility() != after.visibility()
                || !java.util.Objects.equals(before.teamId(), after.teamId())
                || !java.util.Objects.equals(before.ownerId(), after.ownerId());
        try {
            if (scopeChanged
                    || !before.toolIds().equals(after.toolIds())
                    || !before.a2aAgentIds().equals(after.a2aAgentIds())
                    || !before.grpcServiceIds().equals(after.grpcServiceIds())) changes.serverToolsChanged(after);
            if (scopeChanged || !before.resourceIds().equals(after.resourceIds()))
                changes.serverResourcesChanged(after);
            if (scopeChanged || !before.promptIds().equals(after.promptIds())) changes.serverPromptsChanged(after);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:2949", e);
            warnings.add("Server change committed but list_changed publication failed for " + after.name() + ": "
                    + safeMessage(e));
        }
    }

    private record PlanDelta(int processed, int creates, int updates, int skips, int conflicts) {}

    private enum LocalKind {
        TOOL,
        RESOURCE,
        PROMPT
    }

    private record LocalToolSecret(JsonNode headers, JsonNode authConfig, boolean present) {}

    private enum ApplyAction {
        CREATED,
        UPDATED,
        SKIPPED
    }

    private record LocalApply(String entityId, ApplyAction action) {}

    private record A2AApply(String entityId, ApplyAction action) {}

    private record A2ASecret(JsonNode authConfig, boolean present) {}

    private record GrpcApply(String entityId, ApplyAction action) {}

    private record GatewayApply(GatewayRecord gateway, ApplyAction action, String renamedFrom) {}

    private record ServerApply(ServerRecord server, ApplyAction action, String renamedFrom) {}

    private record SecretMaterial(Map<String, String> addHeaders, JsonNode oauthConfig, boolean present) {}

    @FunctionalInterface
    private interface CheckedLookup {
        Optional<GatewayRecord> get(String id) throws Exception;
    }

    private void validateEnvelope(ObjectNode data, List<String> errors) {
        if (!data.hasNonNull("version")
                || !data.path("version").isTextual()
                || data.path("version").asText().isBlank()) {
            addError(errors, "Missing or invalid required field: version");
        }
        if (!data.hasNonNull("exported_at")
                || !data.path("exported_at").isTextual()
                || data.path("exported_at").asText().isBlank()) {
            addError(errors, "Missing or invalid required field: exported_at");
        }
        JsonNode entities = data.get("entities");
        if (entities == null || !entities.isObject()) {
            addError(errors, "Missing or invalid required field: entities");
            return;
        }
        entities.propertyNames().iterator().forEachRemaining(type -> {
            if (!KNOWN_TYPES.contains(type)) addError(errors, "Unknown entity type: " + type);
        });
    }

    /**
     * Validate the complete import document before selected_entities is applied. ContextForge validates
     * the source document first and only then filters the entities that will be processed. Keeping the
     * same order prevents a selector from hiding malformed or unsafe configuration in an otherwise
     * accepted import file. Selection still controls conflict checks, authorization and mutations.
     */
    private void validateAllEntities(ObjectNode data, List<String> errors) {
        JsonNode entityNode = data.get("entities");
        if (!(entityNode instanceof ObjectNode entities)) return;
        for (String type : KNOWN_TYPES) {
            JsonNode raw = entities.get(type);
            if (raw == null) continue;
            if (!(raw instanceof ArrayNode values)) {
                addError(errors, "Entity type '" + type + "' must be an array");
                continue;
            }
            for (int index = 0; index < values.size(); index++) {
                JsonNode item = values.get(index);
                if (item == null || !item.isObject()) {
                    addError(errors, "Entity " + index + " in '" + type + "' must be an object");
                    continue;
                }
                for (String required : requiredImportFields(type)) {
                    JsonNode value = item.get(required);
                    if (value == null
                            || value.isNull()
                            || !value.isTextual()
                            || value.asText().isBlank()) {
                        addError(
                                errors,
                                "Entity " + index + " in '" + type + "' missing or invalid required field: "
                                        + required);
                    }
                }
                if ("roots".equals(type)
                        && roots != null
                        && item.path("uri").isTextual()
                        && !item.path("uri").asText().isBlank()
                        && item.path("name").isTextual()
                        && !item.path("name").asText().isBlank()) {
                    try {
                        roots.validate(
                                item.path("uri").asText(), item.path("name").asText());
                    } catch (Exception e) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:3056",
                                e);
                        addError(errors, "Entity " + index + " in 'roots' failed root URI policy: " + safeMessage(e));
                    }
                }
            }
        }
    }

    private static List<String> requiredImportFields(String type) {
        return switch (type) {
            case "tools" -> List.of("name", "url", "integration_type");
            case "gateways" -> List.of("name", "url");
            case "servers" -> List.of("name");
            case "prompts" -> List.of("name", "template");
            case "resources" -> List.of("name", "uri");
            case "roots" -> List.of("uri", "name");
            default -> List.of();
        };
    }

    private static void addError(List<String> errors, String message) {
        if (!errors.contains(message)) errors.add(message);
    }

    private void validateCleverExtensions(ObjectNode data, List<String> errors) {
        JsonNode extensions = data.get("clever_extensions");
        if (extensions == null || extensions.isNull()) return;
        if (!extensions.isObject()) {
            addError(errors, "clever_extensions must be an object");
            return;
        }
        extensions.propertyNames().iterator().forEachRemaining(field -> {
            if (!Set.of("format_version", "a2a_agents", "grpc_services").contains(field)) {
                addError(errors, "Unknown Clever extension field: " + field);
            }
        });
        JsonNode formatVersion = extensions.get("format_version");
        if (formatVersion != null && (!formatVersion.isIntegralNumber() || formatVersion.asInt() != 1)) {
            addError(errors, "Unsupported clever_extensions.format_version; expected 1");
        }
        JsonNode rawAgents = extensions.get("a2a_agents");
        if (rawAgents != null) {
            if (!(rawAgents instanceof ArrayNode agents)) {
                addError(errors, "clever_extensions.a2a_agents must be an array");
            } else {
                for (int i = 0; i < agents.size(); i++) {
                    JsonNode item = agents.get(i);
                    if (item == null || !item.isObject()) {
                        addError(errors, "A2A extension item " + i + " must be an object");
                        continue;
                    }
                    boolean requiredFieldsValid = true;
                    for (String required : List.of("name", "endpoint_url")) {
                        JsonNode value = item.get(required);
                        if (value == null
                                || !value.isTextual()
                                || value.asText().isBlank()) {
                            addError(
                                    errors,
                                    "A2A extension item " + i + " missing or invalid required field: " + required);
                            requiredFieldsValid = false;
                        }
                    }
                    if (requiredFieldsValid) {
                        try {
                            validateA2AItem(item, null);
                        } catch (Exception e) {
                            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                    "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:3125",
                                    e);
                            addError(errors, "A2A extension item " + i + " is invalid: " + safeMessage(e));
                        }
                    }
                }
            }
        }
        JsonNode rawGrpc = extensions.get("grpc_services");
        if (rawGrpc != null) {
            if (!(rawGrpc instanceof ArrayNode services)) {
                addError(errors, "clever_extensions.grpc_services must be an array");
            } else {
                for (int i = 0; i < services.size(); i++) {
                    JsonNode item = services.get(i);
                    if (item == null || !item.isObject()) {
                        addError(errors, "gRPC extension item " + i + " must be an object");
                        continue;
                    }
                    boolean requiredFieldsValid = true;
                    for (String required : List.of("name", "target")) {
                        JsonNode value = item.get(required);
                        if (value == null
                                || !value.isTextual()
                                || value.asText().isBlank()) {
                            addError(
                                    errors,
                                    "gRPC extension item " + i + " missing or invalid required field: " + required);
                            requiredFieldsValid = false;
                        }
                    }
                    if (requiredFieldsValid) {
                        try {
                            validateGrpcItem(item, null);
                        } catch (Exception e) {
                            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                    "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:3161",
                                    e);
                            addError(errors, "gRPC extension item " + i + " is invalid: " + safeMessage(e));
                        }
                    }
                }
            }
        }
    }

    private void validateA2AItem(JsonNode item, String rekeySecret) throws Exception {
        validateHttpUrl("endpoint_url", requiredText(item, "endpoint_url"));
        String type = text(item, "agent_type", "jsonrpc").toLowerCase(Locale.ROOT);
        if (!Set.of("jsonrpc", "generic").contains(type)) {
            throw new IllegalArgumentException("Only jsonrpc/generic A2A agents are supported");
        }
        validateStringArray("passthrough_headers", item.get("passthrough_headers"));
        validateStringArray("tags", item.get("tags"));
        Long timeout = nullableLong(item.get("timeout_ms"), null, "timeout_ms");
        if (timeout != null && timeout <= 0) throw new IllegalArgumentException("timeout_ms must be positive");
        String authType = nullableText(item, "auth_type");
        if (authType != null
                && !Set.of("none", "bearer", "basic", "api_key", "apikey")
                        .contains(authType.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("Unsupported A2A auth_type: " + authType);
        }
        validateA2ASecretEnvelope(item, rekeySecret);
    }

    private void validateA2ASecretEnvelope(JsonNode item, String rekeySecret) throws Exception {
        JsonNode raw = item.get("auth_config");
        JsonNode envelope = item.get("clever_secret_envelope");
        JsonNode format = item.get("clever_secret_format");
        if (format != null
                && !format.isNull()
                && (!format.isTextual() || !"clever-a2a-agent-v1".equals(format.asText()))) {
            throw new IllegalArgumentException("Unsupported A2A clever_secret_format");
        }
        if (raw != null && !raw.isNull() && !raw.isEmpty() && (envelope == null || envelope.isNull())) {
            throw new IllegalArgumentException(
                    "A2A auth_config must be carried in an encrypted Clever secret envelope");
        }
        if (envelope != null && !envelope.isNull()) {
            JsonNode decoded = JSON.readTree(sourceCrypto().decrypt(envelope.asText()));
            if (!decoded.isObject())
                throw new IllegalArgumentException("A2A clever_secret_envelope does not contain a JSON object");
            JsonNode auth = decoded.get("auth_config");
            if (auth != null && !auth.isNull() && !auth.isObject()) {
                throw new IllegalArgumentException("Encrypted A2A auth_config must be an object");
            }
        }
    }

    private A2ASecret decodeA2ASecrets(JsonNode item) throws Exception {
        JsonNode envelope = item.get("clever_secret_envelope");
        if (envelope == null || envelope.isNull()) return new A2ASecret(null, false);
        JsonNode decoded = JSON.readTree(sourceCrypto().decrypt(envelope.asText()));
        JsonNode auth = decoded.get("auth_config");
        return new A2ASecret(copyOrNull(auth), auth != null && !auth.isNull());
    }

    private void validateGrpcItem(JsonNode item, String rekeySecret) throws Exception {
        String name = requiredText(item, "name");
        if (name.length() > 512) throw new IllegalArgumentException("name is too long");
        validateGrpcTarget(requiredText(item, "target"));
        String description = nullableText(item, "description");
        if (description != null && description.length() > 4096)
            throw new IllegalArgumentException("description is too long");
        for (String field : List.of("tls_cert_path", "tls_key_path")) {
            String value = nullableText(item, field);
            if (value != null && value.length() > 2048) throw new IllegalArgumentException(field + " is too long");
        }
        grpcTags(item.get("tags"), List.of());
        grpcBoundedLong(item.get("timeout_ms"), 30_000L, "timeout_ms", 5L * 60 * 1000);
        grpcBoundedLong(item.get("max_message_bytes"), 4L * 1024 * 1024, "max_message_bytes", 64L * 1024 * 1024);
        for (String field : List.of("reflection_enabled", "tls_enabled", "enabled", "is_active")) {
            JsonNode value = item.get(field);
            if (value != null && !value.isNull() && !value.isBoolean())
                throw new IllegalArgumentException(field + " must be boolean");
        }
        validateGrpcSecretEnvelope(item, rekeySecret);
    }

    private GrpcTarget validateGrpcTarget(String value) {
        GrpcTarget target = GrpcTarget.parse(value);
        if (grpcTargetPolicy != null) grpcTargetPolicy.validateHostPort(target.host(), target.port());
        return target;
    }

    private void validateGrpcSecretEnvelope(JsonNode item, String rekeySecret) throws Exception {
        JsonNode format = item.get("clever_secret_format");
        if (format != null
                && !format.isNull()
                && (!format.isTextual() || !"clever-grpc-service-v1".equals(format.asText()))) {
            throw new IllegalArgumentException("Unsupported gRPC clever_secret_format");
        }
        JsonNode raw = item.get("grpc_metadata");
        if (raw != null && !raw.isNull()) grpcMetadata(raw);
        JsonNode envelope = item.get("clever_secret_envelope");
        if (envelope != null && !envelope.isNull()) {
            JsonNode decoded = JSON.readTree(sourceCrypto().decrypt(envelope.asText()));
            if (!decoded.isObject())
                throw new IllegalArgumentException("gRPC clever_secret_envelope does not contain a JSON object");
            JsonNode metadata = decoded.get("grpc_metadata");
            if (metadata != null && !metadata.isNull()) grpcMetadata(metadata);
        }
    }

    private JsonNode decodeGrpcMetadata(JsonNode item, JsonNode fallback) throws Exception {
        JsonNode envelope = item.get("clever_secret_envelope");
        if (envelope != null && !envelope.isNull()) {
            JsonNode decoded = JSON.readTree(sourceCrypto().decrypt(envelope.asText()));
            JsonNode metadata = decoded.get("grpc_metadata");
            return metadata == null || metadata.isNull() ? null : grpcMetadata(metadata);
        }
        if (item.has("grpc_metadata")) return grpcMetadata(item.get("grpc_metadata"));
        return copyOrNull(fallback);
    }

    private static JsonNode grpcMetadata(JsonNode value) {
        if (value == null || value.isNull()) return null;
        if (!value.isObject()) throw new IllegalArgumentException("grpc_metadata must be an object");
        if (value.size() > 64) throw new IllegalArgumentException("grpc_metadata may contain at most 64 entries");
        ObjectNode out = JSON.createObjectNode();
        var fields = value.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = entry.getKey();
            if (!key.equals(key.toLowerCase(Locale.ROOT))
                    || key.length() > 128
                    || !key.matches("[0-9a-z_.-]+")
                    || key.startsWith("grpc-")) {
                throw new IllegalArgumentException(
                        "grpc_metadata keys must be lowercase gRPC metadata names and must not use the grpc- reserved prefix");
            }
            JsonNode rawValue = entry.getValue();
            if (rawValue == null || !rawValue.isTextual())
                throw new IllegalArgumentException("grpc_metadata values must be strings");
            String text = rawValue.asText();
            if (text.length() > 8192) throw new IllegalArgumentException("grpc_metadata value is too long: " + key);
            if (key.endsWith("-bin")) {
                try {
                    Base64.getDecoder().decode(text);
                } catch (IllegalArgumentException e) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:3306",
                            e);
                    throw new IllegalArgumentException("binary grpc_metadata values must be base64: " + key);
                }
            } else {
                for (int i = 0; i < text.length(); i++) {
                    char c = text.charAt(i);
                    if (c < 0x20 || c > 0x7e)
                        throw new IllegalArgumentException("ASCII grpc_metadata contains invalid characters: " + key);
                }
            }
            out.put(key, text);
        }
        return out.isEmpty() ? null : out;
    }

    private static List<String> grpcTags(JsonNode value, List<String> fallback) {
        if (value == null || value.isNull()) return fallback == null ? List.of() : List.copyOf(fallback);
        if (!value.isArray()) throw new IllegalArgumentException("tags must be an array");
        if (value.size() > 64) throw new IllegalArgumentException("tags may contain at most 64 entries");
        ArrayList<String> out = new ArrayList<>();
        for (JsonNode item : value) {
            if (!item.isTextual() || item.asText().isBlank())
                throw new IllegalArgumentException("tags entries must be non-blank strings");
            String text = item.asText().trim();
            if (text.length() > 128) throw new IllegalArgumentException("tags entry is too long");
            if (!out.contains(text)) out.add(text);
        }
        return List.copyOf(out);
    }

    private static Long grpcBoundedLong(JsonNode value, Long fallback, String field, long max) {
        if (value == null || value.isNull()) return fallback;
        if (!value.canConvertToLong()) throw new IllegalArgumentException(field + " must be an integer");
        long result = value.asLong();
        if (result < 1 || result > max) throw new IllegalArgumentException(field + " must be between 1 and " + max);
        return result;
    }

    private void validateSecretEnvelope(JsonNode item, String rekeySecret) throws Exception {
        JsonNode envelope = item.get("clever_secret_envelope");
        JsonNode authValue = item.get("auth_value");
        if ((envelope == null || envelope.isNull()) && (authValue == null || authValue.isNull())) {
            JsonNode oauth = item.get("oauth_config");
            if (oauth != null && !oauth.isNull() && !oauth.isEmpty()) {
                throw new IllegalArgumentException("OAuth import requires an encrypted Clever secret envelope");
            }
            return;
        }
        ConfigurationExportCrypto crypto = sourceCrypto();
        if (envelope != null && !envelope.isNull()) {
            JsonNode decoded = JSON.readTree(crypto.decrypt(envelope.asText()));
            if (!decoded.isObject())
                throw new IllegalArgumentException("clever_secret_envelope does not contain a JSON object");
        }
        if (authValue != null && !authValue.isNull()) {
            JsonNode decoded = JSON.readTree(crypto.decrypt(authValue.asText()));
            if (!decoded.isObject()) throw new IllegalArgumentException("auth_value does not contain a JSON object");
        }
    }

    private ConfigurationExportCrypto sourceCrypto() {
        if (localExportSecret.isPresent()) return new ConfigurationExportCrypto(localExportSecret.orElseThrow());
        throw new ConfigurationExportService.ExportSecretUnavailableException();
    }

    private void validateServerAssociations(
            JsonNode server,
            Set<String> incomingGatewayNames,
            Set<String> incomingLocalToolNames,
            Set<String> incomingLocalResourceUris,
            Set<String> incomingLocalPromptNames,
            Set<String> incomingA2AAgentNames,
            Set<String> incomingGrpcServiceNames,
            List<String> warnings)
            throws Exception {
        JsonNode symbolic = server.get("clever_associations");
        if (symbolic != null && symbolic.isObject()) {
            for (String type : List.of("tools", "resources", "prompts", "a2a_agents", "grpc_services")) {
                JsonNode values = symbolic.get(type);
                if (values == null) continue;
                if (!values.isArray())
                    throw new IllegalArgumentException("clever_associations." + type + " must be an array");
                for (JsonNode descriptor : values) {
                    if (!descriptor.isObject())
                        throw new IllegalArgumentException("Association descriptor must be an object");
                    String provider = nullableText(descriptor, "provider");
                    if ("a2a_agents".equals(type)) {
                        if (provider != null && !"a2a".equalsIgnoreCase(provider)) {
                            throw new IllegalArgumentException("Unknown A2A association provider: " + provider);
                        }
                        String name = requiredText(descriptor, "name");
                        boolean exists =
                                a2aAgents != null && a2aAgents.findByName(name).isPresent();
                        if (!exists && !incomingA2AAgentNames.contains(name)) {
                            throw new IllegalArgumentException("Association references unknown A2A Agent: " + name);
                        }
                        continue;
                    }
                    if ("grpc_services".equals(type)) {
                        if (provider != null && !"grpc".equalsIgnoreCase(provider)) {
                            throw new IllegalArgumentException("Unknown gRPC association provider: " + provider);
                        }
                        String name = requiredText(descriptor, "name");
                        boolean exists = grpcServices != null
                                && grpcServices.findByName(name).isPresent();
                        if (!exists && !incomingGrpcServiceNames.contains(name)) {
                            throw new IllegalArgumentException("Association references unknown gRPC Service: " + name);
                        }
                        continue;
                    }
                    String gatewayName = nullableText(descriptor, "gateway_name");
                    String gatewayId = nullableText(descriptor, "gateway_id");
                    boolean local = "local".equalsIgnoreCase(provider)
                            || (provider == null && gatewayName == null && gatewayId == null);
                    if (local) {
                        validateLocalServerAssociation(
                                type,
                                descriptor,
                                incomingLocalToolNames,
                                incomingLocalResourceUris,
                                incomingLocalPromptNames);
                        continue;
                    }
                    if (provider != null
                            && !Set.of("gateway", "federated").contains(provider.toLowerCase(Locale.ROOT))) {
                        throw new IllegalArgumentException("Unknown association provider: " + provider);
                    }
                    if (gatewayName != null) {
                        boolean exists = registry.listGateways().stream()
                                .anyMatch(g -> g.name().equals(gatewayName));
                        if (!exists && !incomingGatewayNames.contains(gatewayName)) {
                            throw new IllegalArgumentException(
                                    "Association references unknown Gateway: " + gatewayName);
                        }
                    } else if (gatewayId == null
                            || registry.getGateway(gatewayId).isEmpty()) {
                        throw new IllegalArgumentException("Association has no resolvable Gateway");
                    }
                }
            }
            warnings.add(
                    "Server symbolic associations will be resolved after Gateway/local/A2A/gRPC entity apply during import");
            return;
        }
        for (String field : List.of(
                "tool_ids",
                "associated_tools",
                "associated_resources",
                "associated_prompts",
                "associated_a2a_agents",
                "associated_grpc_services")) {
            JsonNode ids = server.get(field);
            if (ids == null) continue;
            if (!ids.isArray()) throw new IllegalArgumentException(field + " must be an array");
        }
        warnings.add(
                "Server import has no Clever symbolic associations; UUID associations must already resolve in the target environment");
    }

    private void validateLocalServerAssociation(
            String type,
            JsonNode descriptor,
            Set<String> incomingLocalToolNames,
            Set<String> incomingLocalResourceUris,
            Set<String> incomingLocalPromptNames)
            throws Exception {
        switch (type) {
            case "tools" -> {
                String name = requiredText(descriptor, "name");
                boolean exists = localCatalog != null
                        && localCatalog.findToolByName(name).isPresent();
                if (!exists && !incomingLocalToolNames.contains(name)) {
                    throw new IllegalArgumentException("Association references unknown local Tool: " + name);
                }
            }
            case "resources" -> {
                String uri = requiredText(descriptor, "uri");
                boolean exists = localCatalog != null
                        && localCatalog.findResourceByUri(uri).isPresent();
                if (!exists && !incomingLocalResourceUris.contains(uri)) {
                    throw new IllegalArgumentException("Association references unknown local Resource: " + uri);
                }
            }
            case "prompts" -> {
                String name = requiredText(descriptor, "name");
                boolean exists = localCatalog != null
                        && localCatalog.findPromptByName(name).isPresent();
                if (!exists && !incomingLocalPromptNames.contains(name)) {
                    throw new IllegalArgumentException("Association references unknown local Prompt: " + name);
                }
            }
            default -> throw new IllegalArgumentException("Unknown association type: " + type);
        }
    }

    private static Map<String, Set<String>> normalizeSelection(Map<String, Set<String>> selectedEntities) {
        if (selectedEntities == null || selectedEntities.isEmpty()) return Map.of();
        LinkedHashMap<String, Set<String>> result = new LinkedHashMap<>();
        selectedEntities.forEach((rawType, rawValues) -> {
            String type = rawType == null ? "" : rawType.trim().toLowerCase(Locale.ROOT);
            if (!SELECTABLE_TYPES.contains(type))
                throw new IllegalArgumentException("Unknown selected_entities type: " + rawType);
            LinkedHashSet<String> values = new LinkedHashSet<>();
            if (rawValues != null) {
                for (String raw : rawValues) if (raw != null && !raw.isBlank()) values.add(raw.trim());
            }
            result.put(type, Set.copyOf(values));
        });
        return Map.copyOf(result);
    }

    private static ArrayNode selectedA2AAgents(
            ObjectNode data, Map<String, Set<String>> selectedEntities, List<String> errors) {
        JsonNode extensions = data.get("clever_extensions");
        if (extensions == null || extensions.isNull()) return JSON.createArrayNode();
        if (!extensions.isObject()) {
            addError(errors, "clever_extensions must be an object");
            return JSON.createArrayNode();
        }
        JsonNode raw = extensions.get("a2a_agents");
        if (raw == null) return JSON.createArrayNode();
        if (!(raw instanceof ArrayNode values)) {
            addError(errors, "clever_extensions.a2a_agents must be an array");
            return JSON.createArrayNode();
        }
        if (selectedEntities == null || selectedEntities.isEmpty()) return values;
        if (!selectedEntities.containsKey("a2a_agents")) return JSON.createArrayNode();
        Set<String> selectors = selectedEntities.get("a2a_agents");
        if (selectors == null || selectors.isEmpty()) return values;
        ArrayNode selected = JSON.createArrayNode();
        for (JsonNode item : values) {
            String name = nullableText(item, "name");
            String id = nullableText(item, "id");
            if ((name != null && selectors.contains(name)) || (id != null && selectors.contains(id)))
                selected.add(item);
        }
        return selected;
    }

    private static ArrayNode selectedGrpcServices(
            ObjectNode data, Map<String, Set<String>> selectedEntities, List<String> errors) {
        JsonNode extensions = data.get("clever_extensions");
        if (extensions == null || extensions.isNull()) return JSON.createArrayNode();
        if (!extensions.isObject()) {
            addError(errors, "clever_extensions must be an object");
            return JSON.createArrayNode();
        }
        JsonNode raw = extensions.get("grpc_services");
        if (raw == null) return JSON.createArrayNode();
        if (!(raw instanceof ArrayNode values)) {
            addError(errors, "clever_extensions.grpc_services must be an array");
            return JSON.createArrayNode();
        }
        if (selectedEntities == null || selectedEntities.isEmpty()) return values;
        if (!selectedEntities.containsKey("grpc_services")) return JSON.createArrayNode();
        Set<String> selectors = selectedEntities.get("grpc_services");
        if (selectors == null || selectors.isEmpty()) return values;
        ArrayNode selected = JSON.createArrayNode();
        for (JsonNode item : values) {
            String name = nullableText(item, "name");
            String id = nullableText(item, "id");
            if ((name != null && selectors.contains(name)) || (id != null && selectors.contains(id)))
                selected.add(item);
        }
        return selected;
    }

    private static ArrayNode selectedArray(
            ObjectNode entities, String type, Map<String, Set<String>> selectedEntities, List<String> errors) {
        ArrayNode values = array(entities, type, errors);
        if (selectedEntities == null || selectedEntities.isEmpty()) return values;
        if (!selectedEntities.containsKey(type)) return JSON.createArrayNode();
        Set<String> selectors = selectedEntities.get(type);
        if (selectors == null || selectors.isEmpty()) return values;
        ArrayNode selected = JSON.createArrayNode();
        for (JsonNode item : values) {
            String identifier;
            try {
                identifier = importIdentifier(type, item);
            } catch (IllegalArgumentException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java:3588", e);
                // Preserve malformed selected items for normal validation rather than silently hiding them.
                selected.add(item);
                continue;
            }
            if (identifier != null && selectors.contains(identifier)) selected.add(item);
        }
        return selected;
    }

    private static String importIdentifier(String type, JsonNode item) {
        return switch (type) {
            case "gateways", "servers", "tools", "prompts" -> nullableText(item, "name");
            case "resources", "roots" -> nullableText(item, "uri");
            default -> null;
        };
    }

    private static Set<String> names(JsonNode array) {
        if (!array.isArray()) return Set.of();
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (JsonNode item : array) {
            String name = nullableText(item, "name");
            if (name != null) result.add(name);
        }
        return Set.copyOf(result);
    }

    private static Set<String> values(JsonNode array, String field) {
        if (!array.isArray()) return Set.of();
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (JsonNode item : array) {
            String value = nullableText(item, field);
            if (value != null) result.add(value);
        }
        return Set.copyOf(result);
    }

    private static ArrayNode array(ObjectNode entities, String field, List<String> errors) {
        JsonNode value = entities.get(field);
        if (value == null) return JSON.createArrayNode();
        if (value instanceof ArrayNode array) return array;
        addError(errors, "Entity type '" + field + "' must be an array");
        return JSON.createArrayNode();
    }

    private static String normalizeTransport(String value) {
        return value.trim().replace("-", "").replace("_", "").toUpperCase(Locale.ROOT);
    }

    private static String requiredText(JsonNode node, String field) {
        String value = nullableText(node, field);
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required");
        return value;
    }

    private static String text(JsonNode node, String field, String fallback) {
        String v = nullableText(node, field);
        return v == null ? fallback : v;
    }

    private static String nullableText(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || value.isNull()) return null;
        if (!value.isTextual()) throw new IllegalArgumentException(field + " must be a string");
        return value.asText();
    }

    private static String safeMessage(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}

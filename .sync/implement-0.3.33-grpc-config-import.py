from pathlib import Path


def replace_once(path, old, new):
    p = Path(path)
    text = p.read_text()
    count = text.count(old)
    if count != 1:
        raise SystemExit(f"expected one anchor in {path}, found {count}")
    p.write_text(text.replace(old, new, 1))


path = "core/src/main/java/icu/funkye/clever/configuration/ConfigurationImportService.java"
replace_once(path,
'''import icu.funkye.clever.auth.Principal;
''',
'''import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.grpc.GrpcReflectionService;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.grpc.GrpcServiceStore;
import icu.funkye.clever.grpc.GrpcTarget;
''')
replace_once(path,
'''import icu.funkye.clever.subscriptions.RegistryChangePublisher;
''',
'''import icu.funkye.clever.subscriptions.RegistryChangePublisher;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
''')
replace_once(path,
'''import java.util.ArrayList;
''',
'''import java.util.ArrayList;
import java.util.Base64;
''')
replace_once(path,
'''        types.add("a2a_agents");
        SELECTABLE_TYPES = Set.copyOf(types);
''',
'''        types.add("a2a_agents");
        types.add("grpc_services");
        SELECTABLE_TYPES = Set.copyOf(types);
''')
replace_once(path,
'''    private final LocalCatalogStore localCatalog;
    private final A2AAgentStore a2aAgents;
''',
'''    private final LocalCatalogStore localCatalog;
    private final A2AAgentStore a2aAgents;
    private final GrpcServiceStore grpcServices;
    private final UpstreamTargetPolicy grpcTargetPolicy;
    private final GrpcReflectionService grpcReflection;
''')
old_final_ctor = '''    public ConfigurationImportService(RegistryStore registry, ServerStore servers, IdentityStore identities,
                                      RootService roots, Optional<String> localExportSecret,
                                      GatewayRegistryService gatewayRegistry, ServerRegistryService serverRegistry,
                                      RegistryChangePublisher changes, ImportStatusStore statuses,
                                      LocalCatalogStore localCatalog, A2AAgentStore a2aAgents) {
        this.registry = registry; this.servers = servers; this.identities = identities; this.roots = roots;
        this.localExportSecret = localExportSecret == null ? Optional.empty() : localExportSecret;
        this.gatewayRegistry = gatewayRegistry; this.serverRegistry = serverRegistry; this.changes = changes;
        this.statuses = statuses; this.localCatalog = localCatalog; this.a2aAgents = a2aAgents;
    }
'''
new_final_ctor = '''    public ConfigurationImportService(RegistryStore registry, ServerStore servers, IdentityStore identities,
                                      RootService roots, Optional<String> localExportSecret,
                                      GatewayRegistryService gatewayRegistry, ServerRegistryService serverRegistry,
                                      RegistryChangePublisher changes, ImportStatusStore statuses,
                                      LocalCatalogStore localCatalog, A2AAgentStore a2aAgents) {
        this(registry, servers, identities, roots, localExportSecret, gatewayRegistry, serverRegistry, changes, statuses,
                localCatalog, a2aAgents, null, null, null);
    }

    public ConfigurationImportService(RegistryStore registry, ServerStore servers, IdentityStore identities,
                                      RootService roots, Optional<String> localExportSecret,
                                      GatewayRegistryService gatewayRegistry, ServerRegistryService serverRegistry,
                                      RegistryChangePublisher changes, ImportStatusStore statuses,
                                      LocalCatalogStore localCatalog, A2AAgentStore a2aAgents,
                                      GrpcServiceStore grpcServices, UpstreamTargetPolicy grpcTargetPolicy,
                                      GrpcReflectionService grpcReflection) {
        this.registry = registry; this.servers = servers; this.identities = identities; this.roots = roots;
        this.localExportSecret = localExportSecret == null ? Optional.empty() : localExportSecret;
        this.gatewayRegistry = gatewayRegistry; this.serverRegistry = serverRegistry; this.changes = changes;
        this.statuses = statuses; this.localCatalog = localCatalog; this.a2aAgents = a2aAgents;
        this.grpcServices = grpcServices; this.grpcTargetPolicy = grpcTargetPolicy; this.grpcReflection = grpcReflection;
    }
'''
replace_once(path, old_final_ctor, new_final_ctor)

# Plan gRPC extensions before Servers so symbolic associations can target imported names.
replace_once(path,
'''        ArrayNode selectedA2A = selectedA2AAgents(importData, selectedEntities, errors);
        Set<String> incomingA2AAgentNames = names(selectedA2A);

        for (String type : KNOWN_TYPES) {
''',
'''        ArrayNode selectedA2A = selectedA2AAgents(importData, selectedEntities, errors);
        Set<String> incomingA2AAgentNames = names(selectedA2A);
        ArrayNode selectedGrpc = selectedGrpcServices(importData, selectedEntities, errors);
        Set<String> incomingGrpcServiceNames = names(selectedGrpc);

        for (String type : KNOWN_TYPES) {
''')
replace_once(path,
'''        total += selectedA2A.size();
''',
'''        total += selectedA2A.size();
        total += selectedGrpc.size();
''')
replace_once(path,
'''        PlanDelta a2a = planA2AAgents(principal, selectedA2A, strategy, rekeySecret, errors, warnings);
        processed += a2a.processed(); creates += a2a.creates(); updates += a2a.updates();
        skips += a2a.skips(); conflicts += a2a.conflicts();

        for (JsonNode item : selectedArray(entities, "servers", selectedEntities, errors)) {
''',
'''        PlanDelta a2a = planA2AAgents(principal, selectedA2A, strategy, rekeySecret, errors, warnings);
        processed += a2a.processed(); creates += a2a.creates(); updates += a2a.updates();
        skips += a2a.skips(); conflicts += a2a.conflicts();

        PlanDelta grpc = planGrpcServices(principal, selectedGrpc, strategy, rekeySecret, errors, warnings);
        processed += grpc.processed(); creates += grpc.creates(); updates += grpc.updates();
        skips += grpc.skips(); conflicts += grpc.conflicts();

        for (JsonNode item : selectedArray(entities, "servers", selectedEntities, errors)) {
''')
replace_once(path,
'''                validateServerAssociations(item, incomingGatewayNames, incomingLocalToolNames,
                        incomingLocalResourceUris, incomingLocalPromptNames, incomingA2AAgentNames, warnings);
''',
'''                validateServerAssociations(item, incomingGatewayNames, incomingLocalToolNames,
                        incomingLocalResourceUris, incomingLocalPromptNames, incomingA2AAgentNames,
                        incomingGrpcServiceNames, warnings);
''')

# Add dry-run planning for gRPC registrations.
insert_anchor = '''    public Optional<ImportStatusRecord> status(Principal principal, String importId) throws Exception {
'''
insert = '''    private PlanDelta planGrpcServices(Principal principal, ArrayNode services, ConflictStrategy strategy,
                                         String rekeySecret, List<String> errors, List<String> warnings) throws Exception {
        if (services.isEmpty()) return new PlanDelta(0, 0, 0, 0, 0);
        if (grpcServices == null) {
            errors.add("Selected import contains Clever gRPC extensions but the active storage backend does not provide GrpcServiceStore");
            return new PlanDelta(services.size(), 0, 0, 0, 0);
        }
        int processed = 0, creates = 0, updates = 0, skips = 0, conflicts = 0;
        String ownerId = principal.subject();
        warnings.add("Imported gRPC Service scope metadata is ignored; apply defaults to private ownership by the importer");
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
                        case RENAME -> { PermissionPolicy.requireForTarget(principal, "grpc.create", Visibility.PRIVATE, null, ownerId); creates++; }
                        case FAIL -> errors.add("gRPC Service name conflict: " + name);
                        case UPDATE -> {
                            if (!PermissionPolicy.can(principal, "grpc.update", existing.visibility(), existing.teamId(), existing.ownerId())) {
                                errors.add("No permission to update existing gRPC Service: " + name);
                            } else {
                                PermissionPolicy.requireForTarget(principal, "grpc.update", Visibility.PRIVATE, null, ownerId);
                                updates++;
                            }
                        }
                    }
                }
            } catch (Exception e) { errors.add("gRPC Service validation failed: " + safeMessage(e)); }
        }
        return new PlanDelta(processed, creates, updates, skips, conflicts);
    }

    public Optional<ImportStatusRecord> status(Principal principal, String importId) throws Exception {
'''
replace_once(path, insert_anchor, insert)

# Apply gRPC configs before Servers, retaining the source-name -> target-id mapping across rename conflicts.
replace_once(path,
'''        Map<String, String> importedA2AAgents = new LinkedHashMap<>();
        Set<String> selectedGatewaySources = names(selectedArray(entities, "gateways", selection, errors));
''',
'''        Map<String, String> importedA2AAgents = new LinkedHashMap<>();
        Map<String, String> importedGrpcServices = new LinkedHashMap<>();
        Set<String> selectedGatewaySources = names(selectedArray(entities, "gateways", selection, errors));
''')
replace_once(path,
'''        ArrayNode selectedA2AItems = selectedA2AAgents(importData, selection, errors);
        Set<String> selectedA2ASources = names(selectedA2AItems);
''',
'''        ArrayNode selectedA2AItems = selectedA2AAgents(importData, selection, errors);
        Set<String> selectedA2ASources = names(selectedA2AItems);
        ArrayNode selectedGrpcItems = selectedGrpcServices(importData, selection, errors);
        Set<String> selectedGrpcSources = names(selectedGrpcItems);
''')
replace_once(path,
'''        for (JsonNode item : selectedA2AItems) {
            processed++;
            String sourceName = item.path("name").asText("a2a-agent");
            try {
                A2AApply applied = applyA2AAgent(principal, item, strategy, warnings);
                importedA2AAgents.put(sourceName, applied.entityId());
                if (applied.action() == ApplyAction.SKIPPED) skipped++;
                else if (applied.action() == ApplyAction.CREATED) created++; else updated++;
            } catch (Exception e) { failed++; errors.add("A2A Agent apply failed for " + sourceName + ": " + safeMessage(e)); }
            persistProgressBestEffort(principal, strategy, plan.importId(), plan.total(), processed, created, updated, skipped,
                    failed, errors, warnings, startedAt);
        }

        for (JsonNode item : selectedArray(entities, "servers", selection, errors)) {
''',
'''        for (JsonNode item : selectedA2AItems) {
            processed++;
            String sourceName = item.path("name").asText("a2a-agent");
            try {
                A2AApply applied = applyA2AAgent(principal, item, strategy, warnings);
                importedA2AAgents.put(sourceName, applied.entityId());
                if (applied.action() == ApplyAction.SKIPPED) skipped++;
                else if (applied.action() == ApplyAction.CREATED) created++; else updated++;
            } catch (Exception e) { failed++; errors.add("A2A Agent apply failed for " + sourceName + ": " + safeMessage(e)); }
            persistProgressBestEffort(principal, strategy, plan.importId(), plan.total(), processed, created, updated, skipped,
                    failed, errors, warnings, startedAt);
        }

        for (JsonNode item : selectedGrpcItems) {
            processed++;
            String sourceName = item.path("name").asText("grpc-service");
            try {
                GrpcApply applied = applyGrpcService(principal, item, strategy, warnings);
                importedGrpcServices.put(sourceName, applied.entityId());
                if (applied.action() == ApplyAction.SKIPPED) skipped++;
                else if (applied.action() == ApplyAction.CREATED) created++; else updated++;
            } catch (Exception e) { failed++; errors.add("gRPC Service apply failed for " + sourceName + ": " + safeMessage(e)); }
            persistProgressBestEffort(principal, strategy, plan.importId(), plan.total(), processed, created, updated, skipped,
                    failed, errors, warnings, startedAt);
        }

        for (JsonNode item : selectedArray(entities, "servers", selection, errors)) {
''')
replace_once(path,
'''                        importedLocalPrompts, selectedLocalPromptSources,
                        importedA2AAgents, selectedA2ASources, warnings);
''',
'''                        importedLocalPrompts, selectedLocalPromptSources,
                        importedA2AAgents, selectedA2ASources,
                        importedGrpcServices, selectedGrpcSources, warnings);
''')

# Add gRPC apply and secret/validation helpers immediately before Server apply.
apply_anchor = '''    private ServerApply applyServer(Principal principal, JsonNode item, ConflictStrategy strategy,
'''
apply_insert = '''    private GrpcApply applyGrpcService(Principal principal, JsonNode item, ConflictStrategy strategy,
                                       List<String> warnings) throws Exception {
        requireGrpcStore();
        String sourceName = requiredText(item, "name");
        GrpcServiceRecord existing = grpcServices.findByName(sourceName).orElse(null);
        if (existing != null && strategy == ConflictStrategy.SKIP) return new GrpcApply(existing.id(), ApplyAction.SKIPPED);
        if (existing != null && strategy == ConflictStrategy.FAIL) throw new IllegalArgumentException("gRPC Service name conflict: " + sourceName);
        String name = sourceName;
        if (existing != null && strategy == ConflictStrategy.RENAME) {
            name = uniqueGrpcName(sourceName); existing = null;
            warnings.add("Renamed gRPC Service " + sourceName + " to " + name);
        }
        String ownerId = principal.subject();
        PermissionPolicy.requireForTarget(principal, existing == null ? "grpc.create" : "grpc.update",
                Visibility.PRIVATE, null, ownerId);
        if (existing != null && !PermissionPolicy.can(principal, "grpc.update", existing.visibility(), existing.teamId(), existing.ownerId())) {
            throw new SecurityException("No permission to update existing gRPC Service: " + sourceName);
        }
        validateGrpcItem(item, null);
        GrpcTarget target = validateGrpcTarget(item.has("target") ? requiredText(item, "target")
                : existing == null ? requiredText(item, "target") : existing.target());
        JsonNode metadata = decodeGrpcMetadata(item, existing == null ? null : existing.grpcMetadata());
        List<String> tags = grpcTags(item.get("tags"), existing == null ? List.of() : existing.tags());
        Long timeout = grpcBoundedLong(item.get("timeout_ms"), existing == null ? 30_000L : existing.timeoutMs(),
                "timeout_ms", 5L * 60 * 1000);
        Long maxMessage = grpcBoundedLong(item.get("max_message_bytes"), existing == null ? 4L * 1024 * 1024 : existing.maxMessageBytes(),
                "max_message_bytes", 64L * 1024 * 1024);
        boolean reflectionEnabled = booleanValue(item, existing == null || existing.reflectionEnabled(), "reflection_enabled");
        boolean tlsEnabled = booleanValue(item, existing != null && existing.tlsEnabled(), "tls_enabled");
        boolean enabled = booleanValue(item, existing == null || existing.enabled(), "enabled", "is_active");
        String description = item.has("description") ? nullableText(item, "description") : existing == null ? null : existing.description();
        String cert = item.has("tls_cert_path") ? nullableText(item, "tls_cert_path") : existing == null ? null : existing.tlsCertPath();
        String key = item.has("tls_key_path") ? nullableText(item, "tls_key_path") : existing == null ? null : existing.tlsKeyPath();
        long now = System.currentTimeMillis();
        GrpcServiceRecord written;
        if (existing == null) {
            written = grpcServices.create(new GrpcServiceRecord(importGrpcId(item), name, target.authority(), description,
                    reflectionEnabled, tlsEnabled, cert, key, copyOrNull(metadata), tags, timeout, maxMessage, enabled,
                    Visibility.PRIVATE, null, ownerId, now, now, 0L));
        } else {
            written = grpcServices.update(new GrpcServiceRecord(existing.id(), name, target.authority(), description,
                    reflectionEnabled, tlsEnabled, cert, key, copyOrNull(metadata), tags, timeout, maxMessage, enabled,
                    Visibility.PRIVATE, null, ownerId, existing.createdAt(), now, existing.version()), existing.version());
        }
        if (grpcReflection != null) grpcReflection.refreshBestEffort(written);
        return new GrpcApply(written.id(), existing == null ? ApplyAction.CREATED : ApplyAction.UPDATED);
    }

    private ServerApply applyServer(Principal principal, JsonNode item, ConflictStrategy strategy,
'''
replace_once(path, apply_anchor, apply_insert)

# Extend Server apply with gRPC symbolic/legacy associations.
replace_once(path,
'''                                    Map<String, String> importedA2AAgents, Set<String> selectedA2ASources,
                                    List<String> warnings) throws Exception {
''',
'''                                    Map<String, String> importedA2AAgents, Set<String> selectedA2ASources,
                                    Map<String, String> importedGrpcServices, Set<String> selectedGrpcSources,
                                    List<String> warnings) throws Exception {
''')
replace_once(path,
'''        Set<String> agents = resolveA2AAssociations(item, importedA2AAgents, selectedA2ASources);
        if (item.get("clever_associations") == null) {
''',
'''        Set<String> agents = resolveA2AAssociations(item, importedA2AAgents, selectedA2ASources);
        Set<String> grpc = resolveGrpcAssociations(item, importedGrpcServices, selectedGrpcSources);
        if (item.get("clever_associations") == null) {
''')
replace_once(path,
'''            agents = idSet(item.get("associated_a2a_agents"), agents);
        }
''',
'''            agents = idSet(item.get("associated_a2a_agents"), agents);
            grpc = idSet(item.get("associated_grpc_services"), grpc);
        }
''')
replace_once(path,
'''                    tags, enabled, Visibility.PRIVATE, null, ownerId, tools, resources, prompts, agents, now, now, 0);
''',
'''                    tags, enabled, Visibility.PRIVATE, null, ownerId, tools, resources, prompts, agents, grpc, now, now, 0);
''')
replace_once(path,
'''                ownerId, tools, resources, prompts, agents, existing.createdAt(), now, existing.version());
''',
'''                ownerId, tools, resources, prompts, agents, grpc, existing.createdAt(), now, existing.version());
''')

# Resolve Server gRPC associations by source name, not source UUID.
resolve_anchor = '''    private ServerRecord conflictingPrivateServer(String name, String ownerId) throws Exception {
'''
resolve_insert = '''    private Set<String> resolveGrpcAssociations(JsonNode server, Map<String, String> importedGrpcServices,
                                                Set<String> selectedGrpcSources) throws Exception {
        JsonNode root = server.get("clever_associations");
        if (root == null || !root.isObject()) return Set.of();
        JsonNode values = root.get("grpc_services");
        if (values == null || !values.isArray()) return Set.of();
        requireGrpcStore();
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (JsonNode descriptor : values) {
            String provider = nullableText(descriptor, "provider");
            if (provider != null && !"grpc".equalsIgnoreCase(provider)) {
                throw new IllegalArgumentException("Unknown gRPC association provider: " + provider);
            }
            String name = requiredText(descriptor, "name");
            String importedId = importedGrpcServices.get(name);
            if (importedId != null) { ids.add(importedId); continue; }
            if (selectedGrpcSources.contains(name)) {
                throw new IllegalArgumentException("Selected gRPC Service dependency did not apply successfully: " + name);
            }
            ids.add(grpcServices.findByName(name)
                    .orElseThrow(() -> new IllegalArgumentException("gRPC Service not found before Server import: " + name)).id());
        }
        return Set.copyOf(ids);
    }

    private ServerRecord conflictingPrivateServer(String name, String ownerId) throws Exception {
'''
replace_once(path, resolve_anchor, resolve_insert)

# Store helpers and shared validation.
replace_once(path,
'''    private void requireA2AStore() {
        if (a2aAgents == null) throw new IllegalStateException("Active storage backend does not provide A2AAgentStore");
    }

    private String uniqueA2AName(String base) throws Exception {
''',
'''    private void requireA2AStore() {
        if (a2aAgents == null) throw new IllegalStateException("Active storage backend does not provide A2AAgentStore");
    }

    private void requireGrpcStore() {
        if (grpcServices == null) throw new IllegalStateException("Active storage backend does not provide GrpcServiceStore");
    }

    private String uniqueGrpcName(String base) throws Exception {
        requireGrpcStore();
        Set<String> names = grpcServices.list(true).stream().map(GrpcServiceRecord::name).collect(java.util.stream.Collectors.toSet());
        return uniqueName(base, names);
    }

    private String importGrpcId(JsonNode item) throws Exception {
        requireGrpcStore();
        String raw = nullableText(item, "id");
        if (raw != null) {
            try {
                String id = java.util.UUID.fromString(raw).toString();
                if (grpcServices.get(id).isEmpty()) return id;
            } catch (IllegalArgumentException ignored) { }
        }
        return java.util.UUID.randomUUID().toString();
    }

    private String uniqueA2AName(String base) throws Exception {
''')

# Validate the complete extension before selected_entities filtering.
old_extensions = '''        extensions.fieldNames().forEachRemaining(field -> {
            if (!Set.of("format_version", "a2a_agents").contains(field)) {
                addError(errors, "Unknown Clever extension field: " + field);
            }
        });
        JsonNode formatVersion = extensions.get("format_version");
        if (formatVersion != null && (!formatVersion.isIntegralNumber() || formatVersion.asInt() != 1)) {
            addError(errors, "Unsupported clever_extensions.format_version; expected 1");
        }
        JsonNode rawAgents = extensions.get("a2a_agents");
        if (rawAgents == null) return;
        if (!(rawAgents instanceof ArrayNode agents)) {
            addError(errors, "clever_extensions.a2a_agents must be an array");
            return;
        }
        for (int i = 0; i < agents.size(); i++) {
            JsonNode item = agents.get(i);
            if (item == null || !item.isObject()) {
                addError(errors, "A2A extension item " + i + " must be an object");
                continue;
            }
            boolean requiredFieldsValid = true;
            for (String required : List.of("name", "endpoint_url")) {
                JsonNode value = item.get(required);
                if (value == null || !value.isTextual() || value.asText().isBlank()) {
                    addError(errors, "A2A extension item " + i + " missing or invalid required field: " + required);
                    requiredFieldsValid = false;
                }
            }
            if (requiredFieldsValid) {
                try {
                    // Validate the complete extension before selected_entities filtering. Otherwise an
                    // unselected malformed/unsafe A2A agent could be used to smuggle invalid config
                    // through a successful dry-run of a different entity type.
                    validateA2AItem(item, null);
                } catch (Exception e) {
                    addError(errors, "A2A extension item " + i + " is invalid: " + safeMessage(e));
                }
            }
        }
'''
new_extensions = '''        extensions.fieldNames().forEachRemaining(field -> {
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
                        if (value == null || !value.isTextual() || value.asText().isBlank()) {
                            addError(errors, "A2A extension item " + i + " missing or invalid required field: " + required);
                            requiredFieldsValid = false;
                        }
                    }
                    if (requiredFieldsValid) {
                        try { validateA2AItem(item, null); }
                        catch (Exception e) { addError(errors, "A2A extension item " + i + " is invalid: " + safeMessage(e)); }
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
                        if (value == null || !value.isTextual() || value.asText().isBlank()) {
                            addError(errors, "gRPC extension item " + i + " missing or invalid required field: " + required);
                            requiredFieldsValid = false;
                        }
                    }
                    if (requiredFieldsValid) {
                        try { validateGrpcItem(item, null); }
                        catch (Exception e) { addError(errors, "gRPC extension item " + i + " is invalid: " + safeMessage(e)); }
                    }
                }
            }
        }
'''
replace_once(path, old_extensions, new_extensions)

# gRPC item validation/decryption matches management API limits and reuses outbound target policy in production.
grpc_validation_anchor = '''    private void validateSecretEnvelope(JsonNode item, String rekeySecret) throws Exception {
'''
grpc_validation = '''    private void validateGrpcItem(JsonNode item, String rekeySecret) throws Exception {
        String name = requiredText(item, "name");
        if (name.length() > 512) throw new IllegalArgumentException("name is too long");
        validateGrpcTarget(requiredText(item, "target"));
        String description = nullableText(item, "description");
        if (description != null && description.length() > 4096) throw new IllegalArgumentException("description is too long");
        for (String field : List.of("tls_cert_path", "tls_key_path")) {
            String value = nullableText(item, field);
            if (value != null && value.length() > 2048) throw new IllegalArgumentException(field + " is too long");
        }
        grpcTags(item.get("tags"), List.of());
        grpcBoundedLong(item.get("timeout_ms"), 30_000L, "timeout_ms", 5L * 60 * 1000);
        grpcBoundedLong(item.get("max_message_bytes"), 4L * 1024 * 1024, "max_message_bytes", 64L * 1024 * 1024);
        for (String field : List.of("reflection_enabled", "tls_enabled", "enabled", "is_active")) {
            JsonNode value = item.get(field);
            if (value != null && !value.isNull() && !value.isBoolean()) throw new IllegalArgumentException(field + " must be boolean");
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
        if (format != null && !format.isNull()
                && (!format.isTextual() || !"clever-grpc-service-v1".equals(format.asText()))) {
            throw new IllegalArgumentException("Unsupported gRPC clever_secret_format");
        }
        JsonNode raw = item.get("grpc_metadata");
        if (raw != null && !raw.isNull()) grpcMetadata(raw);
        JsonNode envelope = item.get("clever_secret_envelope");
        if (envelope != null && !envelope.isNull()) {
            JsonNode decoded = JSON.readTree(sourceCrypto().decrypt(envelope.asText()));
            if (!decoded.isObject()) throw new IllegalArgumentException("gRPC clever_secret_envelope does not contain a JSON object");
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
        var fields = value.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = entry.getKey();
            if (!key.equals(key.toLowerCase(Locale.ROOT)) || key.length() > 128
                    || !key.matches("[0-9a-z_.-]+") || key.startsWith("grpc-")) {
                throw new IllegalArgumentException("grpc_metadata keys must be lowercase gRPC metadata names and must not use the grpc- reserved prefix");
            }
            JsonNode rawValue = entry.getValue();
            if (rawValue == null || !rawValue.isTextual()) throw new IllegalArgumentException("grpc_metadata values must be strings");
            String text = rawValue.asText();
            if (text.length() > 8192) throw new IllegalArgumentException("grpc_metadata value is too long: " + key);
            if (key.endsWith("-bin")) {
                try { Base64.getDecoder().decode(text); }
                catch (IllegalArgumentException e) { throw new IllegalArgumentException("binary grpc_metadata values must be base64: " + key); }
            } else {
                for (int i = 0; i < text.length(); i++) {
                    char c = text.charAt(i);
                    if (c < 0x20 || c > 0x7e) throw new IllegalArgumentException("ASCII grpc_metadata contains invalid characters: " + key);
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
            if (!item.isTextual() || item.asText().isBlank()) throw new IllegalArgumentException("tags entries must be non-blank strings");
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
'''
replace_once(path, grpc_validation_anchor, grpc_validation)

# Extend association validation with gRPC names/providers and legacy ID field shape.
replace_once(path,
'''                                            Set<String> incomingA2AAgentNames,
                                            List<String> warnings) throws Exception {
''',
'''                                            Set<String> incomingA2AAgentNames,
                                            Set<String> incomingGrpcServiceNames,
                                            List<String> warnings) throws Exception {
''')
replace_once(path,
'''            for (String type : List.of("tools", "resources", "prompts", "a2a_agents")) {
''',
'''            for (String type : List.of("tools", "resources", "prompts", "a2a_agents", "grpc_services")) {
''')
replace_once(path,
'''                        continue;
                    }
                    String gatewayName = nullableText(descriptor, "gateway_name");
''',
'''                        continue;
                    }
                    if ("grpc_services".equals(type)) {
                        if (provider != null && !"grpc".equalsIgnoreCase(provider)) {
                            throw new IllegalArgumentException("Unknown gRPC association provider: " + provider);
                        }
                        String name = requiredText(descriptor, "name");
                        boolean exists = grpcServices != null && grpcServices.findByName(name).isPresent();
                        if (!exists && !incomingGrpcServiceNames.contains(name)) {
                            throw new IllegalArgumentException("Association references unknown gRPC Service: " + name);
                        }
                        continue;
                    }
                    String gatewayName = nullableText(descriptor, "gateway_name");
''')
replace_once(path,
'''            warnings.add("Server symbolic associations will be resolved after Gateway/local/A2A entity apply during import");
''',
'''            warnings.add("Server symbolic associations will be resolved after Gateway/local/A2A/gRPC entity apply during import");
''')
replace_once(path,
'''        for (String field : List.of("tool_ids", "associated_tools", "associated_resources", "associated_prompts", "associated_a2a_agents")) {
''',
'''        for (String field : List.of("tool_ids", "associated_tools", "associated_resources", "associated_prompts", "associated_a2a_agents", "associated_grpc_services")) {
''')

# Selectable extension helper.
selected_anchor = '''    private static ArrayNode selectedArray(ObjectNode entities, String type, Map<String, Set<String>> selectedEntities,
'''
selected_insert = '''    private static ArrayNode selectedGrpcServices(ObjectNode data, Map<String, Set<String>> selectedEntities,
                                                  List<String> errors) {
        JsonNode extensions = data.get("clever_extensions");
        if (extensions == null || extensions.isNull()) return JSON.createArrayNode();
        if (!extensions.isObject()) { addError(errors, "clever_extensions must be an object"); return JSON.createArrayNode(); }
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
            if ((name != null && selectors.contains(name)) || (id != null && selectors.contains(id))) selected.add(item);
        }
        return selected;
    }

    private static ArrayNode selectedArray(ObjectNode entities, String type, Map<String, Set<String>> selectedEntities,
'''
replace_once(path, selected_anchor, selected_insert)

# Internal result record.
replace_once(path,
'''    private record A2ASecret(JsonNode authConfig, boolean present) { }
    private record GatewayApply(GatewayRecord gateway, ApplyAction action, String renamedFrom) { }
''',
'''    private record A2ASecret(JsonNode authConfig, boolean present) { }
    private record GrpcApply(String entityId, ApplyAction action) { }
    private record GatewayApply(GatewayRecord gateway, ApplyAction action, String renamedFrom) { }
''')

# Application: create one reflection coordinator and inject gRPC import dependencies.
app = "core/src/main/java/icu/funkye/clever/CleverApplication.java"
replace_once(app,
'''        if (grpcServices != null) {
            GrpcReflectionService grpcReflection = new GrpcReflectionService(
                    grpcServices, new GrpcReflectionClient(grpcTargets));
            new GrpcManagementApi(grpcServices, auth, identities, grpcTargets, grpcReflection, audit).register(router);
        }
''',
'''        GrpcReflectionService grpcReflection = grpcServices == null ? null
                : new GrpcReflectionService(grpcServices, new GrpcReflectionClient(grpcTargets));
        if (grpcServices != null) {
            new GrpcManagementApi(grpcServices, auth, identities, grpcTargets, grpcReflection, audit).register(router);
        }
''')
replace_once(app,
'''                registryChanges, importStatuses, localCatalog, a2aAgents);
''',
'''                registryChanges, importStatuses, localCatalog, a2aAgents, grpcServices, grpcTargets, grpcReflection);
''')

# Tests: round-trip encrypted metadata + Server association and reject hidden malformed gRPC extension.
test = "core/src/test/java/icu/funkye/clever/configuration/ConfigurationImportServiceTest.java"
replace_once(test,
'''import icu.funkye.clever.auth.Principal;
''',
'''import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.grpc.GrpcDiscoverySnapshot;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.grpc.GrpcServiceStore;
''')
replace_once(test,
'''    @Test
    void applyPersistsReplicaIndependentStatusAndScopesStatusReadToOwner() throws Exception {
''',
'''    @Test
    void grpcConfigurationRoundTripPreservesMetadataAndServerBinding() throws Exception {
        TestRegistry sourceRegistry = new TestRegistry(); TestServers sourceServers = new TestServers();
        TestGrpcServices sourceGrpc = new TestGrpcServices();
        sourceGrpc.create(new GrpcServiceRecord("source-grpc", "payments", "127.0.0.1:50051", "payments", true,
                false, null, null, JSON.createObjectNode().put("authorization", "Bearer roundtrip-grpc-secret"),
                List.of("grpc"), 8_000L, 8L * 1024 * 1024, true, Visibility.PUBLIC, null, null, 1, 1, 0));
        sourceServers.create(new ServerRecord("source-server", "grpc-view", null, null, List.of(), true, Visibility.PUBLIC,
                null, null, Set.of(), Set.of(), Set.of(), Set.of(), Set.of("source-grpc"), 1, 1, 0));
        ConfigurationExportService exports = new ConfigurationExportService(sourceRegistry, sourceServers, null, null, null,
                null, sourceGrpc, "2026-07-28", "https://source.example", Optional.of("portable-secret"));
        ObjectNode document = exports.export(Principal.bootstrap(), new ConfigurationExportService.Options(
                Set.of("servers"), Set.of(), Set.of(), false, true));

        TestRegistry targetRegistry = new TestRegistry(); TestServers targetServers = new TestServers();
        TestGrpcServices targetGrpc = new TestGrpcServices();
        ConfigurationImportService imports = new ConfigurationImportService(targetRegistry, targetServers, null, null,
                Optional.of("portable-secret"), new GatewayRegistryService(targetRegistry, null),
                new ServerRegistryService(targetServers, targetRegistry, null, null, targetGrpc), null, null, null, null,
                targetGrpc, null, null);

        var result = imports.apply(Principal.bootstrap(), document, ConfigurationImportService.ConflictStrategy.UPDATE, null);
        assertThat(result.status()).isEqualTo("completed");
        GrpcServiceRecord restored = targetGrpc.findByName("payments").orElseThrow();
        assertThat(restored.grpcMetadata().path("authorization").asText()).isEqualTo("Bearer roundtrip-grpc-secret");
        assertThat(restored.visibility()).isEqualTo(Visibility.PRIVATE);
        assertThat(restored.ownerId()).isEqualTo("bootstrap");
        assertThat(restored.target()).isEqualTo("127.0.0.1:50051");
        assertThat(targetServers.values).singleElement().satisfies(value ->
                assertThat(value.grpcServiceIds()).containsExactly(restored.id()));
    }

    @Test
    void selectedEntitiesCannotHideMalformedUnselectedGrpcExtension() throws Exception {
        ObjectNode data = base();
        ObjectNode gateway = data.with("entities").withArray("gateways").addObject();
        gateway.put("name", "selected"); gateway.put("url", "https://selected.example/mcp"); gateway.put("enabled", false);
        ObjectNode grpc = data.putObject("clever_extensions").putArray("grpc_services").addObject();
        grpc.put("name", "unsafe"); grpc.put("target", "https://not-host-port.example/grpc");
        ConfigurationImportService service = new ConfigurationImportService(
                new TestRegistry(), new TestServers(), null, null, Optional.of("secret"));

        var plan = service.dryRun(Principal.bootstrap(), data, ConfigurationImportService.ConflictStrategy.UPDATE, null,
                Map.of("gateways", Set.of("selected")));
        assertThat(plan.valid()).isFalse();
        assertThat(plan.total()).isEqualTo(1);
        assertThat(plan.errors()).anyMatch(value -> value.contains("gRPC extension item") && value.contains("host:port"));
    }

    @Test
    void applyPersistsReplicaIndependentStatusAndScopesStatusReadToOwner() throws Exception {
''')
replace_once(test,
'''    private static final class TestServers implements ServerStore {
''',
'''    private static final class TestGrpcServices implements GrpcServiceStore {
        private final List<GrpcServiceRecord> values = new ArrayList<>();
        public List<GrpcServiceRecord> list(boolean includeInactive) {
            return values.stream().filter(v -> includeInactive || v.enabled()).toList();
        }
        public Optional<GrpcServiceRecord> get(String id) { return values.stream().filter(v -> v.id().equals(id)).findFirst(); }
        public Optional<GrpcServiceRecord> findByName(String name) { return values.stream().filter(v -> v.name().equals(name)).findFirst(); }
        public GrpcServiceRecord create(GrpcServiceRecord value) { values.add(value); return value; }
        public GrpcServiceRecord update(GrpcServiceRecord value, long expectedVersion) {
            for (int i = 0; i < values.size(); i++) if (values.get(i).id().equals(value.id())) {
                GrpcServiceRecord current = values.get(i);
                if (current.version() != expectedVersion) throw new IllegalStateException("version conflict");
                GrpcServiceRecord next = new GrpcServiceRecord(value.id(), value.name(), value.target(), value.description(),
                        value.reflectionEnabled(), value.tlsEnabled(), value.tlsCertPath(), value.tlsKeyPath(), value.grpcMetadata(),
                        value.tags(), value.timeoutMs(), value.maxMessageBytes(), value.enabled(), value.visibility(), value.teamId(),
                        value.ownerId(), value.createdAt(), value.updatedAt(), expectedVersion + 1);
                values.set(i, next); return next;
            }
            throw new IllegalArgumentException("missing gRPC service");
        }
        public boolean delete(String id) { return values.removeIf(v -> v.id().equals(id)); }
        public Optional<GrpcDiscoverySnapshot> discovery(String serviceId) { return Optional.empty(); }
        public GrpcDiscoverySnapshot saveDiscovery(GrpcDiscoverySnapshot value) { return value; }
    }

    private static final class TestServers implements ServerStore {
''')

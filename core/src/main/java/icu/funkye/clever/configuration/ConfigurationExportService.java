package icu.funkye.clever.configuration;

import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.a2a.A2AAgentStore;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.PermissionPolicy;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.grpc.GrpcServiceStore;
import icu.funkye.clever.localcatalog.LocalCatalogStore;
import icu.funkye.clever.localcatalog.LocalPromptRecord;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.localcatalog.LocalToolRecord;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.roots.RootRecord;
import icu.funkye.clever.roots.RootService;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Secure ContextForge-shaped configuration export with Clever round-trip extensions. */
public final class ConfigurationExportService {
    public static final Set<String> ENTITY_TYPES =
            Set.of("tools", "gateways", "servers", "prompts", "resources", "roots");

    public record Options(
            Set<String> includeTypes,
            Set<String> excludeTypes,
            Set<String> tags,
            boolean includeInactive,
            boolean includeDependencies) {
        public Options {
            includeTypes = normalizeTypes(includeTypes, "types");
            excludeTypes = normalizeTypes(excludeTypes, "exclude_types");
            tags = Set.copyOf(tags == null ? Set.of() : tags);
        }

        private static Set<String> normalizeTypes(Set<String> input, String field) {
            if (input == null || input.isEmpty()) return Set.of();
            LinkedHashSet<String> result = new LinkedHashSet<>();
            for (String raw : input) {
                String value = raw == null ? "" : raw.trim().toLowerCase(java.util.Locale.ROOT);
                if (!ENTITY_TYPES.contains(value))
                    throw new IllegalArgumentException("Unknown " + field + " entity type: " + raw);
                result.add(value);
            }
            return Set.copyOf(result);
        }
    }

    public static final class ExportSecretUnavailableException extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        public ExportSecretUnavailableException() {
            super("CLEVER_EXPORT_SECRET or CLEVER_ENCRYPTION_KEY is required to export configured upstream secrets");
        }
    }

    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private final RegistryStore registry;
    private final ServerStore servers;
    private final IdentityStore identities;
    private final RootService roots;
    private final LocalCatalogStore localCatalog;
    private final A2AAgentStore a2aAgents;
    private final GrpcServiceStore grpcServices;
    private final String protocolVersion;
    private final String sourceGateway;
    private final ConfigurationExportCrypto crypto;

    public ConfigurationExportService(
            RegistryStore registry,
            ServerStore servers,
            IdentityStore identities,
            RootService roots,
            String protocolVersion,
            String sourceGateway,
            Optional<String> exportSecret) {
        this(registry, servers, identities, roots, null, null, null, protocolVersion, sourceGateway, exportSecret);
    }

    public ConfigurationExportService(
            RegistryStore registry,
            ServerStore servers,
            IdentityStore identities,
            RootService roots,
            LocalCatalogStore localCatalog,
            String protocolVersion,
            String sourceGateway,
            Optional<String> exportSecret) {
        this(
                registry,
                servers,
                identities,
                roots,
                localCatalog,
                null,
                null,
                protocolVersion,
                sourceGateway,
                exportSecret);
    }

    public ConfigurationExportService(
            RegistryStore registry,
            ServerStore servers,
            IdentityStore identities,
            RootService roots,
            LocalCatalogStore localCatalog,
            A2AAgentStore a2aAgents,
            String protocolVersion,
            String sourceGateway,
            Optional<String> exportSecret) {
        this(
                registry,
                servers,
                identities,
                roots,
                localCatalog,
                a2aAgents,
                null,
                protocolVersion,
                sourceGateway,
                exportSecret);
    }

    public ConfigurationExportService(
            RegistryStore registry,
            ServerStore servers,
            IdentityStore identities,
            RootService roots,
            LocalCatalogStore localCatalog,
            A2AAgentStore a2aAgents,
            GrpcServiceStore grpcServices,
            String protocolVersion,
            String sourceGateway,
            Optional<String> exportSecret) {
        this.registry = registry;
        this.servers = servers;
        this.identities = identities;
        this.roots = roots;
        this.localCatalog = localCatalog;
        this.a2aAgents = a2aAgents;
        this.grpcServices = grpcServices;
        this.protocolVersion = protocolVersion;
        this.sourceGateway = sourceGateway;
        this.crypto = exportSecret == null || exportSecret.isEmpty()
                ? null
                : new ConfigurationExportCrypto(exportSecret.orElseThrow());
    }

    public ObjectNode export(Principal principal, Options options) throws Exception {
        return exportInternal(principal, options, Map.of());
    }

    private ObjectNode exportInternal(Principal principal, Options options, Map<String, Set<String>> selections)
            throws Exception {
        Set<String> selected = selectedTypes(options);
        if (selected.contains("roots") && (!principal.managementSession() || !principal.adminBypass())) {
            throw new SecurityException(
                    "Export including roots requires an unrestricted interactive platform administrator");
        }

        LinkedHashMap<String, GatewayRecord> visibleGateways = selected.contains("gateways")
                ? visibleGateways(principal, options, selections.get("gateways"))
                : new LinkedHashMap<>();
        List<ServerRecord> visibleServers = selected.contains("servers")
                ? visibleServers(principal, options, selections.get("servers"))
                : List.of();
        if (options.includeDependencies()
                && selected.contains("servers")
                && !options.excludeTypes().contains("gateways")) {
            addServerGatewayDependencies(principal, options, visibleGateways, visibleServers);
        }
        boolean fullConfigurationExport =
                options.includeTypes().isEmpty() && options.excludeTypes().isEmpty();
        List<A2AAgentRecord> visibleA2AAgents = selected.contains("servers") && a2aAgents != null
                ? visibleA2AAgents(principal, options, visibleServers, fullConfigurationExport)
                : List.of();
        List<GrpcServiceRecord> visibleGrpcServices = selected.contains("servers") && grpcServices != null
                ? visibleGrpcServices(principal, options, visibleServers, fullConfigurationExport)
                : List.of();

        ObjectNode result = JSON.createObjectNode();
        result.put("version", protocolVersion);
        result.put("exported_at", Instant.now().toString());
        result.put("exported_by", exportedBy(principal));
        result.put("source_gateway", sourceGateway);
        result.put("encryption_method", "AES-256-GCM");
        ObjectNode entities = result.putObject("entities");
        List<String> warnings = new ArrayList<>();

        if (selected.contains("tools")) {
            entities.set("tools", exportLocalTools(principal, options, selections.get("tools"), warnings));
        }
        if (selected.contains("gateways") || (options.includeDependencies() && !visibleGateways.isEmpty())) {
            ArrayNode gateways = entities.putArray("gateways");
            for (GatewayRecord gateway : visibleGateways.values()) gateways.add(exportGateway(gateway));
        }
        if (selected.contains("servers")) {
            ArrayNode target = entities.putArray("servers");
            for (ServerRecord server : visibleServers) target.add(exportServer(server));
        }
        if (selected.contains("prompts")) {
            entities.set("prompts", exportLocalPrompts(principal, options, selections.get("prompts"), warnings));
        }
        if (selected.contains("resources")) {
            entities.set("resources", exportLocalResources(principal, options, selections.get("resources"), warnings));
        }
        if (selected.contains("roots")) {
            ArrayNode target = entities.putArray("roots");
            Set<String> rootSelection = selections.get("roots");
            for (RootRecord root : roots.list()) {
                if (!matchesSelection(rootSelection, null, root.name(), root.uri())) continue;
                ObjectNode node = target.addObject();
                node.put("uri", root.uri());
                if (root.name() == null) node.putNull("name");
                else node.put("name", root.name());
            }
        }
        if (!visibleA2AAgents.isEmpty() || !visibleGrpcServices.isEmpty()) {
            ObjectNode extensions = result.putObject("clever_extensions");
            extensions.put("format_version", 1);
            if (!visibleA2AAgents.isEmpty()) {
                ArrayNode target = extensions.putArray("a2a_agents");
                for (A2AAgentRecord agent : visibleA2AAgents) target.add(exportA2AAgent(agent));
            }
            if (!visibleGrpcServices.isEmpty()) {
                ArrayNode target = extensions.putArray("grpc_services");
                for (GrpcServiceRecord service : visibleGrpcServices) target.add(exportGrpcService(service));
            }
        }

        ObjectNode metadata = result.putObject("metadata");
        ObjectNode counts = metadata.putObject("entity_counts");
        entities.properties()
                .iterator()
                .forEachRemaining(
                        entry -> counts.put(entry.getKey(), entry.getValue().size()));
        metadata.set("dependencies", dependencies(visibleGateways, visibleServers));
        ObjectNode exportOptions = metadata.putObject("export_options");
        exportOptions.put("include_inactive", options.includeInactive());
        exportOptions.put("include_dependencies", options.includeDependencies());
        ArrayNode selectedTypes = exportOptions.putArray("selected_types");
        selected.stream().sorted().forEach(selectedTypes::add);
        ArrayNode tags = exportOptions.putArray("filter_tags");
        options.tags().stream().sorted().forEach(tags::add);
        ArrayNode warningArray = metadata.putArray("warnings");
        warnings.stream().distinct().forEach(warningArray::add);
        ObjectNode compatibility = metadata.putObject("clever_compatibility");
        compatibility.put("format_version", 1);
        compatibility.put("federated_children_exported", false);
        compatibility.put("server_symbolic_associations", true);
        compatibility.put("a2a_extension", !visibleA2AAgents.isEmpty());
        compatibility.put("a2a_extension_count", visibleA2AAgents.size());
        compatibility.put("grpc_extension", !visibleGrpcServices.isEmpty());
        compatibility.put("grpc_extension_count", visibleGrpcServices.size());
        return result;
    }

    public ObjectNode exportSelective(
            Principal principal, Map<String, Set<String>> selections, boolean includeDependencies) throws Exception {
        if (selections == null || selections.isEmpty()) {
            throw new IllegalArgumentException("Selective export requires at least one entity selection");
        }
        LinkedHashMap<String, Set<String>> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, Set<String>> entry : selections.entrySet()) {
            String type = entry.getKey() == null ? "" : entry.getKey().trim().toLowerCase(java.util.Locale.ROOT);
            if (!ENTITY_TYPES.contains(type))
                throw new IllegalArgumentException("Unknown selective export entity type: " + entry.getKey());
            LinkedHashSet<String> ids = new LinkedHashSet<>();
            if (entry.getValue() != null)
                for (String raw : entry.getValue()) {
                    if (raw != null && !raw.isBlank()) ids.add(raw.trim());
                }
            normalized.put(type, Set.copyOf(ids));
        }

        ObjectNode result = exportInternal(
                principal,
                new Options(Set.copyOf(normalized.keySet()), Set.of(), Set.of(), true, includeDependencies),
                Map.copyOf(normalized));
        ObjectNode metadata = (ObjectNode) result.path("metadata");
        ObjectNode exportOptions = metadata.withObjectProperty("export_options");
        exportOptions.put("selective", true);
        ObjectNode selectionNode = exportOptions.putObject("entity_selections");
        normalized.forEach((type, values) -> {
            ArrayNode array = selectionNode.putArray(type);
            values.stream().sorted().forEach(array::add);
        });
        return result;
    }

    private static boolean matchesSelection(Set<String> selectors, String id, String name, String uri) {
        if (selectors == null || selectors.isEmpty()) return true;
        return (id != null && selectors.contains(id))
                || (name != null && selectors.contains(name))
                || (uri != null && selectors.contains(uri));
    }

    private Set<String> selectedTypes(Options options) {
        LinkedHashSet<String> selected =
                new LinkedHashSet<>(options.includeTypes().isEmpty() ? ENTITY_TYPES : options.includeTypes());
        selected.removeAll(options.excludeTypes());
        return Set.copyOf(selected);
    }

    private LinkedHashMap<String, GatewayRecord> visibleGateways(
            Principal principal, Options options, Set<String> selection) throws Exception {
        LinkedHashMap<String, GatewayRecord> result = new LinkedHashMap<>();
        for (GatewayRecord gateway : registry.listGateways()) {
            if (!matchesSelection(selection, gateway.id(), gateway.name(), null)) continue;
            if (!options.includeInactive() && !gateway.enabled()) continue;
            if (!options.tags().isEmpty()) continue; // Gateway tags are not yet persisted in Clever 0.3.
            if (!PermissionPolicy.can(
                    principal, "gateways.read", gateway.visibility(), gateway.teamId(), gateway.ownerId())) continue;
            result.put(gateway.id(), gateway);
        }
        return result;
    }

    private List<ServerRecord> visibleServers(Principal principal, Options options, Set<String> selection)
            throws Exception {
        List<ServerRecord> result = new ArrayList<>();
        for (ServerRecord server : servers.list()) {
            if (!matchesSelection(selection, server.id(), server.name(), null)) continue;
            if (!options.includeInactive() && !server.enabled()) continue;
            if (!matchesTags(server.tags(), options.tags())) continue;
            if (!PermissionPolicy.can(
                    principal, "servers.read", server.visibility(), server.teamId(), server.ownerId())) continue;
            result.add(server);
        }
        return List.copyOf(result);
    }

    private void addServerGatewayDependencies(
            Principal principal, Options options, Map<String, GatewayRecord> target, List<ServerRecord> selectedServers)
            throws Exception {
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (ServerRecord server : selectedServers) {
            for (String id : server.toolIds())
                registry.getTool(id).map(ToolRecord::gatewayId).ifPresent(ids::add);
            for (String id : server.resourceIds())
                registry.getResource(id).map(ResourceRecord::gatewayId).ifPresent(ids::add);
            for (String id : server.promptIds())
                registry.getPrompt(id).map(PromptRecord::gatewayId).ifPresent(ids::add);
        }
        for (String gatewayId : ids) {
            if (gatewayId == null || target.containsKey(gatewayId)) continue;
            GatewayRecord gateway = registry.getGateway(gatewayId).orElse(null);
            if (gateway == null || (!options.includeInactive() && !gateway.enabled())) continue;
            if (!PermissionPolicy.can(
                    principal, "gateways.read", gateway.visibility(), gateway.teamId(), gateway.ownerId())) continue;
            target.put(gateway.id(), gateway);
        }
    }

    private ObjectNode exportGateway(GatewayRecord gateway) throws Exception {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", gateway.id());
        node.put("name", gateway.name());
        node.put("url", gateway.url());
        node.put("transport", gateway.transport());
        node.put("auth_type", gateway.authType());
        node.put("gateway_mode", gateway.mode().wireValue());
        node.put("is_active", gateway.enabled());
        node.put("enabled", gateway.enabled());
        node.put("visibility", gateway.visibility().wireValue());
        nullable(node, "team_id", gateway.teamId());
        appendOwner(node, gateway.ownerId());
        ArrayNode remove = node.putArray("remove_headers");
        gateway.removeHeaders().forEach(remove::add);

        ObjectNode secret = JSON.createObjectNode();
        if (!gateway.addHeaders().isEmpty()) {
            ObjectNode headers = secret.putObject("add_headers");
            gateway.addHeaders().forEach(headers::put);
            node.put("auth_value", requireCrypto().encrypt(headers.toString()));
        }
        if (gateway.oauthConfig() != null && !gateway.oauthConfig().isEmpty()) {
            secret.set("oauth_config", gateway.oauthConfig());
        }
        if (!secret.isEmpty()) {
            node.put("clever_secret_format", "clever-gateway-v1");
            node.put("clever_secret_envelope", requireCrypto().encrypt(secret.toString()));
        }
        return node;
    }

    private ObjectNode exportServer(ServerRecord server) throws Exception {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", server.id());
        node.put("name", server.name());
        if (server.description() == null) node.putNull("description");
        else node.put("description", server.description());
        if (server.icon() == null) node.putNull("icon");
        else node.put("icon", server.icon());
        node.put("is_active", server.enabled());
        node.put("enabled", server.enabled());
        node.put("visibility", server.visibility().wireValue());
        nullable(node, "team_id", server.teamId());
        appendOwner(node, server.ownerId());
        ArrayNode tags = node.putArray("tags");
        server.tags().forEach(tags::add);
        ids(node, "tool_ids", server.toolIds());
        ids(node, "associated_tools", server.toolIds());
        ids(node, "associated_resources", server.resourceIds());
        ids(node, "associated_prompts", server.promptIds());
        ids(node, "associated_a2a_agents", server.a2aAgentIds());
        ids(node, "associated_grpc_services", server.grpcServiceIds());
        ObjectNode endpoints = node.putObject("clever_endpoints");
        endpoints.put("mcp", "/servers/" + server.id() + "/mcp");
        node.set("clever_associations", symbolicAssociations(server));
        return node;
    }

    private ObjectNode symbolicAssociations(ServerRecord server) throws Exception {
        ObjectNode root = JSON.createObjectNode();
        ArrayNode tools = root.putArray("tools");
        for (String id : server.toolIds()) {
            ToolRecord federated = registry.getTool(id).orElse(null);
            LocalToolRecord local =
                    localCatalog == null ? null : localCatalog.getTool(id).orElse(null);
            ensureUnambiguousAssociation("Tool", id, federated != null, local != null);
            if (federated != null) {
                ObjectNode n = tools.addObject();
                gatewayDescriptor(n, federated.id(), federated.gatewayId(), federated.name(), null);
            } else if (local != null) {
                localDescriptor(tools.addObject(), local.id(), local.name(), null);
            } else {
                throw new IllegalStateException("Virtual Server references an unresolved Tool: " + id);
            }
        }
        ArrayNode resources = root.putArray("resources");
        for (String id : server.resourceIds()) {
            ResourceRecord federated = registry.getResource(id).orElse(null);
            LocalResourceRecord local =
                    localCatalog == null ? null : localCatalog.getResource(id).orElse(null);
            ensureUnambiguousAssociation("Resource", id, federated != null, local != null);
            if (federated != null) {
                ObjectNode n = resources.addObject();
                gatewayDescriptor(n, federated.id(), federated.gatewayId(), federated.name(), federated.uri());
            } else if (local != null) {
                localDescriptor(resources.addObject(), local.id(), local.name(), local.uri());
            } else {
                throw new IllegalStateException("Virtual Server references an unresolved Resource: " + id);
            }
        }
        ArrayNode prompts = root.putArray("prompts");
        for (String id : server.promptIds()) {
            PromptRecord federated = registry.getPrompt(id).orElse(null);
            LocalPromptRecord local =
                    localCatalog == null ? null : localCatalog.getPrompt(id).orElse(null);
            ensureUnambiguousAssociation("Prompt", id, federated != null, local != null);
            if (federated != null) {
                ObjectNode n = prompts.addObject();
                gatewayDescriptor(n, federated.id(), federated.gatewayId(), federated.name(), null);
            } else if (local != null) {
                localDescriptor(prompts.addObject(), local.id(), local.name(), null);
            } else {
                throw new IllegalStateException("Virtual Server references an unresolved Prompt: " + id);
            }
        }
        ArrayNode agents = root.putArray("a2a_agents");
        for (String id : server.a2aAgentIds()) {
            A2AAgentRecord agent = a2aAgents == null ? null : a2aAgents.get(id).orElse(null);
            if (agent == null)
                throw new IllegalStateException("Virtual Server references an unresolved A2A Agent: " + id);
            ObjectNode descriptor = agents.addObject();
            descriptor.put("provider", "a2a");
            descriptor.put("id", agent.id());
            descriptor.put("name", agent.name());
        }
        ArrayNode grpc = root.putArray("grpc_services");
        for (String id : server.grpcServiceIds()) {
            GrpcServiceRecord service =
                    grpcServices == null ? null : grpcServices.get(id).orElse(null);
            if (service == null)
                throw new IllegalStateException("Virtual Server references an unresolved gRPC Service: " + id);
            ObjectNode descriptor = grpc.addObject();
            descriptor.put("provider", "grpc");
            descriptor.put("id", service.id());
            descriptor.put("name", service.name());
        }
        return root;
    }

    private static void ensureUnambiguousAssociation(String type, String id, boolean federated, boolean local) {
        if (federated && local) {
            throw new IllegalStateException(
                    "Virtual Server " + type + " association is ambiguous across providers: " + id);
        }
    }

    private void gatewayDescriptor(ObjectNode target, String id, String gatewayId, String name, String uri)
            throws Exception {
        target.put("provider", "gateway");
        target.put("id", id);
        nullable(target, "gateway_id", gatewayId);
        nullable(target, "name", name);
        nullable(target, "uri", uri);
        if (gatewayId != null) {
            GatewayRecord gateway = registry.getGateway(gatewayId).orElse(null);
            if (gateway == null)
                throw new IllegalStateException("Federated association references a missing Gateway: " + gatewayId);
            nullable(target, "gateway_name", gateway.name());
        }
    }

    private static void localDescriptor(ObjectNode target, String id, String name, String uri) {
        target.put("provider", "local");
        target.put("id", id);
        nullable(target, "gateway_id", null);
        nullable(target, "gateway_name", null);
        nullable(target, "name", name);
        nullable(target, "uri", uri);
    }

    private List<A2AAgentRecord> visibleA2AAgents(
            Principal principal, Options options, List<ServerRecord> selectedServers, boolean fullConfigurationExport)
            throws Exception {
        if (a2aAgents == null) return List.of();
        LinkedHashSet<String> dependencyIds = new LinkedHashSet<>();
        if (!fullConfigurationExport && options.includeDependencies()) {
            for (ServerRecord server : selectedServers) dependencyIds.addAll(server.a2aAgentIds());
        }
        List<A2AAgentRecord> result = new ArrayList<>();
        for (A2AAgentRecord agent : a2aAgents.list(options.includeInactive())) {
            if (!fullConfigurationExport && !dependencyIds.contains(agent.id())) continue;
            if (!matchesTags(agent.tags(), options.tags())) continue;
            if (!PermissionPolicy.can(principal, "a2a.read", agent.visibility(), agent.teamId(), agent.ownerId()))
                continue;
            result.add(agent);
        }
        return List.copyOf(result);
    }

    private List<GrpcServiceRecord> visibleGrpcServices(
            Principal principal, Options options, List<ServerRecord> selectedServers, boolean fullConfigurationExport)
            throws Exception {
        if (grpcServices == null) return List.of();
        LinkedHashSet<String> dependencyIds = new LinkedHashSet<>();
        if (!fullConfigurationExport && options.includeDependencies()) {
            for (ServerRecord server : selectedServers) dependencyIds.addAll(server.grpcServiceIds());
        }
        List<GrpcServiceRecord> result = new ArrayList<>();
        for (GrpcServiceRecord service : grpcServices.list(options.includeInactive())) {
            if (!fullConfigurationExport && !dependencyIds.contains(service.id())) continue;
            if (!matchesTags(service.tags(), options.tags())) continue;
            if (!PermissionPolicy.can(
                    principal, "grpc.read", service.visibility(), service.teamId(), service.ownerId())) continue;
            result.add(service);
        }
        return List.copyOf(result);
    }

    private ObjectNode exportGrpcService(GrpcServiceRecord service) throws Exception {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", service.id());
        node.put("name", service.name());
        node.put("target", service.target());
        nullable(node, "description", service.description());
        node.put("reflection_enabled", service.reflectionEnabled());
        node.put("tls_enabled", service.tlsEnabled());
        nullable(node, "tls_cert_path", service.tlsCertPath());
        nullable(node, "tls_key_path", service.tlsKeyPath());
        ArrayNode tags = node.putArray("tags");
        service.tags().forEach(tags::add);
        if (service.timeoutMs() == null) node.putNull("timeout_ms");
        else node.put("timeout_ms", service.timeoutMs());
        if (service.maxMessageBytes() == null) node.putNull("max_message_bytes");
        else node.put("max_message_bytes", service.maxMessageBytes());
        node.put("enabled", service.enabled());
        node.put("is_active", service.enabled());
        node.put("visibility", service.visibility().wireValue());
        nullable(node, "team_id", service.teamId());
        appendOwner(node, service.ownerId());
        if (service.metadataConfigured()) {
            ObjectNode secret = JSON.createObjectNode();
            secret.set("grpc_metadata", service.grpcMetadata());
            node.put("clever_secret_format", "clever-grpc-service-v1");
            node.put("clever_secret_envelope", requireCrypto().encrypt(secret.toString()));
        }
        return node;
    }

    private ObjectNode exportA2AAgent(A2AAgentRecord agent) throws Exception {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", agent.id());
        node.put("name", agent.name());
        node.put("endpoint_url", agent.endpointUrl());
        node.put("agent_type", agent.agentType());
        node.put("protocol_version", agent.protocolVersion());
        nullable(node, "description", agent.description());
        ArrayNode passthrough = node.putArray("passthrough_headers");
        agent.passthroughHeaders().forEach(passthrough::add);
        nullable(node, "auth_type", agent.authType());
        ArrayNode tags = node.putArray("tags");
        agent.tags().forEach(tags::add);
        if (agent.timeoutMs() == null) node.putNull("timeout_ms");
        else node.put("timeout_ms", agent.timeoutMs());
        node.put("enabled", agent.enabled());
        node.put("is_active", agent.enabled());
        node.put("visibility", agent.visibility().wireValue());
        nullable(node, "team_id", agent.teamId());
        appendOwner(node, agent.ownerId());
        if (agent.authConfig() != null
                && !agent.authConfig().isNull()
                && !agent.authConfig().isEmpty()) {
            ObjectNode secret = JSON.createObjectNode();
            secret.set("auth_config", agent.authConfig());
            node.put("clever_secret_format", "clever-a2a-agent-v1");
            node.put("clever_secret_envelope", requireCrypto().encrypt(secret.toString()));
        }
        return node;
    }

    private ArrayNode exportLocalTools(
            Principal principal, Options options, Set<String> selection, List<String> warnings) throws Exception {
        ArrayNode result = JSON.createArrayNode();
        if (localCatalog != null) {
            for (LocalToolRecord tool : localCatalog.listTools(options.includeInactive())) {
                if (!matchesSelection(selection, tool.id(), tool.name(), null)) continue;
                if (!matchesJsonTags(tool.tags(), options.tags())) continue;
                if (!PermissionPolicy.can(principal, "tools.read", tool.visibility(), tool.teamId(), tool.ownerId()))
                    continue;
                ObjectNode node = result.addObject();
                node.put("id", tool.id());
                node.put("name", tool.name());
                nullable(node, "displayName", tool.displayName());
                nullable(node, "url", tool.url());
                node.put("integration_type", "REST");
                node.put("request_type", tool.requestType());
                nullable(node, "description", tool.description());
                if (tool.inputSchema() != null) node.set("input_schema", tool.inputSchema());
                if (tool.outputSchema() != null) node.set("output_schema", tool.outputSchema());
                if (tool.annotations() != null) node.set("annotations", tool.annotations());
                nullable(node, "jsonpath_filter", tool.jsonPathFilter());
                if (tool.tags() != null) node.set("tags", tool.tags());
                else node.putArray("tags");
                if (tool.rateLimit() != null) node.put("rate_limit", tool.rateLimit());
                if (tool.timeoutMs() != null) {
                    node.put("timeout", tool.timeoutMs());
                    node.put("timeout_ms", tool.timeoutMs());
                }
                nullable(node, "base_url", tool.baseUrl());
                nullable(node, "path_template", tool.pathTemplate());
                node.set("query_mapping", tool.queryMapping() == null ? JSON.createObjectNode() : tool.queryMapping());
                node.set(
                        "header_mapping",
                        tool.headerMapping() == null ? JSON.createObjectNode() : tool.headerMapping());
                node.set(
                        "cookie_mapping",
                        tool.cookieMapping() == null ? JSON.createObjectNode() : tool.cookieMapping());
                nullable(node, "body_mode", tool.bodyMode());
                nullable(node, "body_argument", tool.bodyArgument());
                nullable(node, "body_content_type", tool.bodyContentType());
                node.put("expose_passthrough", tool.exposePassthrough());
                node.set("allowlist", tool.allowlist() == null ? JSON.createArrayNode() : tool.allowlist());
                node.set(
                        "plugin_chain_pre",
                        tool.pluginChainPre() == null ? JSON.createArrayNode() : tool.pluginChainPre());
                node.set(
                        "plugin_chain_post",
                        tool.pluginChainPost() == null ? JSON.createArrayNode() : tool.pluginChainPost());
                node.put("is_active", tool.enabled());
                node.put("enabled", tool.enabled());
                node.put("visibility", tool.visibility().wireValue());
                nullable(node, "team_id", tool.teamId());
                appendOwner(node, tool.ownerId());
                if (tool.authType() != null) node.put("auth_type", tool.authType());
                ObjectNode secret = JSON.createObjectNode();
                if (tool.headers() != null && !tool.headers().isEmpty()) secret.set("headers", tool.headers());
                if (tool.authConfig() != null && !tool.authConfig().isEmpty()) {
                    secret.set("auth_config", tool.authConfig());
                    node.put(
                            "auth_value",
                            requireCrypto().encrypt(tool.authConfig().toString()));
                }
                if (!secret.isEmpty()) {
                    node.put("clever_secret_format", "clever-local-tool-v1");
                    node.put("clever_secret_envelope", requireCrypto().encrypt(secret.toString()));
                }
            }
        }
        if (registry.listTools(options.includeInactive()).stream().anyMatch(t -> t.gatewayId() != null)) {
            warnings.add(
                    "Federated MCP tools are intentionally excluded; they are re-discovered from exported gateways");
        }
        return result;
    }

    private ArrayNode exportLocalResources(
            Principal principal, Options options, Set<String> selection, List<String> warnings) throws Exception {
        ArrayNode result = JSON.createArrayNode();
        if (localCatalog != null) {
            for (LocalResourceRecord resource : localCatalog.listResources(options.includeInactive())) {
                if (!matchesSelection(selection, resource.id(), resource.name(), resource.uri())) continue;
                if (!matchesJsonTags(resource.tags(), options.tags())) continue;
                if (!PermissionPolicy.can(
                        principal, "resources.read", resource.visibility(), resource.teamId(), resource.ownerId()))
                    continue;
                ObjectNode node = result.addObject();
                node.put("id", resource.id());
                node.put("name", resource.name());
                node.put("uri", resource.uri());
                nullable(node, "description", resource.description());
                nullable(node, "mime_type", resource.mimeType());
                nullable(node, "content", resource.content());
                if (resource.tags() != null) node.set("tags", resource.tags());
                else node.putArray("tags");
                node.put("is_active", resource.enabled());
                node.put("enabled", resource.enabled());
                node.put("visibility", resource.visibility().wireValue());
                nullable(node, "team_id", resource.teamId());
                appendOwner(node, resource.ownerId());
            }
        }
        if (registry.listResources(options.includeInactive()).stream().anyMatch(r -> r.gatewayId() != null)) {
            warnings.add(
                    "Federated MCP resources are intentionally excluded; they are re-discovered from exported gateways");
        }
        return result;
    }

    private ArrayNode exportLocalPrompts(
            Principal principal, Options options, Set<String> selection, List<String> warnings) throws Exception {
        ArrayNode result = JSON.createArrayNode();
        if (localCatalog != null) {
            for (LocalPromptRecord prompt : localCatalog.listPrompts(options.includeInactive())) {
                if (!matchesSelection(selection, prompt.id(), prompt.name(), null)) continue;
                if (!matchesJsonTags(prompt.tags(), options.tags())) continue;
                if (!PermissionPolicy.can(
                        principal, "prompts.read", prompt.visibility(), prompt.teamId(), prompt.ownerId())) continue;
                ObjectNode node = result.addObject();
                node.put("id", prompt.id());
                node.put("name", prompt.name());
                nullable(node, "display_name", prompt.displayName());
                nullable(node, "description", prompt.description());
                node.put("template", prompt.template());
                if (prompt.arguments() != null) node.set("arguments", prompt.arguments());
                else node.putArray("arguments");
                if (prompt.tags() != null) node.set("tags", prompt.tags());
                else node.putArray("tags");
                node.put("is_active", prompt.enabled());
                node.put("enabled", prompt.enabled());
                node.put("visibility", prompt.visibility().wireValue());
                nullable(node, "team_id", prompt.teamId());
                appendOwner(node, prompt.ownerId());
            }
        }
        if (registry.listPrompts(options.includeInactive()).stream().anyMatch(p -> p.gatewayId() != null)) {
            warnings.add(
                    "Federated MCP prompts are intentionally excluded; they are re-discovered from exported gateways");
        }
        return result;
    }

    private static boolean matchesJsonTags(tools.jackson.databind.JsonNode tags, Set<String> filterTags) {
        if (filterTags.isEmpty()) return true;
        if (tags == null || !tags.isArray()) return false;
        for (tools.jackson.databind.JsonNode tag : tags) {
            if (tag.isTextual() && filterTags.contains(tag.asText())) return true;
        }
        return false;
    }

    private ObjectNode dependencies(Map<String, GatewayRecord> gateways, List<ServerRecord> selectedServers)
            throws Exception {
        ObjectNode result = JSON.createObjectNode();
        ObjectNode serverTools = result.putObject("servers_to_tools");
        ObjectNode serverResources = result.putObject("servers_to_resources");
        ObjectNode serverPrompts = result.putObject("servers_to_prompts");
        ObjectNode serverA2A = result.putObject("servers_to_a2a_agents");
        ObjectNode serverGateways = result.putObject("servers_to_gateways");
        for (ServerRecord server : selectedServers) {
            ids(serverTools, server.name(), server.toolIds());
            ids(serverResources, server.name(), server.resourceIds());
            ids(serverPrompts, server.name(), server.promptIds());
            ids(serverA2A, server.name(), server.a2aAgentIds());
            LinkedHashSet<String> gatewayIds = new LinkedHashSet<>();
            for (String id : server.toolIds())
                registry.getTool(id).map(ToolRecord::gatewayId).ifPresent(gatewayIds::add);
            for (String id : server.resourceIds())
                registry.getResource(id).map(ResourceRecord::gatewayId).ifPresent(gatewayIds::add);
            for (String id : server.promptIds())
                registry.getPrompt(id).map(PromptRecord::gatewayId).ifPresent(gatewayIds::add);
            ArrayNode names = serverGateways.putArray(server.name());
            gatewayIds.stream()
                    .map(gateways::get)
                    .filter(java.util.Objects::nonNull)
                    .map(GatewayRecord::name)
                    .sorted()
                    .forEach(names::add);
        }
        return result;
    }

    private String exportedBy(Principal principal) throws Exception {
        if (principal.subject() == null || identities == null)
            return principal.subject() == null ? "unknown" : principal.subject();
        Optional<UserRecord> user = identities.findUserById(principal.subject());
        if (user.isEmpty()) return principal.subject();
        if (user.get().email() != null && !user.get().email().isBlank())
            return user.get().email();
        return user.get().username();
    }

    private void appendOwner(ObjectNode node, String ownerId) throws Exception {
        nullable(node, "owner_id", ownerId);
        if (ownerId == null || identities == null) {
            node.putNull("owner_email");
            return;
        }
        Optional<UserRecord> owner = identities.findUserById(ownerId);
        nullable(node, "owner_email", owner.map(UserRecord::email).orElse(null));
    }

    private ConfigurationExportCrypto requireCrypto() {
        if (crypto == null) throw new ExportSecretUnavailableException();
        return crypto;
    }

    private static boolean matchesTags(List<String> entityTags, Set<String> filterTags) {
        if (filterTags.isEmpty()) return true;
        for (String tag : entityTags) if (filterTags.contains(tag)) return true;
        return false;
    }

    private static void ids(ObjectNode node, String field, Set<String> values) {
        ArrayNode array = node.putArray(field);
        values.stream().sorted().forEach(array::add);
    }

    private static void nullable(ObjectNode node, String field, String value) {
        if (value == null) node.putNull(field);
        else node.put(field, value);
    }
}

from pathlib import Path


def replace_once(path, old, new):
    p = Path(path)
    text = p.read_text()
    count = text.count(old)
    if count != 1:
        raise SystemExit(f"expected one anchor in {path}, found {count}")
    p.write_text(text.replace(old, new, 1))


path = "core/src/main/java/icu/funkye/clever/configuration/ConfigurationExportService.java"
replace_once(path,
'''import icu.funkye.clever.auth.UserRecord;
''',
'''import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.grpc.GrpcServiceStore;
''')
replace_once(path,
'''    private final A2AAgentStore a2aAgents;
    private final String protocolVersion;
''',
'''    private final A2AAgentStore a2aAgents;
    private final GrpcServiceStore grpcServices;
    private final String protocolVersion;
''')
replace_once(path,
'''        this(registry, servers, identities, roots, null, null, protocolVersion, sourceGateway, exportSecret);
''',
'''        this(registry, servers, identities, roots, null, null, null, protocolVersion, sourceGateway, exportSecret);
''')
replace_once(path,
'''        this(registry, servers, identities, roots, localCatalog, null, protocolVersion, sourceGateway, exportSecret);
''',
'''        this(registry, servers, identities, roots, localCatalog, null, null, protocolVersion, sourceGateway, exportSecret);
''')
old_ctor = '''    public ConfigurationExportService(RegistryStore registry, ServerStore servers, IdentityStore identities,
                                      RootService roots, LocalCatalogStore localCatalog, A2AAgentStore a2aAgents,
                                      String protocolVersion, String sourceGateway, Optional<String> exportSecret) {
        this.registry = registry;
        this.servers = servers;
        this.identities = identities;
        this.roots = roots;
        this.localCatalog = localCatalog;
        this.a2aAgents = a2aAgents;
        this.protocolVersion = protocolVersion;
        this.sourceGateway = sourceGateway;
        this.crypto = exportSecret == null || exportSecret.isEmpty()
                ? null : new ConfigurationExportCrypto(exportSecret.orElseThrow());
    }
'''
new_ctor = '''    public ConfigurationExportService(RegistryStore registry, ServerStore servers, IdentityStore identities,
                                      RootService roots, LocalCatalogStore localCatalog, A2AAgentStore a2aAgents,
                                      String protocolVersion, String sourceGateway, Optional<String> exportSecret) {
        this(registry, servers, identities, roots, localCatalog, a2aAgents, null,
                protocolVersion, sourceGateway, exportSecret);
    }

    public ConfigurationExportService(RegistryStore registry, ServerStore servers, IdentityStore identities,
                                      RootService roots, LocalCatalogStore localCatalog, A2AAgentStore a2aAgents,
                                      GrpcServiceStore grpcServices, String protocolVersion, String sourceGateway,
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
                ? null : new ConfigurationExportCrypto(exportSecret.orElseThrow());
    }
'''
replace_once(path, old_ctor, new_ctor)

replace_once(path,
'''        List<A2AAgentRecord> visibleA2AAgents = selected.contains("servers") && a2aAgents != null
                ? visibleA2AAgents(principal, options, visibleServers, fullConfigurationExport) : List.of();

        ObjectNode result = JSON.createObjectNode();
''',
'''        List<A2AAgentRecord> visibleA2AAgents = selected.contains("servers") && a2aAgents != null
                ? visibleA2AAgents(principal, options, visibleServers, fullConfigurationExport) : List.of();
        List<GrpcServiceRecord> visibleGrpcServices = selected.contains("servers") && grpcServices != null
                ? visibleGrpcServices(principal, options, visibleServers, fullConfigurationExport) : List.of();

        ObjectNode result = JSON.createObjectNode();
''')
replace_once(path,
'''        if (!visibleA2AAgents.isEmpty()) {
            ObjectNode extensions = result.putObject("clever_extensions");
            extensions.put("format_version", 1);
            ArrayNode target = extensions.putArray("a2a_agents");
            for (A2AAgentRecord agent : visibleA2AAgents) target.add(exportA2AAgent(agent));
        }
''',
'''        if (!visibleA2AAgents.isEmpty() || !visibleGrpcServices.isEmpty()) {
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
''')
replace_once(path,
'''        compatibility.put("a2a_extension", !visibleA2AAgents.isEmpty());
        compatibility.put("a2a_extension_count", visibleA2AAgents.size());
        return result;
''',
'''        compatibility.put("a2a_extension", !visibleA2AAgents.isEmpty());
        compatibility.put("a2a_extension_count", visibleA2AAgents.size());
        compatibility.put("grpc_extension", !visibleGrpcServices.isEmpty());
        compatibility.put("grpc_extension_count", visibleGrpcServices.size());
        return result;
''')
replace_once(path,
'''        ids(node, "associated_a2a_agents", server.a2aAgentIds());
        ObjectNode endpoints = node.putObject("clever_endpoints");
''',
'''        ids(node, "associated_a2a_agents", server.a2aAgentIds());
        ids(node, "associated_grpc_services", server.grpcServiceIds());
        ObjectNode endpoints = node.putObject("clever_endpoints");
''')
replace_once(path,
'''        ArrayNode agents = root.putArray("a2a_agents");
        for (String id : server.a2aAgentIds()) {
            A2AAgentRecord agent = a2aAgents == null ? null : a2aAgents.get(id).orElse(null);
            if (agent == null) throw new IllegalStateException("Virtual Server references an unresolved A2A Agent: " + id);
            ObjectNode descriptor = agents.addObject();
            descriptor.put("provider", "a2a");
            descriptor.put("id", agent.id());
            descriptor.put("name", agent.name());
        }
        return root;
''',
'''        ArrayNode agents = root.putArray("a2a_agents");
        for (String id : server.a2aAgentIds()) {
            A2AAgentRecord agent = a2aAgents == null ? null : a2aAgents.get(id).orElse(null);
            if (agent == null) throw new IllegalStateException("Virtual Server references an unresolved A2A Agent: " + id);
            ObjectNode descriptor = agents.addObject();
            descriptor.put("provider", "a2a");
            descriptor.put("id", agent.id());
            descriptor.put("name", agent.name());
        }
        ArrayNode grpc = root.putArray("grpc_services");
        for (String id : server.grpcServiceIds()) {
            GrpcServiceRecord service = grpcServices == null ? null : grpcServices.get(id).orElse(null);
            if (service == null) throw new IllegalStateException("Virtual Server references an unresolved gRPC Service: " + id);
            ObjectNode descriptor = grpc.addObject();
            descriptor.put("provider", "grpc");
            descriptor.put("id", service.id());
            descriptor.put("name", service.name());
        }
        return root;
''')
insert_anchor = '''    private ObjectNode exportA2AAgent(A2AAgentRecord agent) throws Exception {
'''
insert = '''    private List<GrpcServiceRecord> visibleGrpcServices(Principal principal, Options options,
                                                       List<ServerRecord> selectedServers,
                                                       boolean fullConfigurationExport) throws Exception {
        if (grpcServices == null) return List.of();
        LinkedHashSet<String> dependencyIds = new LinkedHashSet<>();
        if (!fullConfigurationExport && options.includeDependencies()) {
            for (ServerRecord server : selectedServers) dependencyIds.addAll(server.grpcServiceIds());
        }
        List<GrpcServiceRecord> result = new ArrayList<>();
        for (GrpcServiceRecord service : grpcServices.list(options.includeInactive())) {
            if (!fullConfigurationExport && !dependencyIds.contains(service.id())) continue;
            if (!matchesTags(service.tags(), options.tags())) continue;
            if (!PermissionPolicy.can(principal, "grpc.read", service.visibility(), service.teamId(), service.ownerId())) continue;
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
        if (service.timeoutMs() == null) node.putNull("timeout_ms"); else node.put("timeout_ms", service.timeoutMs());
        if (service.maxMessageBytes() == null) node.putNull("max_message_bytes"); else node.put("max_message_bytes", service.maxMessageBytes());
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
'''
replace_once(path, insert_anchor, insert)

# Application wires the same durable JDBC gRPC store into export.
app = "core/src/main/java/icu/funkye/clever/CleverApplication.java"
replace_once(app,
'''        ConfigurationExportService configurationExports = new ConfigurationExportService(
                store, serverStore, identities, roots, localCatalog, a2aAgents, config.mcpProtocolVersion(), sourceGateway,
                config.effectiveExportSecret());
''',
'''        ConfigurationExportService configurationExports = new ConfigurationExportService(
                store, serverStore, identities, roots, localCatalog, a2aAgents, grpcServices,
                config.mcpProtocolVersion(), sourceGateway, config.effectiveExportSecret());
''')

# Tests: add a tiny store and prove metadata encryption + selection boundaries.
test = "core/src/test/java/icu/funkye/clever/configuration/ConfigurationExportServiceTest.java"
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
    void rootsRequireInteractiveUnrestrictedAdministrator() {
''',
'''    @Test
    void grpcServerDependencyUsesExtensionAndEncryptsMetadata() throws Exception {
        GrpcServiceRecord grpc = grpc("grpc-1", "payments", JSON.createObjectNode().put("authorization", "Bearer grpc-super-secret"));
        ServerRecord server = new ServerRecord("s1", "grpc-server", null, null, List.of(), true, Visibility.PRIVATE,
                null, "bootstrap", Set.of(), Set.of(), Set.of(), Set.of(), Set.of("grpc-1"), 1, 1, 0);
        ConfigurationExportService service = service(
                new TestRegistry(List.of(), List.of(), List.of(), List.of()), List.of(server), Optional.of("portable-secret"),
                null, null, new TestGrpcServices(List.of(grpc)));

        ObjectNode export = service.export(Principal.bootstrap(), options("servers"));
        assertThat(export.path("entities").has("grpc_services")).isFalse();
        assertThat(export.path("clever_extensions").path("grpc_services")).hasSize(1);
        ObjectNode item = (ObjectNode) export.path("clever_extensions").path("grpc_services").get(0);
        assertThat(item.path("target").asText()).isEqualTo("grpc.example:443");
        assertThat(item.has("grpc_metadata")).isFalse();
        assertThat(export.toString()).doesNotContain("grpc-super-secret");
        assertThat(item.path("clever_secret_format").asText()).isEqualTo("clever-grpc-service-v1");
        assertThat(new ConfigurationExportCrypto("portable-secret").decrypt(item.path("clever_secret_envelope").asText()))
                .contains("grpc-super-secret");
        ObjectNode association = (ObjectNode) export.path("entities").path("servers").get(0)
                .path("clever_associations").path("grpc_services").get(0);
        assertThat(association.path("provider").asText()).isEqualTo("grpc");
        assertThat(association.path("name").asText()).isEqualTo("payments");
        assertThat(export.path("metadata").path("clever_compatibility").path("grpc_extension_count").asInt()).isEqualTo(1);
    }

    @Test
    void selectiveServerExportDoesNotTouchUnreferencedGrpcSecrets() throws Exception {
        GrpcServiceRecord selectedGrpc = grpc("grpc-1", "selected", null);
        GrpcServiceRecord secretGrpc = grpc("grpc-2", "ignored", JSON.createObjectNode().put("x-api-key", "unselected-grpc-secret"));
        ServerRecord selected = new ServerRecord("s1", "selected-server", null, null, List.of(), true, Visibility.PRIVATE,
                null, "bootstrap", Set.of(), Set.of(), Set.of(), Set.of(), Set.of("grpc-1"), 1, 1, 0);
        ServerRecord ignored = new ServerRecord("s2", "ignored-server", null, null, List.of(), true, Visibility.PRIVATE,
                null, "bootstrap", Set.of(), Set.of(), Set.of(), Set.of(), Set.of("grpc-2"), 1, 1, 0);
        ConfigurationExportService service = service(
                new TestRegistry(List.of(), List.of(), List.of(), List.of()), List.of(selected, ignored), Optional.empty(),
                null, null, new TestGrpcServices(List.of(selectedGrpc, secretGrpc)));

        ObjectNode export = service.exportSelective(Principal.bootstrap(), Map.of("servers", Set.of("s1")), true);
        assertThat(export.path("clever_extensions").path("grpc_services")).hasSize(1);
        assertThat(export.path("clever_extensions").path("grpc_services").get(0).path("name").asText()).isEqualTo("selected");
        assertThat(export.toString()).doesNotContain("ignored").doesNotContain("unselected-grpc-secret");
    }

    @Test
    void rootsRequireInteractiveUnrestrictedAdministrator() {
''')
replace_once(test,
'''        return new ConfigurationExportService(registry, new TestServers(servers), null, null, localCatalog, a2aAgents,
                "2026-07-28", "https://clever.example", secret);
    }

    private static ConfigurationExportService.Options options(String... types) {
''',
'''        return service(registry, servers, secret, localCatalog, a2aAgents, null);
    }

    private static ConfigurationExportService service(TestRegistry registry, List<ServerRecord> servers,
                                                       Optional<String> secret,
                                                       icu.funkye.clever.localcatalog.LocalCatalogStore localCatalog,
                                                       A2AAgentStore a2aAgents, GrpcServiceStore grpcServices) {
        return new ConfigurationExportService(registry, new TestServers(servers), null, null, localCatalog, a2aAgents,
                grpcServices, "2026-07-28", "https://clever.example", secret);
    }

    private static GrpcServiceRecord grpc(String id, String name, ObjectNode metadata) {
        return new GrpcServiceRecord(id, name, "grpc.example:443", "grpc service", true, true,
                null, null, metadata, List.of("grpc"), 5_000L, 4L * 1024 * 1024, true,
                Visibility.PRIVATE, null, "bootstrap", 1, 1, 0);
    }

    private static ConfigurationExportService.Options options(String... types) {
''')
replace_once(test,
'''    private record TestServers(List<ServerRecord> values) implements ServerStore {
''',
'''    private record TestGrpcServices(List<GrpcServiceRecord> values) implements GrpcServiceStore {
        public List<GrpcServiceRecord> list(boolean includeInactive) {
            return values.stream().filter(v -> includeInactive || v.enabled()).toList();
        }
        public Optional<GrpcServiceRecord> get(String id) { return values.stream().filter(v -> v.id().equals(id)).findFirst(); }
        public Optional<GrpcServiceRecord> findByName(String name) { return values.stream().filter(v -> v.name().equals(name)).findFirst(); }
        public GrpcServiceRecord create(GrpcServiceRecord value) { throw new UnsupportedOperationException(); }
        public GrpcServiceRecord update(GrpcServiceRecord value, long expectedVersion) { throw new UnsupportedOperationException(); }
        public boolean delete(String id) { throw new UnsupportedOperationException(); }
        public Optional<GrpcDiscoverySnapshot> discovery(String serviceId) { return Optional.empty(); }
        public GrpcDiscoverySnapshot saveDiscovery(GrpcDiscoverySnapshot value) { throw new UnsupportedOperationException(); }
    }

    private record TestServers(List<ServerRecord> values) implements ServerStore {
''')

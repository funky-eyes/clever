package icu.funkye.clever.configuration;

import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.a2a.A2AAgentStore;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.grpc.GrpcDiscoverySnapshot;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.grpc.GrpcServiceStore;
import icu.funkye.clever.localcatalog.LocalPromptRecord;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.localcatalog.LocalToolRecord;
import icu.funkye.clever.registry.GatewayMode;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerStore;
import icu.funkye.clever.testsupport.InMemoryA2AAgentStore;
import icu.funkye.clever.testsupport.InMemoryLocalCatalogStore;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConfigurationExportServiceTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void gatewaySecretsAreEncryptedAndNeverSerializedInPlaintext() throws Exception {
        GatewayRecord gateway = gateway("g1", "prod", Map.of("Authorization", "Bearer super-secret"));
        TestRegistry registry = new TestRegistry(List.of(gateway), List.of(), List.of(), List.of());
        ConfigurationExportService service = service(registry, List.of(), Optional.of("portable-secret"));

        ObjectNode export = service.export(Principal.bootstrap(), options("gateways"));
        ObjectNode item = (ObjectNode) export.path("entities").path("gateways").get(0);
        String serialized = export.toString();
        assertThat(serialized).doesNotContain("super-secret");
        String decoded = new ConfigurationExportCrypto("portable-secret")
                .decrypt(item.path("auth_value").asText());
        assertThat(decoded).contains("Authorization").contains("Bearer super-secret");
        assertThat(item.path("clever_secret_envelope").asText()).isNotBlank();
    }

    @Test
    void exportPreservesDirectProxyModeWithoutLeakingSecrets() throws Exception {
        GatewayRecord source = gateway("dp", "direct", Map.of());
        GatewayRecord direct = new GatewayRecord(
                source.id(),
                source.name(),
                source.url(),
                source.transport(),
                source.authType(),
                source.oauthConfig(),
                source.enabled(),
                source.visibility(),
                source.teamId(),
                source.ownerId(),
                source.addHeaders(),
                source.removeHeaders(),
                source.createdAt(),
                source.updatedAt(),
                source.version(),
                source.toolCount(),
                source.promptCount(),
                source.resourceCount(),
                GatewayMode.DIRECT_PROXY);
        ConfigurationExportService service = service(
                new TestRegistry(List.of(direct), List.of(), List.of(), List.of()),
                List.of(),
                Optional.of("portable-secret"));
        ObjectNode exported = service.export(Principal.bootstrap(), options("gateways"));
        assertThat(exported.path("entities")
                        .path("gateways")
                        .get(0)
                        .path("gateway_mode")
                        .asText())
                .isEqualTo("direct_proxy");
    }

    @Test
    void secretBearingExportFailsWhenNoPortableSecretExists() {
        TestRegistry registry = new TestRegistry(
                List.of(gateway("g1", "prod", Map.of("X-Api-Key", "secret"))), List.of(), List.of(), List.of());
        ConfigurationExportService service = service(registry, List.of(), Optional.empty());
        assertThatThrownBy(() -> service.export(Principal.bootstrap(), options("gateways")))
                .isInstanceOf(ConfigurationExportService.ExportSecretUnavailableException.class);
    }

    @Test
    void serverDependenciesAddOnlyActuallyReferencedGateway() throws Exception {
        GatewayRecord used = gateway("g1", "used", Map.of());
        GatewayRecord unused = gateway("g2", "unused", Map.of());
        ToolRecord tool = new ToolRecord(
                "t1",
                "g1",
                "search",
                null,
                JSON.createObjectNode(),
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                0);
        ServerRecord server = new ServerRecord(
                "s1",
                "server",
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                Set.of("t1"),
                Set.of(),
                Set.of(),
                1,
                1,
                0);
        TestRegistry registry = new TestRegistry(List.of(used, unused), List.of(tool), List.of(), List.of());
        ConfigurationExportService service = service(registry, List.of(server), Optional.of("secret"));

        ObjectNode export = service.export(Principal.bootstrap(), options("servers"));
        assertThat(export.path("entities").path("gateways").size()).isEqualTo(1);
        assertThat(export.path("entities").path("gateways").get(0).path("name").asText())
                .isEqualTo("used");
        assertThat(export.path("entities")
                        .path("servers")
                        .get(0)
                        .path("clever_associations")
                        .path("tools")
                        .get(0)
                        .path("gateway_name")
                        .asText())
                .isEqualTo("used");
    }

    @Test
    void serverSymbolicAssociationsPreserveLocalProviderEntities() throws Exception {
        InMemoryLocalCatalogStore local = new InMemoryLocalCatalogStore();
        long now = 1L;
        local.createTool(new LocalToolRecord(
                "lt1",
                "local-search",
                null,
                "https://api.example/search",
                "GET",
                null,
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                null,
                JSON.createArrayNode(),
                null,
                null,
                null,
                5_000L,
                true,
                Visibility.PUBLIC,
                null,
                null,
                now,
                now,
                0));
        local.createResource(new LocalResourceRecord(
                "lr1",
                "clever://local/resource",
                "local-resource",
                null,
                "text/plain",
                "hello",
                JSON.createArrayNode(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                now,
                now,
                0));
        local.createPrompt(new LocalPromptRecord(
                "lp1",
                "local-prompt",
                null,
                null,
                "Hello {{name}}",
                JSON.createArrayNode(),
                JSON.createArrayNode(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                now,
                now,
                0));
        ServerRecord server = new ServerRecord(
                "s1",
                "local-server",
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                Set.of("lt1"),
                Set.of("lr1"),
                Set.of("lp1"),
                now,
                now,
                0);
        ConfigurationExportService service = service(
                new TestRegistry(List.of(), List.of(), List.of(), List.of()),
                List.of(server),
                Optional.of("secret"),
                local);

        ObjectNode export = service.export(Principal.bootstrap(), options("servers", "tools", "resources", "prompts"));
        ObjectNode associations =
                (ObjectNode) export.path("entities").path("servers").get(0).path("clever_associations");
        assertThat(associations.path("tools").get(0).path("provider").asText()).isEqualTo("local");
        assertThat(associations.path("tools").get(0).path("name").asText()).isEqualTo("local-search");
        assertThat(associations.path("resources").get(0).path("uri").asText()).isEqualTo("clever://local/resource");
        assertThat(associations.path("prompts").get(0).path("name").asText()).isEqualTo("local-prompt");
        assertThat(export.path("entities").path("tools")).hasSize(1);
        assertThat(export.path("entities").path("resources")).hasSize(1);
        assertThat(export.path("entities").path("prompts")).hasSize(1);
    }

    @Test
    void selectiveServerExportKeepsOnlySelectedServerAndItsGatewayDependency() throws Exception {
        GatewayRecord first = gateway("g1", "first", Map.of());
        GatewayRecord second = gateway("g2", "second", Map.of());
        ToolRecord firstTool = new ToolRecord(
                "t1",
                "g1",
                "search",
                null,
                JSON.createObjectNode(),
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                0);
        ToolRecord secondTool = new ToolRecord(
                "t2",
                "g2",
                "other",
                null,
                JSON.createObjectNode(),
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                0);
        ServerRecord selected = new ServerRecord(
                "s1",
                "selected",
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                Set.of("t1"),
                Set.of(),
                Set.of(),
                1,
                1,
                0);
        ServerRecord ignored = new ServerRecord(
                "s2",
                "ignored",
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                Set.of("t2"),
                Set.of(),
                Set.of(),
                1,
                1,
                0);
        ConfigurationExportService service = service(
                new TestRegistry(List.of(first, second), List.of(firstTool, secondTool), List.of(), List.of()),
                List.of(selected, ignored),
                Optional.of("secret"));

        ObjectNode export = service.exportSelective(Principal.bootstrap(), Map.of("servers", Set.of("s1")), true);
        assertThat(export.path("entities").path("servers")).hasSize(1);
        assertThat(export.path("entities").path("servers").get(0).path("name").asText())
                .isEqualTo("selected");
        assertThat(export.path("entities").path("gateways")).hasSize(1);
        assertThat(export.path("entities").path("gateways").get(0).path("name").asText())
                .isEqualTo("first");
        assertThat(export.path("metadata")
                        .path("export_options")
                        .path("selective")
                        .asBoolean())
                .isTrue();
    }

    @Test
    void selectiveExportDoesNotTouchUnselectedSecretDependencies() throws Exception {
        GatewayRecord selectedGateway = gateway("g1", "selected-gateway", Map.of());
        GatewayRecord unselectedSecret = gateway("g2", "secret-gateway", Map.of("Authorization", "Bearer secret"));
        ToolRecord selectedTool = new ToolRecord(
                "t1",
                "g1",
                "search",
                null,
                JSON.createObjectNode(),
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                0);
        ToolRecord secretTool = new ToolRecord(
                "t2",
                "g2",
                "secret",
                null,
                JSON.createObjectNode(),
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                0);
        ServerRecord selected = new ServerRecord(
                "s1",
                "selected",
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                Set.of("t1"),
                Set.of(),
                Set.of(),
                1,
                1,
                0);
        ServerRecord ignored = new ServerRecord(
                "s2",
                "ignored",
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                Set.of("t2"),
                Set.of(),
                Set.of(),
                1,
                1,
                0);
        ConfigurationExportService service = service(
                new TestRegistry(
                        List.of(selectedGateway, unselectedSecret),
                        List.of(selectedTool, secretTool),
                        List.of(),
                        List.of()),
                List.of(selected, ignored),
                Optional.empty());

        ObjectNode export = service.exportSelective(Principal.bootstrap(), Map.of("servers", Set.of("s1")), true);
        assertThat(export.path("entities").path("gateways")).hasSize(1);
        assertThat(export.path("entities").path("gateways").get(0).path("name").asText())
                .isEqualTo("selected-gateway");
    }

    @Test
    void a2aServerDependencyUsesCompatibleTopLevelExtensionAndEncryptsAuth() throws Exception {
        InMemoryA2AAgentStore agents = new InMemoryA2AAgentStore();
        agents.create(new A2AAgentRecord(
                "a1",
                "planner",
                "https://agent.example/a2a",
                "jsonrpc",
                "1.0",
                "planner",
                List.of("X-Tenant"),
                "bearer",
                JSON.createObjectNode().put("token", "a2a-super-secret"),
                List.of("ai"),
                15_000L,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                0));
        ServerRecord server = new ServerRecord(
                "s1",
                "agents",
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of("a1"),
                1,
                1,
                0);
        ConfigurationExportService service = service(
                new TestRegistry(List.of(), List.of(), List.of(), List.of()),
                List.of(server),
                Optional.of("portable-secret"),
                null,
                agents);

        ObjectNode export = service.export(Principal.bootstrap(), options("servers"));

        assertThat(export.path("entities").has("a2a_agents")).isFalse();
        assertThat(export.path("clever_extensions").path("a2a_agents")).hasSize(1);
        ObjectNode agent =
                (ObjectNode) export.path("clever_extensions").path("a2a_agents").get(0);
        assertThat(export.toString()).doesNotContain("a2a-super-secret");
        assertThat(agent.path("clever_secret_format").asText()).isEqualTo("clever-a2a-agent-v1");
        assertThat(new ConfigurationExportCrypto("portable-secret")
                        .decrypt(agent.path("clever_secret_envelope").asText()))
                .contains("a2a-super-secret");
        ObjectNode association = (ObjectNode) export.path("entities")
                .path("servers")
                .get(0)
                .path("clever_associations")
                .path("a2a_agents")
                .get(0);
        assertThat(association.path("provider").asText()).isEqualTo("a2a");
        assertThat(association.path("name").asText()).isEqualTo("planner");
    }

    @Test
    void selectiveServerExportDoesNotTouchUnreferencedA2ASecrets() throws Exception {
        InMemoryA2AAgentStore agents = new InMemoryA2AAgentStore();
        agents.create(new A2AAgentRecord(
                "a1",
                "public-agent",
                "https://one.example/a2a",
                "jsonrpc",
                "1.0",
                null,
                List.of(),
                "none",
                null,
                List.of(),
                10_000L,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                0));
        agents.create(new A2AAgentRecord(
                "a2",
                "secret-agent",
                "https://two.example/a2a",
                "jsonrpc",
                "1.0",
                null,
                List.of(),
                "bearer",
                JSON.createObjectNode().put("token", "unselected-secret"),
                List.of(),
                10_000L,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                0));
        ServerRecord selected = new ServerRecord(
                "s1",
                "selected",
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of("a1"),
                1,
                1,
                0);
        ServerRecord ignored = new ServerRecord(
                "s2",
                "ignored",
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of("a2"),
                1,
                1,
                0);
        ConfigurationExportService service = service(
                new TestRegistry(List.of(), List.of(), List.of(), List.of()),
                List.of(selected, ignored),
                Optional.empty(),
                null,
                agents);

        ObjectNode export = service.exportSelective(Principal.bootstrap(), Map.of("servers", Set.of("s1")), true);
        assertThat(export.path("clever_extensions").path("a2a_agents")).hasSize(1);
        assertThat(export.path("clever_extensions")
                        .path("a2a_agents")
                        .get(0)
                        .path("name")
                        .asText())
                .isEqualTo("public-agent");
        assertThat(export.toString()).doesNotContain("secret-agent").doesNotContain("unselected-secret");
    }

    @Test
    void grpcServerDependencyUsesExtensionAndEncryptsMetadata() throws Exception {
        GrpcServiceRecord grpc =
                grpc("grpc-1", "payments", JSON.createObjectNode().put("authorization", "Bearer grpc-super-secret"));
        ServerRecord server = new ServerRecord(
                "s1",
                "grpc-server",
                null,
                null,
                List.of(),
                true,
                Visibility.PRIVATE,
                null,
                "bootstrap",
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of("grpc-1"),
                1,
                1,
                0);
        ConfigurationExportService service = service(
                new TestRegistry(List.of(), List.of(), List.of(), List.of()),
                List.of(server),
                Optional.of("portable-secret"),
                null,
                null,
                new TestGrpcServices(List.of(grpc)));

        ObjectNode export = service.export(Principal.bootstrap(), options("servers"));
        assertThat(export.path("entities").has("grpc_services")).isFalse();
        assertThat(export.path("clever_extensions").path("grpc_services")).hasSize(1);
        ObjectNode item = (ObjectNode)
                export.path("clever_extensions").path("grpc_services").get(0);
        assertThat(item.path("target").asText()).isEqualTo("grpc.example:443");
        assertThat(item.has("grpc_metadata")).isFalse();
        assertThat(export.toString()).doesNotContain("grpc-super-secret");
        assertThat(item.path("clever_secret_format").asText()).isEqualTo("clever-grpc-service-v1");
        assertThat(new ConfigurationExportCrypto("portable-secret")
                        .decrypt(item.path("clever_secret_envelope").asText()))
                .contains("grpc-super-secret");
        ObjectNode association = (ObjectNode) export.path("entities")
                .path("servers")
                .get(0)
                .path("clever_associations")
                .path("grpc_services")
                .get(0);
        assertThat(association.path("provider").asText()).isEqualTo("grpc");
        assertThat(association.path("name").asText()).isEqualTo("payments");
        assertThat(export.path("metadata")
                        .path("clever_compatibility")
                        .path("grpc_extension_count")
                        .asInt())
                .isEqualTo(1);
    }

    @Test
    void selectiveServerExportDoesNotTouchUnreferencedGrpcSecrets() throws Exception {
        GrpcServiceRecord selectedGrpc = grpc("grpc-1", "selected", null);
        GrpcServiceRecord secretGrpc =
                grpc("grpc-2", "ignored", JSON.createObjectNode().put("x-api-key", "unselected-grpc-secret"));
        ServerRecord selected = new ServerRecord(
                "s1",
                "selected-server",
                null,
                null,
                List.of(),
                true,
                Visibility.PRIVATE,
                null,
                "bootstrap",
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of("grpc-1"),
                1,
                1,
                0);
        ServerRecord ignored = new ServerRecord(
                "s2",
                "ignored-server",
                null,
                null,
                List.of(),
                true,
                Visibility.PRIVATE,
                null,
                "bootstrap",
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of(),
                Set.of("grpc-2"),
                1,
                1,
                0);
        ConfigurationExportService service = service(
                new TestRegistry(List.of(), List.of(), List.of(), List.of()),
                List.of(selected, ignored),
                Optional.empty(),
                null,
                null,
                new TestGrpcServices(List.of(selectedGrpc, secretGrpc)));

        ObjectNode export = service.exportSelective(Principal.bootstrap(), Map.of("servers", Set.of("s1")), true);
        assertThat(export.path("clever_extensions").path("grpc_services")).hasSize(1);
        assertThat(export.path("clever_extensions")
                        .path("grpc_services")
                        .get(0)
                        .path("name")
                        .asText())
                .isEqualTo("selected");
        assertThat(export.toString()).doesNotContain("ignored").doesNotContain("unselected-grpc-secret");
    }

    @Test
    void rootsRequireInteractiveUnrestrictedAdministrator() {
        ConfigurationExportService service =
                service(new TestRegistry(List.of(), List.of(), List.of(), List.of()), List.of(), Optional.of("secret"));
        Principal apiToken = new Principal("u1", CredentialType.API_TOKEN, Set.of("admin.export"), null, false);
        assertThatThrownBy(() -> service.export(apiToken, options("roots")))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("unrestricted interactive");
    }

    private static ConfigurationExportService service(
            TestRegistry registry, List<ServerRecord> servers, Optional<String> secret) {
        return service(registry, servers, secret, null);
    }

    private static ConfigurationExportService service(
            TestRegistry registry,
            List<ServerRecord> servers,
            Optional<String> secret,
            icu.funkye.clever.localcatalog.LocalCatalogStore localCatalog) {
        return service(registry, servers, secret, localCatalog, null);
    }

    private static ConfigurationExportService service(
            TestRegistry registry,
            List<ServerRecord> servers,
            Optional<String> secret,
            icu.funkye.clever.localcatalog.LocalCatalogStore localCatalog,
            A2AAgentStore a2aAgents) {
        return service(registry, servers, secret, localCatalog, a2aAgents, null);
    }

    private static ConfigurationExportService service(
            TestRegistry registry,
            List<ServerRecord> servers,
            Optional<String> secret,
            icu.funkye.clever.localcatalog.LocalCatalogStore localCatalog,
            A2AAgentStore a2aAgents,
            GrpcServiceStore grpcServices) {
        return new ConfigurationExportService(
                registry,
                new TestServers(servers),
                null,
                null,
                localCatalog,
                a2aAgents,
                grpcServices,
                "2026-07-28",
                "https://clever.example",
                secret);
    }

    private static GrpcServiceRecord grpc(String id, String name, ObjectNode metadata) {
        return new GrpcServiceRecord(
                id,
                name,
                "grpc.example:443",
                "grpc service",
                true,
                true,
                null,
                null,
                metadata,
                List.of("grpc"),
                5_000L,
                4L * 1024 * 1024,
                true,
                Visibility.PRIVATE,
                null,
                "bootstrap",
                1,
                1,
                0);
    }

    private static ConfigurationExportService.Options options(String... types) {
        return new ConfigurationExportService.Options(Set.of(types), Set.of(), Set.of(), false, true);
    }

    private static GatewayRecord gateway(String id, String name, Map<String, String> headers) {
        return new GatewayRecord(
                id,
                name,
                "https://" + name + ".example/mcp",
                "STREAMABLEHTTP",
                "authheaders",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                headers,
                List.of(),
                1,
                1,
                0,
                1,
                0,
                0);
    }

    private static final class TestRegistry implements RegistryStore {
        private final List<GatewayRecord> gateways;
        private final List<ToolRecord> tools;
        private final List<ResourceRecord> resources;
        private final List<PromptRecord> prompts;

        private TestRegistry(
                List<GatewayRecord> gateways,
                List<ToolRecord> tools,
                List<ResourceRecord> resources,
                List<PromptRecord> prompts) {
            this.gateways = new ArrayList<>(gateways);
            this.tools = new ArrayList<>(tools);
            this.resources = new ArrayList<>(resources);
            this.prompts = new ArrayList<>(prompts);
        }

        public List<GatewayRecord> listGateways() {
            return List.copyOf(gateways);
        }

        public Optional<GatewayRecord> getGateway(String id) {
            return gateways.stream().filter(v -> v.id().equals(id)).findFirst();
        }

        public GatewayRecord createGateway(GatewayRecord gateway) {
            throw new UnsupportedOperationException();
        }

        public GatewayRecord updateGateway(GatewayRecord gateway) {
            throw new UnsupportedOperationException();
        }

        public boolean deleteGateway(String id) {
            throw new UnsupportedOperationException();
        }

        public void replaceSnapshot(
                String gatewayId, List<ToolRecord> t, List<ResourceRecord> r, List<PromptRecord> p) {
            throw new UnsupportedOperationException();
        }

        public List<ToolRecord> listTools() {
            return List.copyOf(tools);
        }

        public List<ToolRecord> listTools(boolean includeInactive) {
            return tools.stream().filter(v -> includeInactive || v.enabled()).toList();
        }

        public Optional<ToolRecord> getTool(String id) {
            return tools.stream().filter(v -> v.id().equals(id)).findFirst();
        }

        public List<ResourceRecord> listResources() {
            return List.copyOf(resources);
        }

        public List<ResourceRecord> listResources(boolean includeInactive) {
            return resources.stream()
                    .filter(v -> includeInactive || v.enabled())
                    .toList();
        }

        public Optional<ResourceRecord> getResource(String id) {
            return resources.stream().filter(v -> v.id().equals(id)).findFirst();
        }

        public List<PromptRecord> listPrompts() {
            return List.copyOf(prompts);
        }

        public List<PromptRecord> listPrompts(boolean includeInactive) {
            return prompts.stream().filter(v -> includeInactive || v.enabled()).toList();
        }

        public Optional<PromptRecord> getPrompt(String id) {
            return prompts.stream().filter(v -> v.id().equals(id)).findFirst();
        }

        public List<ToolRecord> findToolsByName(String name) {
            return tools.stream().filter(v -> v.name().equals(name)).toList();
        }

        public List<ResourceRecord> findResourcesByUri(String uri) {
            return resources.stream().filter(v -> v.uri().equals(uri)).toList();
        }

        public List<PromptRecord> findPromptsByName(String name) {
            return prompts.stream().filter(v -> v.name().equals(name)).toList();
        }
    }

    private record TestGrpcServices(List<GrpcServiceRecord> values) implements GrpcServiceStore {
        public List<GrpcServiceRecord> list(boolean includeInactive) {
            return values.stream().filter(v -> includeInactive || v.enabled()).toList();
        }

        public Optional<GrpcServiceRecord> get(String id) {
            return values.stream().filter(v -> v.id().equals(id)).findFirst();
        }

        public Optional<GrpcServiceRecord> findByName(String name) {
            return values.stream().filter(v -> v.name().equals(name)).findFirst();
        }

        public GrpcServiceRecord create(GrpcServiceRecord value) {
            throw new UnsupportedOperationException();
        }

        public GrpcServiceRecord update(GrpcServiceRecord value, long expectedVersion) {
            throw new UnsupportedOperationException();
        }

        public boolean delete(String id) {
            throw new UnsupportedOperationException();
        }

        public Optional<GrpcDiscoverySnapshot> discovery(String serviceId) {
            return Optional.empty();
        }

        public GrpcDiscoverySnapshot saveDiscovery(GrpcDiscoverySnapshot value) {
            throw new UnsupportedOperationException();
        }
    }

    private record TestServers(List<ServerRecord> values) implements ServerStore {
        public List<ServerRecord> list() {
            return values;
        }

        public Optional<ServerRecord> get(String id) {
            return values.stream().filter(v -> v.id().equals(id)).findFirst();
        }

        public ServerRecord create(ServerRecord server) {
            throw new UnsupportedOperationException();
        }

        public ServerRecord update(ServerRecord server) {
            throw new UnsupportedOperationException();
        }

        public boolean delete(String id) {
            throw new UnsupportedOperationException();
        }
    }
}

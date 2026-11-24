package icu.funkye.clever.configuration;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.grpc.GrpcDiscoverySnapshot;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.grpc.GrpcServiceStore;
import icu.funkye.clever.localcatalog.LocalToolRecord;
import icu.funkye.clever.persistence.JdbcSchemaMigratorTestAccess;
import icu.funkye.clever.persistence.LocalCatalogJdbcModule;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcLocalCatalogStore;
import icu.funkye.clever.persistence.jdbc.JdbcNotificationJournal;
import icu.funkye.clever.registry.GatewayMode;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.GatewayRegistryService;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.servers.ServerRegistryService;
import icu.funkye.clever.servers.ServerStore;
import icu.funkye.clever.subscriptions.RegistryChangePublisher;
import icu.funkye.clever.testsupport.InMemoryA2AAgentStore;
import icu.funkye.clever.testsupport.InMemoryLocalCatalogStore;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ConfigurationImportServiceTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void dryRunValidatesEncryptedGatewayWithoutMutating() throws Exception {
        ConfigurationExportCrypto crypto = new ConfigurationExportCrypto("portable-secret");
        ObjectNode data = base();
        ObjectNode gateway =
                data.withObjectProperty("entities").withArray("gateways").addObject();
        gateway.put("name", "new-backend");
        gateway.put("url", "https://mcp.example/mcp");
        gateway.put("transport", "STREAMABLEHTTP");
        gateway.put("visibility", "public");
        gateway.put("auth_value", crypto.encrypt("{\"Authorization\":\"Bearer secret\"}"));
        TestRegistry registry = new TestRegistry();
        ConfigurationImportService service =
                new ConfigurationImportService(registry, new TestServers(), null, null, Optional.of("portable-secret"));

        var plan =
                service.dryRun(Principal.bootstrap(), data, ConfigurationImportService.ConflictStrategy.UPDATE, null);
        assertThat(plan.valid()).isTrue();
        assertThat(plan.wouldCreate()).isEqualTo(1);
        assertThat(registry.gateways).isEmpty();
    }

    @Test
    void directProxyModeImportsWithoutDiscoveryAndDryRunRejectsModeChange() throws Exception {
        ObjectNode data = base();
        ObjectNode gateway =
                data.withObjectProperty("entities").withArray("gateways").addObject();
        gateway.put("name", "direct-import");
        gateway.put("url", "https://direct.example.test/mcp");
        gateway.put("gateway_mode", "direct_proxy");
        TestRegistry registry = new TestRegistry();
        TestServers servers = new TestServers();
        ConfigurationImportService service = new ConfigurationImportService(
                registry,
                servers,
                null,
                null,
                Optional.of("secret"),
                new GatewayRegistryService(registry, null),
                new ServerRegistryService(servers, registry));
        var plan =
                service.dryRun(Principal.bootstrap(), data, ConfigurationImportService.ConflictStrategy.UPDATE, null);
        assertThat(plan.valid()).isTrue();
        var result =
                service.apply(Principal.bootstrap(), data, ConfigurationImportService.ConflictStrategy.UPDATE, null);
        assertThat(result.created()).isEqualTo(1);
        assertThat(registry.gateways).hasSize(1);
        assertThat(registry.gateways.getFirst().mode()).isEqualTo(GatewayMode.DIRECT_PROXY);
        gateway.put("gateway_mode", "catalog");
        var invalid =
                service.dryRun(Principal.bootstrap(), data, ConfigurationImportService.ConflictStrategy.UPDATE, null);
        assertThat(invalid.valid()).isFalse();
        assertThat(invalid.errors()).anyMatch(e -> e.contains("Gateway mode cannot be changed"));
    }

    @Test
    void sourceEnvelopeMustDecryptWithConfiguredExportSecret() throws Exception {
        ObjectNode data = base();
        ObjectNode gateway =
                data.withObjectProperty("entities").withArray("gateways").addObject();
        gateway.put("name", "secured");
        gateway.put("url", "https://mcp.example/mcp");
        gateway.put("auth_value", new ConfigurationExportCrypto("source").encrypt("{\"X-Key\":\"v\"}"));
        ConfigurationImportService service = new ConfigurationImportService(
                new TestRegistry(), new TestServers(), null, null, Optional.of("target"));
        var plan = service.dryRun(
                Principal.bootstrap(), data, ConfigurationImportService.ConflictStrategy.UPDATE, "new-target-secret");
        assertThat(plan.valid()).isFalse();
        assertThat(plan.errors()).anyMatch(v -> v.contains("decrypt"));
        assertThat(plan.warnings()).anyMatch(v -> v.contains("rekey_secret"));
    }

    @Test
    void dryRunRejectsPlainOauthConfigWithoutEncryptedEnvelope() throws Exception {
        ObjectNode data = base();
        ObjectNode gateway =
                data.withObjectProperty("entities").withArray("gateways").addObject();
        gateway.put("name", "oauth-backend");
        gateway.put("url", "https://mcp.example/mcp");
        gateway.putObject("oauth_config").put("client_secret", "must-not-be-plaintext");
        ConfigurationImportService service = new ConfigurationImportService(
                new TestRegistry(), new TestServers(), null, null, Optional.of("secret"));

        var plan =
                service.dryRun(Principal.bootstrap(), data, ConfigurationImportService.ConflictStrategy.UPDATE, null);
        assertThat(plan.valid()).isFalse();
        assertThat(plan.errors()).anyMatch(v -> v.contains("encrypted Clever secret envelope"));
    }

    @Test
    void malformedLocalToolPayloadIsRejectedInsteadOfSilentlyDropped() throws Exception {
        ObjectNode data = base();
        data.withObjectProperty("entities").withArray("tools").addObject().put("name", "local-tool");
        ConfigurationImportService service = new ConfigurationImportService(
                new TestRegistry(), new TestServers(), null, null, Optional.of("secret"));
        var plan =
                service.dryRun(Principal.bootstrap(), data, ConfigurationImportService.ConflictStrategy.UPDATE, null);
        assertThat(plan.valid()).isFalse();
        assertThat(plan.errors()).anyMatch(v -> v.contains("'tools'") && v.contains("required field: url"));
        assertThat(plan.errors())
                .anyMatch(v -> v.contains("'tools'") && v.contains("required field: integration_type"));
        assertThat(plan.errors()).anyMatch(v -> v.contains("LocalCatalogStore"));
    }

    @Test
    void failStrategyReportsNameConflict() throws Exception {
        TestRegistry registry = new TestRegistry();
        registry.gateways.add(new GatewayRecord(
                "g1",
                "same",
                "https://old.example/mcp",
                "STREAMABLEHTTP",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                Map.of(),
                List.of(),
                1,
                1,
                0,
                0,
                0,
                0));
        ObjectNode data = base();
        ObjectNode gateway =
                data.withObjectProperty("entities").withArray("gateways").addObject();
        gateway.put("name", "same");
        gateway.put("url", "https://new.example/mcp");
        ConfigurationImportService service =
                new ConfigurationImportService(registry, new TestServers(), null, null, Optional.of("secret"));
        var plan = service.dryRun(Principal.bootstrap(), data, ConfigurationImportService.ConflictStrategy.FAIL, null);
        assertThat(plan.valid()).isFalse();
        assertThat(plan.conflicts()).isEqualTo(1);
        assertThat(plan.errors()).contains("Gateway name conflict: same");
    }

    @Test
    void selectedEntitiesFiltersDryRunAndApplyUsingContextForgeIdentifiers() throws Exception {
        ObjectNode data = base();
        ObjectNode first =
                data.withObjectProperty("entities").withArray("gateways").addObject();
        first.put("name", "first");
        first.put("url", "https://first.example/mcp");
        first.put("enabled", false);
        ObjectNode second =
                data.withObjectProperty("entities").withArray("gateways").addObject();
        second.put("name", "second");
        second.put("url", "https://second.example/mcp");
        second.put("enabled", false);

        TestRegistry registry = new TestRegistry();
        TestServers servers = new TestServers();
        ConfigurationImportService service = new ConfigurationImportService(
                registry,
                servers,
                null,
                null,
                Optional.of("secret"),
                new GatewayRegistryService(registry, null),
                new ServerRegistryService(servers, registry));
        Map<String, Set<String>> selection = Map.of("gateways", Set.of("second"));

        var plan = service.dryRun(
                Principal.bootstrap(), data, ConfigurationImportService.ConflictStrategy.UPDATE, null, selection);
        assertThat(plan.valid()).isTrue();
        assertThat(plan.total()).isEqualTo(1);
        assertThat(plan.processed()).isEqualTo(1);
        assertThat(plan.wouldCreate()).isEqualTo(1);

        var result = service.apply(
                Principal.bootstrap(), data, ConfigurationImportService.ConflictStrategy.UPDATE, null, selection);
        assertThat(result.total()).isEqualTo(1);
        assertThat(result.created()).isEqualTo(1);
        assertThat(registry.gateways).extracting(GatewayRecord::name).containsExactly("second");
    }

    @Test
    void selectedEntitiesCannotHideMalformedUnselectedEntity() throws Exception {
        ObjectNode data = base();
        ObjectNode selected =
                data.withObjectProperty("entities").withArray("gateways").addObject();
        selected.put("name", "selected");
        selected.put("url", "https://selected.example/mcp");
        selected.put("enabled", false);
        ObjectNode malformed =
                data.withObjectProperty("entities").withArray("servers").addObject();
        malformed.put("description", "missing required name");

        ConfigurationImportService service = new ConfigurationImportService(
                new TestRegistry(), new TestServers(), null, null, Optional.of("secret"));
        var plan = service.dryRun(
                Principal.bootstrap(),
                data,
                ConfigurationImportService.ConflictStrategy.UPDATE,
                null,
                Map.of("gateways", Set.of("selected")));

        assertThat(plan.valid()).isFalse();
        assertThat(plan.total()).isEqualTo(1);
        assertThat(plan.processed()).isEqualTo(1);
        assertThat(plan.errors()).anyMatch(value -> value.contains("Entity 0 in 'servers'") && value.contains("name"));
    }

    @Test
    void selectedEntitiesCannotHideInvalidUnselectedEntityCollectionShape() throws Exception {
        ObjectNode data = base();
        ObjectNode selected =
                data.withObjectProperty("entities").withArray("gateways").addObject();
        selected.put("name", "selected");
        selected.put("url", "https://selected.example/mcp");
        selected.put("enabled", false);
        data.withObjectProperty("entities").put("servers", "not-an-array");

        ConfigurationImportService service = new ConfigurationImportService(
                new TestRegistry(), new TestServers(), null, null, Optional.of("secret"));
        var plan = service.dryRun(
                Principal.bootstrap(),
                data,
                ConfigurationImportService.ConflictStrategy.UPDATE,
                null,
                Map.of("gateways", Set.of("selected")));

        assertThat(plan.valid()).isFalse();
        assertThat(plan.errors())
                .filteredOn(value -> value.equals("Entity type 'servers' must be an array"))
                .hasSize(1);
    }

    @Test
    void selectedServerCannotDependOnUnselectedIncomingGatewayThatDoesNotExistInTarget() throws Exception {
        ObjectNode data = base();
        ObjectNode gateway =
                data.withObjectProperty("entities").withArray("gateways").addObject();
        gateway.put("name", "not-selected");
        gateway.put("url", "https://backend.example/mcp");
        gateway.put("enabled", false);
        ObjectNode server =
                data.withObjectProperty("entities").withArray("servers").addObject();
        server.put("name", "selected-server");
        ObjectNode descriptor =
                server.putObject("clever_associations").putArray("tools").addObject();
        descriptor.put("gateway_name", "not-selected");
        descriptor.put("name", "echo");

        ConfigurationImportService service = new ConfigurationImportService(
                new TestRegistry(), new TestServers(), null, null, Optional.of("secret"));
        var plan = service.dryRun(
                Principal.bootstrap(),
                data,
                ConfigurationImportService.ConflictStrategy.UPDATE,
                null,
                Map.of("servers", Set.of("selected-server")));

        assertThat(plan.valid()).isFalse();
        assertThat(plan.errors()).anyMatch(value -> value.contains("unknown Gateway: not-selected"));
    }

    @Test
    void localServerAssociationTracksRenamedImportedToolInsteadOfExistingConflict() throws Exception {
        ObjectNode data = base();
        ObjectNode tool = data.withObjectProperty("entities").withArray("tools").addObject();
        tool.put("name", "echo");
        tool.put("url", "https://api.example/echo");
        tool.put("integration_type", "REST");
        tool.put("request_type", "POST");
        ObjectNode server =
                data.withObjectProperty("entities").withArray("servers").addObject();
        server.put("name", "local-view");
        ObjectNode descriptor =
                server.putObject("clever_associations").putArray("tools").addObject();
        descriptor.put("provider", "local");
        descriptor.put("name", "echo");

        InMemoryLocalCatalogStore local = new InMemoryLocalCatalogStore();
        long now = 1L;
        local.createTool(new LocalToolRecord(
                "existing",
                "echo",
                null,
                "https://old.example/echo",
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
                null,
                true,
                Visibility.PRIVATE,
                null,
                "bootstrap",
                now,
                now,
                0));
        TestRegistry registry = new TestRegistry();
        TestServers servers = new TestServers();
        ConfigurationImportService service = new ConfigurationImportService(
                registry,
                servers,
                null,
                null,
                Optional.of("secret"),
                new GatewayRegistryService(registry, null),
                new ServerRegistryService(servers, registry, local),
                null,
                null,
                local);

        var plan =
                service.dryRun(Principal.bootstrap(), data, ConfigurationImportService.ConflictStrategy.RENAME, null);
        assertThat(plan.valid()).isTrue();
        var result =
                service.apply(Principal.bootstrap(), data, ConfigurationImportService.ConflictStrategy.RENAME, null);

        assertThat(result.status()).isEqualTo("completed");
        assertThat(local.listTools(true)).hasSize(2);
        LocalToolRecord imported = local.listTools(true).stream()
                .filter(v -> !v.id().equals("existing"))
                .findFirst()
                .orElseThrow();
        assertThat(imported.name()).startsWith("echo_imported_");
        assertThat(servers.values).singleElement().satisfies(value -> {
            assertThat(value.toolIds()).containsExactly(imported.id());
            assertThat(value.toolIds()).doesNotContain("existing");
        });
    }

    @Test
    void dryRunRejectsUnsupportedLocalToolPluginChainBeforeApply() throws Exception {
        ObjectNode data = base();
        ObjectNode tool = data.withObjectProperty("entities").withArray("tools").addObject();
        tool.put("name", "secured");
        tool.put("url", "https://api.example/tool");
        tool.put("integration_type", "REST");
        tool.putArray("plugin_chain_pre").add("rate_limit");
        InMemoryLocalCatalogStore local = new InMemoryLocalCatalogStore();
        TestRegistry registry = new TestRegistry();
        TestServers servers = new TestServers();
        ConfigurationImportService service = new ConfigurationImportService(
                registry,
                servers,
                null,
                null,
                Optional.of("secret"),
                new GatewayRegistryService(registry, null),
                new ServerRegistryService(servers, registry, local),
                null,
                null,
                local);

        var plan =
                service.dryRun(Principal.bootstrap(), data, ConfigurationImportService.ConflictStrategy.UPDATE, null);
        assertThat(plan.valid()).isFalse();
        assertThat(plan.errors()).anyMatch(value -> value.contains("plugin_chain_pre is not supported"));
    }

    @Test
    void a2aConfigurationRoundTripPreservesAgentServerBindingAndSecret() throws Exception {
        TestRegistry sourceRegistry = new TestRegistry();
        TestServers sourceServers = new TestServers();
        InMemoryA2AAgentStore sourceAgents = new InMemoryA2AAgentStore();
        sourceAgents.create(new A2AAgentRecord(
                "source-agent",
                "planner",
                "https://agent.example/a2a",
                "jsonrpc",
                "1.0",
                null,
                List.of("X-Tenant"),
                "bearer",
                JSON.createObjectNode().put("token", "roundtrip-secret"),
                List.of("ai"),
                12_000L,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                0));
        sourceServers.create(new ServerRecord(
                "source-server",
                "agent-view",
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
                Set.of("source-agent"),
                1,
                1,
                0));
        ConfigurationExportService exports = new ConfigurationExportService(
                sourceRegistry,
                sourceServers,
                null,
                null,
                null,
                sourceAgents,
                "2026-07-28",
                "https://source.example",
                Optional.of("portable-secret"));
        ObjectNode document = exports.export(
                Principal.bootstrap(),
                new ConfigurationExportService.Options(Set.of("servers"), Set.of(), Set.of(), false, true));

        TestRegistry targetRegistry = new TestRegistry();
        TestServers targetServers = new TestServers();
        InMemoryA2AAgentStore targetAgents = new InMemoryA2AAgentStore();
        ConfigurationImportService imports = new ConfigurationImportService(
                targetRegistry,
                targetServers,
                null,
                null,
                Optional.of("portable-secret"),
                new GatewayRegistryService(targetRegistry, null),
                new ServerRegistryService(targetServers, targetRegistry, null, targetAgents),
                null,
                null,
                null,
                targetAgents);

        var result = imports.apply(
                Principal.bootstrap(), document, ConfigurationImportService.ConflictStrategy.UPDATE, null);

        assertThat(result.status()).isEqualTo("completed");
        A2AAgentRecord restored = targetAgents.findByName("planner").orElseThrow();
        assertThat(restored.authConfig().path("token").asText()).isEqualTo("roundtrip-secret");
        assertThat(targetServers.values).singleElement().satisfies(value -> assertThat(value.a2aAgentIds())
                .containsExactly(restored.id()));
        assertThat(document.path("entities").has("a2a_agents")).isFalse();
    }

    @Test
    void a2aExtensionImportsBeforeServerAndRebindsAssociationByName() throws Exception {
        ObjectNode data = base();
        ObjectNode agent =
                data.putObject("clever_extensions").putArray("a2a_agents").addObject();
        agent.put("id", "11111111-1111-1111-1111-111111111111");
        agent.put("name", "planner");
        agent.put("endpoint_url", "https://agent.example/a2a");
        agent.put("agent_type", "jsonrpc");
        agent.put("protocol_version", "1.0");
        agent.put("auth_type", "bearer");
        ObjectNode protectedSecret = JSON.createObjectNode();
        protectedSecret.putObject("auth_config").put("token", "portable-a2a-secret");
        agent.put("clever_secret_format", "clever-a2a-agent-v1");
        agent.put(
                "clever_secret_envelope",
                new ConfigurationExportCrypto("portable-secret").encrypt(protectedSecret.toString()));
        ObjectNode server =
                data.withObjectProperty("entities").withArray("servers").addObject();
        server.put("name", "agent-view");
        ObjectNode descriptor =
                server.putObject("clever_associations").putArray("a2a_agents").addObject();
        descriptor.put("provider", "a2a");
        descriptor.put("name", "planner");

        TestRegistry registry = new TestRegistry();
        TestServers servers = new TestServers();
        InMemoryA2AAgentStore agents = new InMemoryA2AAgentStore();
        ConfigurationImportService service = new ConfigurationImportService(
                registry,
                servers,
                null,
                null,
                Optional.of("portable-secret"),
                new GatewayRegistryService(registry, null),
                new ServerRegistryService(servers, registry, null, agents),
                null,
                null,
                null,
                agents);

        var plan =
                service.dryRun(Principal.bootstrap(), data, ConfigurationImportService.ConflictStrategy.UPDATE, null);
        assertThat(plan.valid()).isTrue();
        assertThat(plan.total()).isEqualTo(2);
        assertThat(plan.wouldCreate()).isEqualTo(2);
        var result =
                service.apply(Principal.bootstrap(), data, ConfigurationImportService.ConflictStrategy.UPDATE, null);

        assertThat(result.status()).isEqualTo("completed");
        A2AAgentRecord imported = agents.findByName("planner").orElseThrow();
        assertThat(imported.authConfig().path("token").asText()).isEqualTo("portable-a2a-secret");
        assertThat(imported.visibility()).isEqualTo(Visibility.PRIVATE);
        assertThat(imported.ownerId()).isEqualTo("bootstrap");
        assertThat(servers.values).singleElement().satisfies(value -> assertThat(value.a2aAgentIds())
                .containsExactly(imported.id()));
    }

    @Test
    void a2aRenameConflictBindsServerToNewImportedAgentNotExistingOne() throws Exception {
        ObjectNode data = base();
        ObjectNode agent =
                data.putObject("clever_extensions").putArray("a2a_agents").addObject();
        agent.put("name", "planner");
        agent.put("endpoint_url", "https://new.example/a2a");
        agent.put("agent_type", "jsonrpc");
        ObjectNode server =
                data.withObjectProperty("entities").withArray("servers").addObject();
        server.put("name", "agent-view");
        ObjectNode descriptor =
                server.putObject("clever_associations").putArray("a2a_agents").addObject();
        descriptor.put("provider", "a2a");
        descriptor.put("name", "planner");

        TestRegistry registry = new TestRegistry();
        TestServers servers = new TestServers();
        InMemoryA2AAgentStore agents = new InMemoryA2AAgentStore();
        agents.create(new A2AAgentRecord(
                "existing",
                "planner",
                "https://old.example/a2a",
                "jsonrpc",
                "1.0",
                null,
                List.of(),
                "none",
                null,
                List.of(),
                10_000L,
                true,
                Visibility.PRIVATE,
                null,
                "bootstrap",
                1,
                1,
                0));
        ConfigurationImportService service = new ConfigurationImportService(
                registry,
                servers,
                null,
                null,
                Optional.of("secret"),
                new GatewayRegistryService(registry, null),
                new ServerRegistryService(servers, registry, null, agents),
                null,
                null,
                null,
                agents);

        var result =
                service.apply(Principal.bootstrap(), data, ConfigurationImportService.ConflictStrategy.RENAME, null);
        assertThat(result.status()).isEqualTo("completed");
        assertThat(agents.list(true)).hasSize(2);
        A2AAgentRecord imported = agents.list(true).stream()
                .filter(v -> !v.id().equals("existing"))
                .findFirst()
                .orElseThrow();
        assertThat(imported.name()).startsWith("planner_imported_");
        assertThat(servers.values).singleElement().satisfies(value -> {
            assertThat(value.a2aAgentIds()).containsExactly(imported.id());
            assertThat(value.a2aAgentIds()).doesNotContain("existing");
        });
    }

    @Test
    void a2aExtensionRejectsPlaintextAuthConfig() throws Exception {
        ObjectNode data = base();
        ObjectNode agent =
                data.putObject("clever_extensions").putArray("a2a_agents").addObject();
        agent.put("name", "secured");
        agent.put("endpoint_url", "https://agent.example/a2a");
        agent.put("agent_type", "jsonrpc");
        agent.putObject("auth_config").put("token", "must-not-be-plaintext");
        ConfigurationImportService service = new ConfigurationImportService(
                new TestRegistry(), new TestServers(), null, null, Optional.of("secret"));

        var plan =
                service.dryRun(Principal.bootstrap(), data, ConfigurationImportService.ConflictStrategy.UPDATE, null);
        assertThat(plan.valid()).isFalse();
        assertThat(plan.errors())
                .anyMatch(value -> value.contains("A2A") && value.contains("encrypted Clever secret envelope"));
    }

    @Test
    void selectedEntitiesCannotHideUnsafeUnselectedA2AExtension() throws Exception {
        ObjectNode data = base();
        ObjectNode gateway =
                data.withObjectProperty("entities").withArray("gateways").addObject();
        gateway.put("name", "selected");
        gateway.put("url", "https://selected.example/mcp");
        gateway.put("enabled", false);
        ObjectNode agent =
                data.putObject("clever_extensions").putArray("a2a_agents").addObject();
        agent.put("name", "unsafe");
        agent.put("endpoint_url", "file:///etc/passwd");
        agent.put("agent_type", "jsonrpc");
        ConfigurationImportService service = new ConfigurationImportService(
                new TestRegistry(), new TestServers(), null, null, Optional.of("secret"));

        var plan = service.dryRun(
                Principal.bootstrap(),
                data,
                ConfigurationImportService.ConflictStrategy.UPDATE,
                null,
                Map.of("gateways", Set.of("selected")));
        assertThat(plan.valid()).isFalse();
        assertThat(plan.total()).isEqualTo(1);
        assertThat(plan.errors())
                .anyMatch(value -> value.contains("A2A extension item") && value.contains("absolute http/https URL"));
    }

    @Test
    void grpcConfigurationRoundTripPreservesMetadataAndServerBinding() throws Exception {
        TestRegistry sourceRegistry = new TestRegistry();
        TestServers sourceServers = new TestServers();
        TestGrpcServices sourceGrpc = new TestGrpcServices();
        sourceGrpc.create(new GrpcServiceRecord(
                "source-grpc",
                "payments",
                "127.0.0.1:50051",
                "payments",
                true,
                false,
                null,
                null,
                JSON.createObjectNode().put("authorization", "Bearer roundtrip-grpc-secret"),
                List.of("grpc"),
                8_000L,
                8L * 1024 * 1024,
                true,
                Visibility.PUBLIC,
                null,
                null,
                1,
                1,
                0));
        sourceServers.create(new ServerRecord(
                "source-server",
                "grpc-view",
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
                Set.of(),
                Set.of("source-grpc"),
                1,
                1,
                0));
        ConfigurationExportService exports = new ConfigurationExportService(
                sourceRegistry,
                sourceServers,
                null,
                null,
                null,
                null,
                sourceGrpc,
                "2026-07-28",
                "https://source.example",
                Optional.of("portable-secret"));
        ObjectNode document = exports.export(
                Principal.bootstrap(),
                new ConfigurationExportService.Options(Set.of("servers"), Set.of(), Set.of(), false, true));

        TestRegistry targetRegistry = new TestRegistry();
        TestServers targetServers = new TestServers();
        TestGrpcServices targetGrpc = new TestGrpcServices();
        ConfigurationImportService imports = new ConfigurationImportService(
                targetRegistry,
                targetServers,
                null,
                null,
                Optional.of("portable-secret"),
                new GatewayRegistryService(targetRegistry, null),
                new ServerRegistryService(targetServers, targetRegistry, null, null, targetGrpc),
                null,
                null,
                null,
                null,
                targetGrpc,
                null,
                null);

        var result = imports.apply(
                Principal.bootstrap(), document, ConfigurationImportService.ConflictStrategy.UPDATE, null);
        assertThat(result.status()).isEqualTo("completed");
        GrpcServiceRecord restored = targetGrpc.findByName("payments").orElseThrow();
        assertThat(restored.grpcMetadata().path("authorization").asText()).isEqualTo("Bearer roundtrip-grpc-secret");
        assertThat(restored.visibility()).isEqualTo(Visibility.PRIVATE);
        assertThat(restored.ownerId()).isEqualTo("bootstrap");
        assertThat(restored.target()).isEqualTo("127.0.0.1:50051");
        assertThat(targetServers.values).singleElement().satisfies(value -> assertThat(value.grpcServiceIds())
                .containsExactly(restored.id()));
    }

    @Test
    void selectedEntitiesCannotHideMalformedUnselectedGrpcExtension() throws Exception {
        ObjectNode data = base();
        ObjectNode gateway =
                data.withObjectProperty("entities").withArray("gateways").addObject();
        gateway.put("name", "selected");
        gateway.put("url", "https://selected.example/mcp");
        gateway.put("enabled", false);
        ObjectNode grpc =
                data.putObject("clever_extensions").putArray("grpc_services").addObject();
        grpc.put("name", "unsafe");
        grpc.put("target", "https://not-host-port.example/grpc");
        ConfigurationImportService service = new ConfigurationImportService(
                new TestRegistry(), new TestServers(), null, null, Optional.of("secret"));

        var plan = service.dryRun(
                Principal.bootstrap(),
                data,
                ConfigurationImportService.ConflictStrategy.UPDATE,
                null,
                Map.of("gateways", Set.of("selected")));
        assertThat(plan.valid()).isFalse();
        assertThat(plan.total()).isEqualTo(1);
        assertThat(plan.errors())
                .anyMatch(value -> value.contains("gRPC extension item") && value.contains("host:port"));
    }

    @Test
    void applyPersistsReplicaIndependentStatusAndScopesStatusReadToOwner() throws Exception {
        ObjectNode data = base();
        TestRegistry registry = new TestRegistry();
        TestServers servers = new TestServers();
        TestImportStatuses statuses = new TestImportStatuses();
        ConfigurationImportService service = new ConfigurationImportService(
                registry,
                servers,
                null,
                null,
                Optional.of("secret"),
                new GatewayRegistryService(registry, null),
                new ServerRegistryService(servers, registry),
                null,
                statuses);

        var result =
                service.apply(Principal.bootstrap(), data, ConfigurationImportService.ConflictStrategy.UPDATE, null);
        assertThat(statuses.value).isNotNull();
        assertThat(statuses.value.importId()).isEqualTo(result.importId());
        assertThat(statuses.value.status()).isEqualTo("completed");
        assertThat(statuses.history).extracting(ImportStatusRecord::status).doesNotContain("validated");
        assertThat(statuses.history).extracting(ImportStatusRecord::dryRun).containsOnly(false);
        assertThat(service.status(Principal.bootstrap(), result.importId())).isPresent();

        Principal other = new Principal("other", CredentialType.SESSION, Set.of("admin.import"), Set.of(), false);
        assertThat(service.status(other, result.importId())).isEmpty();
    }

    @Test
    void applyIgnoresImportedScopeAndCreatesPrivateOwnedEntities() throws Exception {
        ObjectNode data = base();
        ObjectNode gateway =
                data.withObjectProperty("entities").withArray("gateways").addObject();
        gateway.put("name", "offline");
        gateway.put("url", "https://offline.example/mcp");
        gateway.put("transport", "STREAMABLEHTTP");
        gateway.put("enabled", false);
        gateway.put("visibility", "public");
        gateway.put("team_id", "attacker-team");
        gateway.put("owner_id", "attacker");
        ObjectNode server =
                data.withObjectProperty("entities").withArray("servers").addObject();
        server.put("name", "view");
        server.put("enabled", true);
        server.put("visibility", "public");

        TestRegistry registry = new TestRegistry();
        TestServers servers = new TestServers();
        GatewayRegistryService gateways = new GatewayRegistryService(registry, null);
        ServerRegistryService serverRegistry = new ServerRegistryService(servers, registry);
        ConfigurationImportService service = new ConfigurationImportService(
                registry, servers, null, null, Optional.of("secret"), gateways, serverRegistry);
        var result =
                service.apply(Principal.bootstrap(), data, ConfigurationImportService.ConflictStrategy.UPDATE, null);

        assertThat(result.status()).isEqualTo("completed");
        assertThat(result.created()).isEqualTo(2);
        assertThat(registry.gateways).singleElement().satisfies(value -> {
            assertThat(value.visibility()).isEqualTo(Visibility.PRIVATE);
            assertThat(value.teamId()).isNull();
            assertThat(value.ownerId()).isEqualTo("bootstrap");
        });
        assertThat(servers.values).singleElement().satisfies(value -> {
            assertThat(value.visibility()).isEqualTo(Visibility.PRIVATE);
            assertThat(value.teamId()).isNull();
            assertThat(value.ownerId()).isEqualTo("bootstrap");
        });
    }

    @Test
    void applyRoutesJdbcLocalToolThroughTransactionalOutboxWithoutDirectJournalPublish() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:configuration-import-outbox;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(2);

        try (HikariDataSource dataSource = new HikariDataSource(config)) {
            JdbcSchemaMigratorTestAccess.create(
                            dataSource, StandardDatabaseDialect.POSTGRESQL, List.of(new LocalCatalogJdbcModule()))
                    .migrate();
            SecretCipher cipher =
                    SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            JdbcLocalCatalogStore local = new JdbcLocalCatalogStore(dataSource, cipher);
            TestRegistry registry = new TestRegistry();
            TestServers servers = new TestServers();
            RegistryChangePublisher changes =
                    new RegistryChangePublisher(new JdbcNotificationJournal(dataSource, cipher), registry, servers);
            ConfigurationImportService service = new ConfigurationImportService(
                    registry,
                    servers,
                    null,
                    null,
                    Optional.of("secret"),
                    new GatewayRegistryService(registry, null),
                    new ServerRegistryService(servers, registry, local),
                    changes,
                    null,
                    local);

            ObjectNode data = base();
            ObjectNode tool =
                    data.withObjectProperty("entities").withArray("tools").addObject();
            tool.put("name", "outbox-tool");
            tool.put("url", "https://api.example/outbox");
            tool.put("integration_type", "REST");
            tool.put("request_type", "GET");

            var result = service.apply(
                    Principal.bootstrap(), data, ConfigurationImportService.ConflictStrategy.UPDATE, null);

            assertThat(result.status()).isEqualTo("completed");
            assertThat(local.findToolByName("outbox-tool")).isPresent();
            try (Connection connection = dataSource.getConnection();
                    Statement statement = connection.createStatement()) {
                try (ResultSet rs =
                        statement.executeQuery("SELECT event_type,entity_id FROM clever_notification_outbox")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString("event_type")).isEqualTo("TOOLS_LIST_CHANGED");
                    assertThat(rs.getString("entity_id"))
                            .isEqualTo(local.findToolByName("outbox-tool")
                                    .orElseThrow()
                                    .id());
                    assertThat(rs.next()).isFalse();
                }
                try (ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM clever_notification_event")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getInt(1)).isZero();
                }
            }
        }
    }

    private static ObjectNode base() {
        ObjectNode data = JSON.createObjectNode();
        data.put("version", "2026-07-28");
        data.put("exported_at", "2026-08-26T00:00:00Z");
        data.putObject("entities");
        return data;
    }

    private static final class TestImportStatuses implements ImportStatusStore {
        private ImportStatusRecord value;
        private final List<ImportStatusRecord> history = new ArrayList<>();

        public void upsert(ImportStatusRecord status) {
            value = status;
            history.add(status);
        }

        public Optional<ImportStatusRecord> get(String importId) {
            return value != null && value.importId().equals(importId) ? Optional.of(value) : Optional.empty();
        }

        public int deleteCompletedOlderThan(long completedBefore) {
            return 0;
        }
    }

    private static final class TestRegistry implements RegistryStore {
        private final List<GatewayRecord> gateways = new ArrayList<>();

        public List<GatewayRecord> listGateways() {
            return List.copyOf(gateways);
        }

        public Optional<GatewayRecord> getGateway(String id) {
            return gateways.stream().filter(v -> v.id().equals(id)).findFirst();
        }

        public GatewayRecord createGateway(GatewayRecord gateway) {
            gateways.add(gateway);
            return gateway;
        }

        public GatewayRecord updateGateway(GatewayRecord gateway) {
            for (int i = 0; i < gateways.size(); i++)
                if (gateways.get(i).id().equals(gateway.id())) {
                    GatewayRecord next = new GatewayRecord(
                            gateway.id(),
                            gateway.name(),
                            gateway.url(),
                            gateway.transport(),
                            gateway.authType(),
                            gateway.oauthConfig(),
                            gateway.enabled(),
                            gateway.visibility(),
                            gateway.teamId(),
                            gateway.ownerId(),
                            gateway.addHeaders(),
                            gateway.removeHeaders(),
                            gateway.createdAt(),
                            gateway.updatedAt(),
                            gateway.version() + 1,
                            gateway.toolCount(),
                            gateway.promptCount(),
                            gateway.resourceCount(),
                            gateway.mode());
                    gateways.set(i, next);
                    return next;
                }
            throw new IllegalArgumentException("missing gateway");
        }

        public boolean deleteGateway(String id) {
            return gateways.removeIf(v -> v.id().equals(id));
        }

        public void replaceSnapshot(
                String gatewayId, List<ToolRecord> tools, List<ResourceRecord> resources, List<PromptRecord> prompts) {}

        public List<ToolRecord> listTools() {
            return List.of();
        }

        public List<ToolRecord> listTools(boolean includeInactive) {
            return List.of();
        }

        public Optional<ToolRecord> getTool(String id) {
            return Optional.empty();
        }

        public List<ResourceRecord> listResources() {
            return List.of();
        }

        public List<ResourceRecord> listResources(boolean includeInactive) {
            return List.of();
        }

        public Optional<ResourceRecord> getResource(String id) {
            return Optional.empty();
        }

        public List<PromptRecord> listPrompts() {
            return List.of();
        }

        public List<PromptRecord> listPrompts(boolean includeInactive) {
            return List.of();
        }

        public Optional<PromptRecord> getPrompt(String id) {
            return Optional.empty();
        }

        public List<ToolRecord> findToolsByName(String name) {
            return List.of();
        }

        public List<ResourceRecord> findResourcesByUri(String uri) {
            return List.of();
        }

        public List<PromptRecord> findPromptsByName(String name) {
            return List.of();
        }
    }

    private static final class TestGrpcServices implements GrpcServiceStore {
        private final List<GrpcServiceRecord> values = new ArrayList<>();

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
            values.add(value);
            return value;
        }

        public GrpcServiceRecord update(GrpcServiceRecord value, long expectedVersion) {
            for (int i = 0; i < values.size(); i++)
                if (values.get(i).id().equals(value.id())) {
                    GrpcServiceRecord current = values.get(i);
                    if (current.version() != expectedVersion) throw new IllegalStateException("version conflict");
                    GrpcServiceRecord next = new GrpcServiceRecord(
                            value.id(),
                            value.name(),
                            value.target(),
                            value.description(),
                            value.reflectionEnabled(),
                            value.tlsEnabled(),
                            value.tlsCertPath(),
                            value.tlsKeyPath(),
                            value.grpcMetadata(),
                            value.tags(),
                            value.timeoutMs(),
                            value.maxMessageBytes(),
                            value.enabled(),
                            value.visibility(),
                            value.teamId(),
                            value.ownerId(),
                            value.createdAt(),
                            value.updatedAt(),
                            expectedVersion + 1);
                    values.set(i, next);
                    return next;
                }
            throw new IllegalArgumentException("missing gRPC service");
        }

        public boolean delete(String id) {
            return values.removeIf(v -> v.id().equals(id));
        }

        public Optional<GrpcDiscoverySnapshot> discovery(String serviceId) {
            return Optional.empty();
        }

        public GrpcDiscoverySnapshot saveDiscovery(GrpcDiscoverySnapshot value) {
            return value;
        }
    }

    private static final class TestServers implements ServerStore {
        private final List<ServerRecord> values = new ArrayList<>();

        public List<ServerRecord> list() {
            return List.copyOf(values);
        }

        public Optional<ServerRecord> get(String id) {
            return values.stream().filter(v -> v.id().equals(id)).findFirst();
        }

        public ServerRecord create(ServerRecord server) {
            values.add(server);
            return server;
        }

        public ServerRecord update(ServerRecord server) {
            for (int i = 0; i < values.size(); i++)
                if (values.get(i).id().equals(server.id())) {
                    values.set(i, server);
                    return server;
                }
            throw new IllegalArgumentException("missing server");
        }

        public boolean delete(String id) {
            return values.removeIf(v -> v.id().equals(id));
        }
    }
}

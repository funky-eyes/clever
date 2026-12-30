package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class JdbcGatewayToolSnapshotLoaderTest {
    @Test
    void accessProjectionPreservesAudiencePolicyAndIsolatedSnapshotState() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:access-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (HikariDataSource dataSource = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.H2).migrate();
            SecretCipher cipher = SecretCipher.fromBase64(Optional.empty());
            JdbcRegistryStore store = new JdbcRegistryStore(dataSource, cipher);
            ObjectMapper json = JsonMapper.builderWithJackson2Defaults().build();
            long now = System.currentTimeMillis();
            store.createGateway(new GatewayRecord(
                    "g",
                    "gateway",
                    "https://example.org/mcp",
                    "streamable_http",
                    "open",
                    null,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    Map.of(),
                    List.of(),
                    now,
                    now,
                    1,
                    0,
                    0,
                    0));
            var loader = new JdbcGatewayToolSnapshotLoader(dataSource, cipher);
            String[] metadata = {
                "{}",
                "{\"ui\":{\"visibility\":[\"app\"]}}",
                "{\"ui\":{\"visibility\":[\"model\"]}}",
                "{\"ui\":{\"visibility\":[\"app\",\"model\"],\"resourceUri\":\"invalid\"}}",
                "{\"ui\":\"malformed\"}",
                "{}",
                "{}",
                "{\"ui\":{\"visibility\":[\"model\"]}}"
            };
            String appDescriptor =
                    "{\"extensionMetadata\":{\"io.modelcontextprotocol/ui\":{\"visibility\":[\"app\"]}}}";
            String[] descriptors = {
                null, null, null, null, null, appDescriptor, "{\"extensionMetadata\":\"malformed\"}", appDescriptor
            };
            boolean[][] expected = {
                {true, true},
                {false, true},
                {true, false},
                {false, false},
                {false, false},
                {false, true},
                {false, false},
                {true, false}
            };
            for (int i = 0; i < metadata.length; i++) {
                var meta = json.readTree(metadata[i]);
                var tool = new ToolRecord(
                        "t",
                        "g",
                        "tool",
                        null,
                        json.readTree("{\"type\":\"object\"}"),
                        null,
                        null,
                        meta,
                        descriptors[i] == null ? null : json.readTree(descriptors[i]),
                        true,
                        Visibility.PRIVATE,
                        "team",
                        "owner",
                        now,
                        now,
                        i + 1);
                store.replaceSnapshot("g", List.of(tool), List.of(), List.of());
                var snapshot = loader.load();
                var listing = snapshot.listedTools().getFirst();
                assertThat(listing.id()).isEqualTo("t");
                assertThat(listing.readableBy(Principal.anonymous())).isFalse();
                assertThat(listing.readableBy(Principal.bootstrap())).isFalse();
                var owner = new Principal(
                        "owner",
                        CredentialType.SESSION,
                        java.util.Set.of("tools.read"),
                        java.util.Set.of("team"),
                        false);
                assertThat(listing.readableBy(owner)).isTrue();
                var mutable = listing.descriptor();
                ((ObjectNode) mutable.get("inputSchema")).put("type", "null");
                mutable.remove("_meta");
                var again = snapshot.listedTools().getFirst().descriptor();
                assertThat(again.path("inputSchema").path("type").asText()).isEqualTo("object");
                assertThat(again.get("_meta")).isEqualTo(meta);
                assertThat(snapshot.listedTools().getFirst()).isSameAs(listing);
                var projection = snapshot.findToolAccessByName("tool").getFirst();
                assertThat(projection.modelVisible()).as("model case %s", i).isEqualTo(expected[i][0]);
                assertThat(projection.appVisible()).as("app case %s", i).isEqualTo(expected[i][1]);
                var exposed = snapshot.findToolsByName("tool").getFirst();
                assertThat(snapshot.matchingToolAccess(exposed)).isEqualTo(projection);
                ((ObjectNode) exposed.meta()).put("plugin-mutated", true);
                assertThat(snapshot.matchingToolAccess(exposed)).isNull();
                assertThat(snapshot.findToolAccessByName("tool").getFirst()).isEqualTo(projection);
                assertThat(snapshot.matchingToolAccess(snapshot.getTool("t").orElseThrow()))
                        .isEqualTo(projection);
                assertThat(snapshot.findToolAccessByName("TOOL")).isEmpty();
            }
        }
    }

    @Test
    void capturesScopeAndCredentialsAndDoesNotExposeMutableJson() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:snapshot-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (HikariDataSource dataSource = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.H2).migrate();
            SecretCipher cipher =
                    SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            JdbcRegistryStore store = new JdbcRegistryStore(dataSource, cipher);
            ObjectMapper json = JsonMapper.builderWithJackson2Defaults().build();
            long now = System.currentTimeMillis();
            GatewayRecord gateway = new GatewayRecord(
                    "g",
                    "gateway",
                    "https://example.org/mcp",
                    "streamable_http",
                    "oauth",
                    json.readTree("{\"token\":\"secret\"}"),
                    true,
                    Visibility.PRIVATE,
                    "team",
                    "owner",
                    Map.of("Authorization", "Bearer secret"),
                    List.of("x-old"),
                    now,
                    now,
                    1,
                    0,
                    0,
                    0);
            store.createGateway(gateway);
            ToolRecord tool = new ToolRecord(
                    "t",
                    "g",
                    "tool",
                    "desc",
                    json.readTree("{\"type\":\"object\"}"),
                    null,
                    null,
                    null,
                    true,
                    Visibility.PRIVATE,
                    "team",
                    "owner",
                    now,
                    now,
                    1);
            store.replaceSnapshot("g", List.of(tool), List.of(), List.of());

            JdbcGatewayToolSnapshotLoader loader = new JdbcGatewayToolSnapshotLoader(dataSource, cipher);
            var local = new icu.funkye.clever.localcatalog.LocalToolRecord(
                    "l",
                    "local",
                    null,
                    "https://example.org/local",
                    "GET",
                    null,
                    null,
                    json.createObjectNode().put("type", "object"),
                    null,
                    null,
                    null,
                    json.createArrayNode(),
                    null,
                    null,
                    null,
                    null,
                    true,
                    Visibility.PRIVATE,
                    "team",
                    "owner",
                    now,
                    now,
                    1);
            new JdbcLocalCatalogStore(dataSource, cipher).createTool(local);
            try (var connection = dataSource.getConnection();
                    var ps = connection.prepareStatement(
                            """
                            UPDATE clever_local_tool SET headers_enc=?,auth_type='bearer',auth_config_enc=?,
                                query_mapping_json='{"query":"value"}',header_mapping_json='{"header":"value"}',
                                cookie_mapping_json='{"cookie":"value"}',body_mode='json',
                                allowlist_json='["example.org"]',plugin_chain_pre_json='[]',plugin_chain_post_json='[]'
                            WHERE id='l'
                            """)) {
                ps.setString(1, cipher.encrypt("{\"Authorization\":\"Bearer test-secret\"}"));
                ps.setString(2, cipher.encrypt("{\"token\":\"test-secret\"}"));
                ps.executeUpdate();
            }
            var agent = new icu.funkye.clever.a2a.A2AAgentRecord(
                    "a",
                    "agent",
                    "https://example.org/a2a",
                    "jsonrpc",
                    "1.0",
                    "agent description",
                    List.of(),
                    "bearer",
                    json.createObjectNode().put("token", "agent-secret"),
                    List.of(),
                    null,
                    true,
                    Visibility.PRIVATE,
                    "team",
                    "owner",
                    now,
                    now,
                    1);
            new JdbcA2AAgentStore(dataSource, cipher).create(agent);
            var grpc = new icu.funkye.clever.grpc.GrpcServiceRecord(
                    "r",
                    "grpc",
                    "example.org:443",
                    null,
                    true,
                    true,
                    null,
                    null,
                    json.createObjectNode().put("authorization", "secret"),
                    List.of(),
                    1000L,
                    1000L,
                    true,
                    Visibility.PRIVATE,
                    "team",
                    "owner",
                    now,
                    now,
                    1);
            var grpcStore = new JdbcGrpcServiceStore(dataSource, cipher);
            grpcStore.create(grpc);
            var method = new icu.funkye.clever.grpc.GrpcMethodDefinition(
                    "pkg.Service",
                    "Method",
                    "pkg.Service/Method",
                    "Input",
                    "Output",
                    false,
                    false,
                    json.createObjectNode().put("type", "object"),
                    null);
            grpcStore.saveDiscovery(
                    new icu.funkye.clever.grpc.GrpcDiscoverySnapshot("r", 1, true, 1, List.of(method), null, now));
            var server = new icu.funkye.clever.servers.ServerRecord(
                    "s",
                    "server",
                    null,
                    null,
                    List.of(),
                    true,
                    Visibility.PRIVATE,
                    "team",
                    "owner",
                    java.util.Set.of(),
                    java.util.Set.of(),
                    java.util.Set.of(),
                    java.util.Set.of(),
                    java.util.Set.of(),
                    now,
                    now,
                    1);
            new JdbcServerStore(dataSource).create(server);
            try (var connection = dataSource.getConnection();
                    var statement = connection.createStatement()) {
                statement.executeUpdate(
                        "INSERT INTO clever_server_entity(server_id,entity_type,entity_id) VALUES ('s','tool','l')");
                statement.executeUpdate(
                        "INSERT INTO clever_server_entity(server_id,entity_type,entity_id) VALUES ('s','a2a','a')");
                statement.executeUpdate(
                        "INSERT INTO clever_server_entity(server_id,entity_type,entity_id) VALUES ('s','grpc','r')");
            }
            var snapshot = loader.load();
            var localStore = new JdbcLocalCatalogStore(dataSource, cipher);
            var agentStore = new JdbcA2AAgentStore(dataSource, cipher);
            var serverStore = new JdbcServerStore(dataSource);
            assertThat(snapshot.discovery().agents()).isEqualTo(agentStore.list(true));
            assertThat(snapshot.discovery().services()).isEqualTo(grpcStore.list(true));
            assertThat(snapshot.discovery().discoveries().get("r"))
                    .isEqualTo(grpcStore.discovery("r").orElseThrow());
            assertThat(snapshot.discovery().servers().get("s"))
                    .isEqualTo(serverStore.get("s").orElseThrow());
            var actualLocal = localStore.getTool("l").orElseThrow();
            var projectedLocal = snapshot.discovery().localTools().getFirst();
            assertThat(projectedLocal).isEqualTo(actualLocal);
            assertThat(snapshot.discovery().localToolsNamed("local")).containsExactly(actualLocal);
            assertThat(snapshot.discovery().localToolsNamed("LOCAL")).isEmpty();
            assertThat(snapshot.discovery().localToolById("l")).contains(actualLocal);
            assertThat(snapshot.discovery().agentsNamed("agent"))
                    .containsExactly(agentStore.get("a").orElseThrow());
            assertThat(snapshot.discovery().agentsNamed("Agent")).isEmpty();
            assertThat(snapshot.discovery().agentById("a"))
                    .contains(agentStore.get("a").orElseThrow());
            var grpcName = icu.funkye.clever.grpc.GrpcMcpToolProvider.toolName(grpc, method);
            assertThat(snapshot.discovery().grpcBindingsNamed(grpcName)).hasSize(1);
            assertThat(snapshot.discovery().grpcBindingsNamed(grpcName.toUpperCase(java.util.Locale.ROOT)))
                    .isEmpty();
            assertThat(snapshot.discovery().localToolsNamed(null)).isEmpty();
            assertThat(snapshot.discovery().agentsNamed(null)).isEmpty();
            assertThat(snapshot.discovery().grpcBindingsNamed(null)).isEmpty();
            ((ObjectNode) snapshot.discovery().localToolById("l").orElseThrow().authConfig()).put("token", "changed");
            ((ObjectNode) snapshot.discovery().agentsNamed("agent").getFirst().authConfig()).put("token", "changed");
            ((ObjectNode) snapshot.discovery()
                            .grpcBindingsNamed(grpcName)
                            .getFirst()
                            .method()
                            .inputSchema())
                    .put("type", "changed");
            assertThat(snapshot.discovery()
                            .localToolById("l")
                            .orElseThrow()
                            .authConfig()
                            .path("token")
                            .asText())
                    .isEqualTo("test-secret");
            assertThat(snapshot.discovery()
                            .agentById("a")
                            .orElseThrow()
                            .authConfig()
                            .path("token")
                            .asText())
                    .isEqualTo("agent-secret");
            assertThat(snapshot.discovery()
                            .grpcBindingsNamed(grpcName)
                            .getFirst()
                            .method()
                            .inputSchema()
                            .path("type")
                            .asText())
                    .isEqualTo("object");
            try (var threads = java.util.concurrent.Executors.newFixedThreadPool(8)) {
                var checks = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
                for (int i = 0; i < 64; i++) {
                    checks.add(threads.submit(() -> snapshot.discovery()
                                            .localToolsNamed("local")
                                            .size()
                                    == 1
                            && snapshot.discovery().agentsNamed("agent").size() == 1
                            && snapshot.discovery().grpcBindingsNamed(grpcName).size() == 1));
                }
                for (var check : checks) assertThat(check.get()).isTrue();
            }
            assertThat(projectedLocal.id()).isEqualTo(actualLocal.id());
            assertThat(projectedLocal.inputSchema()).isEqualTo(actualLocal.inputSchema());
            assertThat(projectedLocal.visibility()).isEqualTo(actualLocal.visibility());
            assertThat(projectedLocal.teamId()).isEqualTo(actualLocal.teamId());
            assertThat(snapshot.discovery().localTools())
                    .extracting(icu.funkye.clever.localcatalog.LocalToolRecord::id)
                    .containsExactly("l");
            ((ObjectNode) projectedLocal.headers()).put("Authorization", "modified");
            ((ObjectNode) projectedLocal.authConfig()).put("token", "modified");
            ((ObjectNode) projectedLocal.queryMapping()).put("query", "modified");
            ((ObjectNode) projectedLocal.headerMapping()).put("header", "modified");
            ((ObjectNode) projectedLocal.cookieMapping()).put("cookie", "modified");
            var unmodifiedLocal = snapshot.discovery().localTools().getFirst();
            assertThat(unmodifiedLocal).isEqualTo(actualLocal);
            assertThat(snapshot.discovery().agents())
                    .extracting(icu.funkye.clever.a2a.A2AAgentRecord::id)
                    .containsExactly("a");
            assertThat(snapshot.discovery().services())
                    .extracting(icu.funkye.clever.grpc.GrpcServiceRecord::id)
                    .containsExactly("r");
            assertThat(snapshot.discovery().discoveries().get("r").methods()).hasSize(1);
            ((ObjectNode) snapshot.discovery()
                            .discoveries()
                            .get("r")
                            .methods()
                            .getFirst()
                            .inputSchema())
                    .put("type", "changed");
            assertThat(snapshot.discovery()
                            .discoveries()
                            .get("r")
                            .methods()
                            .getFirst()
                            .inputSchema()
                            .path("type")
                            .asText())
                    .isEqualTo("object");
            ((ObjectNode) snapshot.discovery().agents().getFirst().authConfig()).put("token", "changed");
            assertThat(snapshot.discovery()
                            .agents()
                            .getFirst()
                            .authConfig()
                            .path("token")
                            .asText())
                    .isEqualTo("agent-secret");
            assertThat(snapshot.discovery().servers().get("s").toolIds()).containsExactly("l");
            assertThat(snapshot.discovery().servers().get("s").a2aAgentIds()).containsExactly("a");
            assertThat(snapshot.discovery().servers().get("s").grpcServiceIds()).containsExactly("r");
            ((ObjectNode) snapshot.discovery().localTools().getFirst().inputSchema()).put("type", "modified");
            assertThat(snapshot.discovery()
                            .localTools()
                            .getFirst()
                            .inputSchema()
                            .path("type")
                            .asText())
                    .isEqualTo("object");
            ((ObjectNode) snapshot.discovery().services().getFirst().grpcMetadata()).put("authorization", "modified");
            assertThat(snapshot.discovery()
                            .services()
                            .getFirst()
                            .grpcMetadata()
                            .path("authorization")
                            .asText())
                    .isEqualTo("secret");
            assertThat(snapshot.listGateways()).isEqualTo(store.listGateways());
            assertThat(snapshot.listTools(true)).isEqualTo(store.listTools(true));
            assertThat(snapshot.listTools(false)).isEqualTo(store.listTools(false));
            assertThat(snapshot.findToolsByName("tool")).isEqualTo(store.findToolsByName("tool"));
            GatewayRecord actual = snapshot.getGateway("g").orElseThrow();
            assertThat(actual.teamId()).isEqualTo("team");
            assertThat(actual.ownerId()).isEqualTo("owner");
            assertThat(actual.addHeaders()).containsEntry("Authorization", "Bearer secret");
            assertThat(actual.oauthConfig().path("token").asText()).isEqualTo("secret");
            assertThat(snapshot.findToolsByName("tool"))
                    .extracting(ToolRecord::id)
                    .containsExactly("t");
            var access = snapshot.findToolAccessByName("tool");
            assertThat(access).hasSize(1);
            assertThat(access.getFirst().id()).isEqualTo("t");
            assertThat(access.getFirst().gatewayId()).isEqualTo("g");
            assertThat(access.getFirst().visibility()).isEqualTo(Visibility.PRIVATE);
            assertThat(access.getFirst().teamId()).isEqualTo("team");
            assertThat(access.getFirst().ownerId()).isEqualTo("owner");
            assertThat(access.getFirst().modelVisible()).isTrue();
            assertThat(access.getFirst().appVisible()).isTrue();
            var originalTool = snapshot.getTool("t").orElseThrow();
            assertThat(snapshot.matchingToolAccess(originalTool)).isEqualTo(access.getFirst());
            ((ObjectNode) originalTool.inputSchema()).put("type", "array");
            assertThat(snapshot.matchingToolAccess(originalTool))
                    .as("same ID and version must not hide a changed schema")
                    .isNull();
            org.assertj.core.api.Assertions.assertThatThrownBy(access::clear)
                    .isInstanceOf(UnsupportedOperationException.class);
            ((ObjectNode) actual.oauthConfig()).put("token", "modified");
            ((ObjectNode) snapshot.getTool("t").orElseThrow().inputSchema()).put("type", "modified");
            assertThat(snapshot.getGateway("g")
                            .orElseThrow()
                            .oauthConfig()
                            .path("token")
                            .asText())
                    .isEqualTo("secret");
            assertThat(snapshot.getTool("t")
                            .orElseThrow()
                            .inputSchema()
                            .path("type")
                            .asText())
                    .isEqualTo("object");
            store.replaceSnapshot("g", List.of(), List.of(), List.of());
            assertThat(snapshot.getTool("t")).isPresent();
            assertThat(loader.load().getTool("t")).isEmpty();
            assertThat(snapshot.findToolAccessByName("tool")).hasSize(1);
            assertThat(loader.load().findToolAccessByName("tool")).isEmpty();
            store.replaceSnapshot("g", List.of(tool), List.of(), List.of());
            GatewayRecord current = store.getGateway("g").orElseThrow();
            store.updateGateway(new GatewayRecord(
                    current.id(),
                    current.name(),
                    current.url(),
                    current.transport(),
                    current.authType(),
                    current.oauthConfig(),
                    false,
                    current.visibility(),
                    current.teamId(),
                    current.ownerId(),
                    current.addHeaders(),
                    current.removeHeaders(),
                    current.createdAt(),
                    current.updatedAt(),
                    current.version(),
                    0,
                    0,
                    0,
                    current.mode()));
            var disabled = loader.load();
            assertThat(disabled.listTools(false)).isEmpty();
            assertThat(disabled.findToolsByName("tool")).isEmpty();
            assertThat(disabled.findToolAccessByName("tool")).isEmpty();
            assertThat(disabled.matchingToolAccess(snapshot.getTool("t").orElseThrow()))
                    .isNull();
            assertThat(disabled.listTools(true)).extracting(ToolRecord::id).containsExactly("t");
            assertThat(disabled.getTool("t")).isPresent();
            try (var connection = dataSource.getConnection();
                    var ps = connection.prepareStatement("UPDATE clever_tool SET input_schema=? WHERE id='t'")) {
                ps.setString(1, "{broken");
                ps.executeUpdate();
            }
            Throwable storeToolFailure = org.assertj.core.api.Assertions.catchThrowable(() -> store.getTool("t"));
            Throwable snapshotToolFailure = org.assertj.core.api.Assertions.catchThrowable(loader::load);
            assertThat(storeToolFailure).isNotNull();
            assertThat(snapshotToolFailure).isInstanceOf(storeToolFailure.getClass());
            try (var connection = dataSource.getConnection();
                    var ps = connection.prepareStatement("UPDATE clever_tool SET input_schema=? WHERE id='t'")) {
                ps.setString(1, "{\"type\":\"object\"}");
                ps.executeUpdate();
            }
            try (var connection = dataSource.getConnection();
                    var statement = connection.createStatement()) {
                statement.executeUpdate("UPDATE clever_gateway SET oauth_config_enc='broken' WHERE id='g'");
            }
            Throwable storeGatewayFailure = org.assertj.core.api.Assertions.catchThrowable(() -> store.getGateway("g"));
            Throwable snapshotGatewayFailure = org.assertj.core.api.Assertions.catchThrowable(loader::load);
            assertThat(storeGatewayFailure).isNotNull();
            assertThat(snapshotGatewayFailure).isInstanceOf(storeGatewayFailure.getClass());
            try (var connection = dataSource.getConnection();
                    var statement = connection.createStatement()) {
                statement.executeUpdate("UPDATE clever_gateway SET oauth_config_enc=NULL WHERE id='g'");
            }
            try (var connection = dataSource.getConnection();
                    var statement = connection.createStatement()) {
                statement.executeUpdate("UPDATE clever_local_tool SET headers_enc='broken' WHERE id='l'");
            }
            Throwable storeLocalFailure = org.assertj.core.api.Assertions.catchThrowable(() -> localStore.getTool("l"));
            Throwable snapshotLocalFailure = org.assertj.core.api.Assertions.catchThrowable(loader::load);
            assertThat(storeLocalFailure).isNotNull();
            assertThat(snapshotLocalFailure).isInstanceOf(storeLocalFailure.getClass());
            try (var connection = dataSource.getConnection();
                    var statement = connection.createStatement()) {
                statement.executeUpdate("UPDATE clever_local_tool SET enabled=FALSE WHERE id='l'");
                statement.executeUpdate("UPDATE clever_a2a_agent SET enabled=FALSE,tags_json='broken' WHERE id='a'");
                statement.executeUpdate(
                        "UPDATE clever_grpc_service SET enabled=FALSE,grpc_metadata_enc='broken' WHERE id='r'");
                statement.executeUpdate("UPDATE clever_grpc_discovery SET methods_json='broken' WHERE service_id='r'");
            }
            var disabledDiscovery = loader.load().discovery();
            assertThat(disabledDiscovery.localTools()).isEmpty();
            assertThat(disabledDiscovery.agents()).isEmpty();
            assertThat(disabledDiscovery.services()).isEmpty();
            assertThat(disabledDiscovery.discoveries()).isEmpty();
            try (var connection = dataSource.getConnection();
                    var statement = connection.createStatement()) {
                statement.executeUpdate("UPDATE clever_local_tool SET enabled=TRUE,headers_enc=NULL WHERE id='l'");
                statement.executeUpdate("UPDATE clever_a2a_agent SET enabled=TRUE,tags_json='[]' WHERE id='a'");
                statement.executeUpdate(
                        "UPDATE clever_grpc_service SET enabled=TRUE,grpc_metadata_enc=NULL WHERE id='r'");
                statement.execute("DROP TABLE clever_grpc_discovery");
            }
            org.assertj.core.api.Assertions.assertThatThrownBy(loader::load).isInstanceOf(Exception.class);
            var withoutGrpc = new JdbcGatewayToolSnapshotLoader(
                            dataSource, cipher, new JdbcToolDiscoverySnapshotData.Capabilities(true, true, false))
                    .load();
            assertThat(withoutGrpc.discovery().capabilities().grpc()).isFalse();
            assertThat(withoutGrpc.discovery().agents()).hasSize(1);
            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> withoutGrpc.discovery().services())
                    .isInstanceOf(IllegalStateException.class);
            try (var connection = dataSource.getConnection();
                    var statement = connection.createStatement()) {
                statement.execute("DROP TABLE clever_a2a_agent");
                statement.execute("DROP TABLE clever_local_tool");
            }
            var disabledModules = new JdbcGatewayToolSnapshotLoader(
                            dataSource, cipher, new JdbcToolDiscoverySnapshotData.Capabilities(false, false, false))
                    .load();
            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> disabledModules.discovery().agents())
                    .isInstanceOf(IllegalStateException.class);
            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> disabledModules.discovery().localTools())
                    .isInstanceOf(IllegalStateException.class);
        }
    }
}

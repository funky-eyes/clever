package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.a2a.A2AAgentRecord;
import icu.funkye.clever.auth.*;
import icu.funkye.clever.grpc.GrpcMethodDefinition;
import icu.funkye.clever.grpc.GrpcServiceRecord;
import icu.funkye.clever.localcatalog.LocalToolRecord;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.registry.*;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.servers.ServerRecord;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.DecimalNode;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcCompositeSnapshotEqualityTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void exactJsonRejectsTypeScaleOrderNullAndUnsupportedValues() {
        assertThat(ExactSnapshotJson.same(null, JSON.nullNode())).isFalse();
        assertThat(ExactSnapshotJson.same(
                        DecimalNode.valueOf(new BigDecimal("1.0")), DecimalNode.valueOf(new BigDecimal("1.00"))))
                .isFalse();
        assertThat(ExactSnapshotJson.same(
                        JSON.createObjectNode().put("a", 1).put("b", 2),
                        JSON.createObjectNode().put("b", 2).put("a", 1)))
                .isFalse();
        assertThat(ExactSnapshotJson.same(
                        JSON.createArrayNode().add(1).add(2),
                        JSON.createArrayNode().add(2).add(1)))
                .isFalse();
        assertThat(ExactSnapshotJson.same(JSON.valueToTree(1), JSON.valueToTree(1L)))
                .isFalse();
        assertThat(ExactSnapshotJson.same(
                        JSON.getNodeFactory().pojoNode("x"),
                        JSON.getNodeFactory().pojoNode("x")))
                .isFalse();
        var deep = JSON.createObjectNode();
        var cursor = deep;
        for (int i = 0; i < 100; i++) cursor = cursor.putObject("x");
        assertThat(ExactSnapshotJson.same(deep, deep.deepCopy())).isFalse();
        var wide = JSON.createArrayNode();
        for (int i = 0; i < 20_001; i++) wide.add(i);
        assertThat(ExactSnapshotJson.same(wide, wide.deepCopy())).isFalse();
    }

    @Test
    void storedJsonRequiresExactOrderedTokensAndLeavesGenerationReuseBounded() {
        var wide = JSON.createArrayNode();
        for (int i = 0; i < 20_001; i++) wide.add(i);
        var other = wide.deepCopy();
        assertThat(ExactSnapshotJson.verifyReads(() -> ExactSnapshotJson.same(wide, other)))
                .isTrue();
        other.add(42);
        assertThat(ExactSnapshotJson.verifyReads(() -> ExactSnapshotJson.same(wide, other)))
                .isFalse();
        other.remove(0);
        assertThat(ExactSnapshotJson.verifyReads(() -> ExactSnapshotJson.same(wide, other)))
                .isFalse();
        assertThat(ExactSnapshotJson.verifyReads(() -> ExactSnapshotJson.same(
                        JSON.createObjectNode().put("a", true).put("b", true),
                        JSON.createObjectNode().put("b", true).put("a", true))))
                .isFalse();
        assertThat(ExactSnapshotJson.verifyReads(
                        () -> ExactSnapshotJson.same(JSON.valueToTree(1), JSON.valueToTree(1L))))
                .isFalse();
        assertThat(ExactSnapshotJson.verifyReads(() -> ExactSnapshotJson.same(
                        DecimalNode.valueOf(new BigDecimal("1.0")), DecimalNode.valueOf(new BigDecimal("1.00")))))
                .isFalse();
        var unknown = JSON.getNodeFactory().pojoNode("unsupported");
        assertThat(ExactSnapshotJson.verifyReads(() -> ExactSnapshotJson.same(unknown, unknown)))
                .isFalse();
        assertThat(ExactSnapshotJson.same(wide, wide)).isFalse();
    }

    @Test
    void caseVariantDuplicateGatewayHeadersNeverPermitReuse() {
        var gateway = new GatewayRecord(
                "g",
                "name",
                "https://example.invalid",
                "streamable_http",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                Map.of("Foo", "one", "foo", "two"),
                List.of(),
                1,
                1,
                1,
                0,
                0,
                0);
        assertThat(ExactSnapshotRecords.gateway(gateway, gateway)).isFalse();
        var safe = new GatewayRecord(
                "g",
                "name",
                "https://example.invalid",
                "streamable_http",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                Map.of("Foo", "one"),
                List.of(),
                1,
                1,
                1,
                0,
                0,
                0);
        assertThat(ExactSnapshotRecords.gateway(safe, safe)).isTrue();
    }

    @Test
    void oversizedJsonDoesNotStopScheduledRefresh() throws Exception {
        var wide = JSON.createArrayNode();
        for (int i = 0; i < 20_001; i++) wide.add(i);
        var loads = new AtomicInteger();
        var third = new CountDownLatch(1);
        try (var snapshot = new icu.funkye.clever.snapshot.BoundedSnapshot<JsonNode>(
                () -> {
                    if (loads.incrementAndGet() >= 3) third.countDown();
                    return wide.deepCopy();
                },
                Duration.ofMillis(20),
                Duration.ofSeconds(2),
                ExactSnapshotJson::same)) {
            snapshot.start();
            assertThat(third.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(snapshot.get().size()).isEqualTo(20_001);
            assertThat(snapshot.refreshFailures()).isZero();
        }
    }

    @Test
    void jsonFieldInventoryMakesFutureRecordAdditionsFailReview() {
        assertJsonFields(GatewayRecord.class, "oauthConfig");
        assertJsonFields(ToolRecord.class, "inputSchema", "outputSchema", "annotations", "meta", "descriptor");
        assertJsonFields(
                LocalToolRecord.class,
                "headers",
                "inputSchema",
                "outputSchema",
                "annotations",
                "extensionMetadata",
                "tags",
                "authConfig",
                "queryMapping",
                "headerMapping",
                "cookieMapping",
                "allowlist",
                "pluginChainPre",
                "pluginChainPost");
        assertJsonFields(A2AAgentRecord.class, "authConfig");
        assertJsonFields(GrpcServiceRecord.class, "grpcMetadata");
        assertJsonFields(GrpcMethodDefinition.class, "inputSchema", "outputSchema");
        assertFields(
                GatewayRecord.class,
                "id name url transport authType oauthConfig enabled visibility teamId ownerId addHeaders removeHeaders createdAt updatedAt version toolCount promptCount resourceCount mode");
        assertFields(
                ToolRecord.class,
                "id gatewayId name description inputSchema outputSchema annotations meta descriptor enabled visibility teamId ownerId createdAt updatedAt version");
        assertFields(
                LocalToolRecord.class,
                "id name displayName url requestType description headers inputSchema outputSchema annotations extensionMetadata jsonPathFilter tags authType authConfig rateLimit timeoutMs baseUrl pathTemplate queryMapping headerMapping cookieMapping bodyMode bodyArgument bodyContentType exposePassthrough allowlist pluginChainPre pluginChainPost enabled visibility teamId ownerId createdAt updatedAt version");
        assertFields(
                A2AAgentRecord.class,
                "id name endpointUrl agentType protocolVersion description passthroughHeaders authType authConfig tags timeoutMs enabled visibility teamId ownerId createdAt updatedAt version");
        assertFields(
                GrpcServiceRecord.class,
                "id name target description reflectionEnabled tlsEnabled tlsCertPath tlsKeyPath grpcMetadata tags timeoutMs maxMessageBytes enabled visibility teamId ownerId createdAt updatedAt version");
        assertFields(
                GrpcMethodDefinition.class,
                "serviceName methodName fullName inputType outputType clientStreaming serverStreaming inputSchema outputSchema");
        assertFields(
                icu.funkye.clever.grpc.GrpcDiscoverySnapshot.class,
                "serviceId configVersion reachable serviceCount methods descriptorSetBase64 lastReflection");
        assertFields(
                ServerRecord.class,
                "id name description icon tags enabled visibility teamId ownerId toolIds resourceIds promptIds a2aAgentIds grpcServiceIds createdAt updatedAt version incarnation");
        assertFields(UserIdentity.class, "id username email displayName");
        assertFields(SessionTokenRecord.class, "jti userId issuedAt expiresAt revokedAt");
        assertFields(
                ApiTokenRecord.class,
                "jti subject name permissions teams admin issuedAt expiresAt revokedAt suspended");
        assertFields(
                WorkloadRecord.class,
                "id kind name permissions teams serverIds enabled createdBy createdAt updatedAt version");
        assertFields(WorkloadCredentialRecord.class, "id workloadId name secretHash issuedAt expiresAt revokedAt");
        assertTypes(
                GatewayRecord.class,
                "String String String String String JsonNode boolean Visibility String String Map List long long long int int int GatewayMode");
        assertTypes(
                ToolRecord.class,
                "String String String String JsonNode JsonNode JsonNode JsonNode JsonNode boolean Visibility String String long long long");
        assertTypes(
                LocalToolRecord.class,
                "String String String String String String JsonNode JsonNode JsonNode JsonNode JsonNode String JsonNode String JsonNode Integer Long String String JsonNode JsonNode JsonNode String String String boolean JsonNode JsonNode JsonNode boolean Visibility String String long long long");
        assertTypes(
                A2AAgentRecord.class,
                "String String String String String String List String JsonNode List Long boolean Visibility String String long long long");
        assertTypes(
                GrpcServiceRecord.class,
                "String String String String boolean boolean String String JsonNode List Long Long boolean Visibility String String long long long");
        assertTypes(GrpcMethodDefinition.class, "String String String String String boolean boolean JsonNode JsonNode");
        assertTypes(icu.funkye.clever.grpc.GrpcDiscoverySnapshot.class, "String long boolean int List String long");
        assertTypes(
                ServerRecord.class,
                "String String String String List boolean Visibility String String Set Set Set Set Set long long long String");
        assertTypes(UserIdentity.class, "String String String String");
        assertTypes(SessionTokenRecord.class, "String String long long long");
        assertTypes(ApiTokenRecord.class, "String String String Set Set boolean long long Long boolean");
        assertTypes(WorkloadRecord.class, "String WorkloadKind String Set Set Set boolean String long long long");
        assertTypes(WorkloadCredentialRecord.class, "String String String String long long Long");
    }

    private static void assertFields(Class<?> record, String expected) {
        assertThat(Arrays.stream(record.getRecordComponents()).map(java.lang.reflect.RecordComponent::getName))
                .as(record.getSimpleName())
                .containsExactly(expected.split(" "));
    }

    private static void assertTypes(Class<?> record, String expected) {
        assertThat(Arrays.stream(record.getRecordComponents())
                        .map(c -> c.getType().getSimpleName()))
                .as(record.getSimpleName() + " types")
                .containsExactly(expected.split(" "));
    }

    private static void assertJsonFields(Class<?> record, String... expected) {
        var fields = Arrays.stream(record.getRecordComponents())
                .filter(c -> JsonNode.class.isAssignableFrom(c.getType()))
                .map(java.lang.reflect.RecordComponent::getName)
                .collect(Collectors.toSet());
        assertThat(fields).as(record.getSimpleName()).containsExactlyInAnyOrder(expected);
    }

    @Test
    void exactSnapshotsIncludeCredentialsScopeSchemasServerAgentPluginsAndGovernance() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:equality-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        long now = Instant.now().getEpochSecond();
        var identities = new JdbcIdentityStore(ds);
        identities.ensureBuiltInRoles();
        var user = identities.createUser("snapshot-equality", null, null, "hash", false, List.of());
        var session = new SessionTokenRecord("session", user.id(), now, now + 600, 0);
        assertThat(new JdbcSessionTokenStore(ds).createForUserVersion(session, user.version()))
                .isTrue();
        var claims = new LocalJwtService.TokenClaims(
                user.id(), "session", "session", Set.of(), null, false, false, now, now + 600);
        var workloads = new JdbcWorkloadStore(ds);
        workloads.create(new WorkloadRecord(
                "w", WorkloadKind.AGENT, "agent", Set.of("tools.read"), null, Set.of(), true, user.id(), now, now, 1));
        var credential = new WorkloadCredentialService(workloads, new JdbcWorkloadCredentialStore(ds))
                .issue("w", "primary", Duration.ofMinutes(5), now);
        var registry = new JdbcRegistryStore(ds, cipher);
        registry.createGateway(new GatewayRecord(
                "g",
                "gateway",
                "https://example.invalid/mcp",
                "streamable_http",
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
                1,
                0,
                0,
                0));
        registry.replaceSnapshot(
                "g",
                List.of(new ToolRecord(
                        "t",
                        "g",
                        "echo",
                        null,
                        JSON.createObjectNode().put("type", "object"),
                        null,
                        null,
                        null,
                        null,
                        true,
                        Visibility.PUBLIC,
                        null,
                        null,
                        1,
                        1,
                        1)),
                List.of(),
                List.of());
        new JdbcServerStore(ds)
                .create(new ServerRecord(
                        "s",
                        "server",
                        null,
                        null,
                        List.of(),
                        true,
                        Visibility.PUBLIC,
                        null,
                        null,
                        Set.of("t"),
                        Set.of(),
                        Set.of(),
                        1,
                        1,
                        1));
        new JdbcA2AAgentStore(ds, cipher)
                .create(new A2AAgentRecord(
                        "a",
                        "agent",
                        "https://example.invalid/a2a",
                        "jsonrpc",
                        "1.0",
                        null,
                        List.of(),
                        "bearer",
                        JSON.createObjectNode().put("token", "one"),
                        List.of(),
                        2000L,
                        true,
                        Visibility.PUBLIC,
                        null,
                        null,
                        1,
                        1,
                        1));
        var loader = new JdbcCompositeSnapshotLoader(
                ds,
                cipher,
                JdbcToolDiscoverySnapshotData.Capabilities.allEnabled(),
                true,
                new JdbcPluginPolicySnapshotLoader.Capabilities(true, true, true),
                new JdbcGovernanceSnapshotLoader.Capabilities(true));
        var before = loader.load();
        assertThat(before.sameData(loader.load())).isTrue();

        var priorRoles = loader.load();
        identities.assignRole(user.id(), "platform_admin", RoleCatalog.Scope.GLOBAL, null);
        assertThat(priorRoles.sameData(loader.load())).isFalse();
        new JdbcApiTokenStore(ds)
                .create(new ApiTokenRecord(
                        "api", user.id(), "token", Set.of("tools.read"), null, false, now, now + 600, null));
        assertDifferentThenRestore(
                ds,
                loader,
                "UPDATE clever_api_token SET permissions_json='[\"tools.execute\"]' WHERE jti='api'",
                "UPDATE clever_api_token SET permissions_json='[\"tools.read\"]' WHERE jti='api'");
        assertDifferentThenRestore(
                ds,
                loader,
                "UPDATE clever_workload SET permissions_json='[\"tools.execute\"]' WHERE id='w'",
                "UPDATE clever_workload SET permissions_json='[\"tools.read\"]' WHERE id='w'");
        assertThat(before.authentication().authenticate(claims, now, false).authenticated())
                .isTrue();
        assertThatThrownBy(() -> before.authentication().authenticate(claims, now + 600, false))
                .isInstanceOf(AuthenticationException.class);
        assertThat(before.authentication().authenticateWorkload(credential.token(), now))
                .isNotNull();
        assertThatThrownBy(() -> before.authentication().authenticateWorkload(credential.token(), now + 300))
                .isInstanceOf(AuthenticationException.class);

        // Returned records must not mutate private snapshot state.
        var stableAfterMutation = loader.load();
        ((tools.jackson.databind.node.ObjectNode)
                        stableAfterMutation.catalog().getTool("t").orElseThrow().inputSchema())
                .put("forged", true);
        ((tools.jackson.databind.node.ObjectNode) stableAfterMutation
                        .catalog()
                        .discovery()
                        .agentById("a")
                        .orElseThrow()
                        .authConfig())
                .put("token", "forged");
        assertThat(stableAfterMutation.sameData(loader.load())).isTrue();

        assertDifferentThenRestore(
                ds,
                loader,
                "UPDATE clever_user SET enabled=FALSE WHERE id='" + user.id() + "'",
                "UPDATE clever_user SET enabled=TRUE WHERE id='" + user.id() + "'");
        assertDifferentThenRestore(
                ds,
                loader,
                "UPDATE clever_session_token SET revoked_at=1 WHERE jti='session'",
                "UPDATE clever_session_token SET revoked_at=0 WHERE jti='session'");
        String oldHash = new JdbcWorkloadCredentialStore(ds)
                .find(credential.credential().id())
                .orElseThrow()
                .secretHash();
        assertDifferentThenRestore(
                ds,
                loader,
                "UPDATE clever_workload_credential SET secret_hash='" + "f".repeat(64) + "' WHERE id='"
                        + credential.credential().id() + "'",
                "UPDATE clever_workload_credential SET secret_hash='" + oldHash + "' WHERE id='"
                        + credential.credential().id() + "'");
        assertDifferentThenRestore(
                ds,
                loader,
                "UPDATE clever_tool SET input_schema='{}' WHERE id='t'",
                "UPDATE clever_tool SET input_schema='{\"type\":\"object\"}' WHERE id='t'");
        String gatewaySecret = cipher.encrypt("{\"client_secret\":\"rotated\"}");
        assertDifferentThenRestore(
                ds,
                loader,
                "UPDATE clever_gateway SET oauth_config_enc='" + gatewaySecret + "' WHERE id='g'",
                "UPDATE clever_gateway SET oauth_config_enc=NULL WHERE id='g'");
        assertDifferentThenRestore(
                ds,
                loader,
                "UPDATE clever_server SET owner_id='changed' WHERE id='s'",
                "UPDATE clever_server SET owner_id=NULL WHERE id='s'");
        String secretTwo = cipher.encrypt("{\"token\":\"two\"}");
        String secretOne = cipher.encrypt("{\"token\":\"one\"}");
        assertDifferentThenRestore(
                ds,
                loader,
                "UPDATE clever_a2a_agent SET auth_config_enc='" + secretTwo + "' WHERE id='a'",
                "UPDATE clever_a2a_agent SET auth_config_enc='" + secretOne + "' WHERE id='a'");
        var unchanged = loader.load();
        new JdbcPluginRuntimeStore(ds).setGloballyEnabled(false, "test");
        assertThat(unchanged.sameData(loader.load())).isFalse();
        var beforeBinding = loader.load();
        new JdbcToolPluginBindingStore(ds)
                .upsert(
                        List.of(new icu.funkye.clever.plugins.ToolPluginBindingStore.Seed(
                                "team", "echo", "plugin", icu.funkye.clever.plugins.PluginMode.ENFORCE, 1, "{}", null)),
                        List.of(),
                        "test");
        assertThat(beforeBinding.sameData(loader.load())).isFalse();
        var pluginChanged = loader.load();
        execute(
                ds,
                "INSERT INTO clever_gateway_header_policy(gateway_id,passthrough_headers,remove_headers,version,updated_at) VALUES ('g','','',1,1)");
        assertThat(pluginChanged.sameData(loader.load())).isFalse();
        assertThat(loader.load().sameData(loader.load())).isTrue(); // policy contents are fenced by the replica cache
    }

    private static void assertDifferentThenRestore(
            JdbcDataSource ds, JdbcCompositeSnapshotLoader loader, String change, String restore) throws Exception {
        var before = loader.load();
        execute(ds, change);
        assertThat(before.sameData(loader.load())).isFalse();
        execute(ds, restore);
        assertThat(before.sameData(loader.load())).isTrue();
    }

    private static void execute(JdbcDataSource ds, String sql) throws Exception {
        try (var c = ds.getConnection();
                var statement = c.createStatement()) {
            statement.execute(sql);
        }
    }
}

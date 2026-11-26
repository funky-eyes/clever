package icu.funkye.clever.management;

import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.grpc.GrpcManagementApi;
import icu.funkye.clever.grpc.GrpcServiceStore;
import icu.funkye.clever.localcatalog.LocalCatalogManagementApi;
import icu.funkye.clever.localcatalog.LocalCatalogStore;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcGrpcServiceStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLocalCatalogStore;
import icu.funkye.clever.persistence.jdbc.JdbcRegistryStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.registry.GatewayRegistryService;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class StructuredMapPatchApiTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String JWT_SECRET = "structured-map-patch-test-jwt-secret-123456";

    @Test
    void gatewayToolAndGrpcPatchesKeepHiddenValuesAndRejectInvalidEntries() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL(
                "jdbc:h2:mem:map_patch_" + UUID.randomUUID().toString().replace("-", "")
                        + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.H2).migrate();

        JdbcIdentityStore identities = new JdbcIdentityStore(dataSource);
        identities.ensureBuiltInRoles();
        UserRecord admin = identities.createUser("map-patch-admin", null, null, "hash", true, List.of());
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        SessionTokenService sessions = new SessionTokenService(new JdbcSessionTokenStore(dataSource));
        AuthService auth = new AuthService(
                CleverConfig.fromSystem(), jwt, new JdbcApiTokenStore(dataSource), identities, sessions);
        long now = Instant.now().getEpochSecond();
        String token = sessions.issue(jwt, admin.id(), null, admin.version(), now, now + 3600)
                .token();

        SecretCipher cipher =
                SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        RegistryStore registry = new JdbcRegistryStore(dataSource, cipher);
        LocalCatalogStore localCatalog = new JdbcLocalCatalogStore(dataSource, cipher);
        GrpcServiceStore grpc = new JdbcGrpcServiceStore(dataSource, cipher);
        Router router = new Router();
        new ManagementApi(registry, new GatewayRegistryService(registry, null, null), auth, identities)
                .register(router);
        new LocalCatalogManagementApi(localCatalog, null, auth, identities, null).register(router);
        new GrpcManagementApi(grpc, auth, identities, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false), null)
                .register(router);

        GatewayResponse gatewayCreated = call(
                router,
                "POST",
                "/gateways",
                token,
                """
                {"name":"patch-gateway","url":"http://127.0.0.1:18081/mcp","gateway_mode":"direct_proxy",
                 "visibility":"private","enabled":false,"add_headers":{"X-Secret":"keep","X-Remove":"remove"}}
                """);
        assertThat(gatewayCreated.status()).isEqualTo(200);
        String gatewayId = JSON.readTree(gatewayCreated.body()).path("id").asText();
        GatewayResponse gatewayUpdated = call(
                router,
                "PUT",
                "/gateways/" + gatewayId,
                token,
                """
                {"version":0,"add_headers_patch":{"x-secret":"updated"},"add_headers_remove":["x-remove"]}
                """);
        assertThat(gatewayUpdated.status()).isEqualTo(200);
        assertThat(registry.getGateway(gatewayId).orElseThrow().addHeaders())
                .containsExactly(Map.entry("x-secret", "updated"));
        GatewayResponse invalidGatewayPatch = call(
                router,
                "PUT",
                "/gateways/" + gatewayId,
                token,
                """
                {"version":1,"add_headers_patch":{"Bad Header":"value"}}
                """);
        assertThat(invalidGatewayPatch.status()).isEqualTo(400);
        assertThat(registry.getGateway(gatewayId).orElseThrow().version()).isEqualTo(1);

        GatewayResponse toolCreated = call(
                router,
                "POST",
                "/tools",
                token,
                """
                {"name":"patch-tool","url":"http://127.0.0.1:18081/tool","request_type":"POST",
                 "visibility":"private","headers":{"X-Secret":"keep","X-Remove":"remove"},
                 "input_schema":{"type":"object"}}
                """);
        assertThat(toolCreated.status()).isEqualTo(201);
        String toolId = JSON.readTree(toolCreated.body()).path("id").asText();
        GatewayResponse toolUpdated = call(
                router,
                "PUT",
                "/tools/" + toolId,
                token,
                """
                {"version":0,"headers_patch":{"x-secret":"updated"},"headers_remove":["x-remove"]}
                """);
        assertThat(toolUpdated.status()).isEqualTo(200);
        JsonNode toolHeaders = localCatalog.getTool(toolId).orElseThrow().headers();
        assertThat(toolHeaders.path("x-secret").asText()).isEqualTo("updated");
        assertThat(toolHeaders.has("X-Secret")).isFalse();
        assertThat(toolHeaders.has("X-Remove")).isFalse();
        assertThat(toolHeaders.size()).isEqualTo(1);
        JsonNode exposedToolHeaders = JSON.readTree(
                        call(router, "GET", "/tools/" + toolId, token, "{}").body())
                .path("headers");
        assertThat(exposedToolHeaders.path("x-secret").asText()).isEqualTo("********");
        GatewayResponse invalidToolPatch = call(
                router,
                "PUT",
                "/tools/" + toolId,
                token,
                """
                {"version":1,"headers_patch":{"Bad Header":"value"}}
                """);
        assertThat(invalidToolPatch.status()).isEqualTo(400);
        assertThat(localCatalog.getTool(toolId).orElseThrow().version()).isEqualTo(1);

        GatewayResponse grpcCreated = call(
                router,
                "POST",
                "/grpc",
                token,
                """
                {"name":"patch-grpc","target":"127.0.0.1:50051","visibility":"private",
                 "grpc_metadata":{"authorization":"secret","x-remove":"remove"}}
                """);
        assertThat(grpcCreated.status()).isEqualTo(201);
        String grpcId = JSON.readTree(grpcCreated.body()).path("id").asText();
        assertThat(new String(grpcCreated.body(), StandardCharsets.UTF_8)).doesNotContain("secret");
        GatewayResponse grpcUpdated = call(
                router,
                "PUT",
                "/grpc/" + grpcId,
                token,
                """
                {"version":0,"grpc_metadata_patch":{"x-new":"value"},"grpc_metadata_remove":["x-remove"]}
                """);
        assertThat(grpcUpdated.status()).isEqualTo(200);
        JsonNode metadata = grpc.get(grpcId).orElseThrow().grpcMetadata();
        assertThat(metadata.path("authorization").asText()).isEqualTo("secret");
        assertThat(metadata.path("x-new").asText()).isEqualTo("value");
        assertThat(metadata.has("x-remove")).isFalse();
        assertThat(new String(grpcUpdated.body(), StandardCharsets.UTF_8)).doesNotContain("secret");
        GatewayResponse invalidGrpcPatch = call(
                router,
                "PUT",
                "/grpc/" + grpcId,
                token,
                """
                {"version":1,"grpc_metadata_patch":{"X-New":"value"}}
                """);
        assertThat(invalidGrpcPatch.status()).isEqualTo(400);
        assertThat(grpc.get(grpcId).orElseThrow().version()).isEqualTo(1);
    }

    private static GatewayResponse call(Router router, String method, String path, String token, String body)
            throws Exception {
        var match = router.lookup(method, path);
        assertThat(match).isNotNull();
        GatewayRequest request = new GatewayRequest(
                method,
                path,
                null,
                Map.of("content-type", List.of("application/json"), "authorization", List.of("Bearer " + token)),
                body.getBytes(StandardCharsets.UTF_8),
                null);
        return match.handler().handle(request.withPathParams(match.pathParams()));
    }
}

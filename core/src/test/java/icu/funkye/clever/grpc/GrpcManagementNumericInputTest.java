package icu.funkye.clever.grpc;

import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcGrpcServiceStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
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

class GrpcManagementNumericInputTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void createAndUpdateValidateNumericInputsBeforeJdbcWrites() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:grpc_numeric_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        JdbcIdentityStore identities = new JdbcIdentityStore(ds);
        identities.ensureBuiltInRoles();
        UserRecord admin = identities.createUser("grpc-admin", null, null, "hash", true, List.of());
        LocalJwtService jwt = new LocalJwtService(Optional.of("grpc-management-numeric-test-secret-123456789"));
        SessionTokenService sessions = new SessionTokenService(new JdbcSessionTokenStore(ds));
        AuthService auth =
                new AuthService(CleverConfig.fromSystem(), jwt, new JdbcApiTokenStore(ds), identities, sessions);
        long now = Instant.now().getEpochSecond();
        String token = sessions.issue(jwt, admin.id(), null, admin.version(), now, now + 3600)
                .token();
        SecretCipher cipher =
                SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        JdbcGrpcServiceStore store = new JdbcGrpcServiceStore(ds, cipher);
        Router router = new Router();
        new GrpcManagementApi(store, auth, identities, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false), null)
                .register(router);

        for (String field : List.of("timeout_ms", "max_message_bytes")) {
            for (String invalid : List.of("1.5", "1.0", "\"10\"", "true", "0", "9223372036854775808")) {
                String json = "{\"name\":\"invalid\",\"target\":\"127.0.0.1:50051\",\"" + field + "\":" + invalid + "}";
                assertThat(call(router, "POST", "/grpc", token, json).status())
                        .as("create %s=%s", field, invalid)
                        .isEqualTo(400);
                assertThat(store.list(true)).isEmpty();
            }
        }
        GatewayResponse nullCreated = call(
                router,
                "POST",
                "/grpc",
                token,
                "{\"name\":\"null-default\",\"target\":\"127.0.0.1:50051\",\"timeout_ms\":null,\"max_message_bytes\":null}");
        assertThat(nullCreated.status()).isEqualTo(201);
        String nullId = JSON.readTree(nullCreated.body()).path("id").asText();
        assertThat(store.get(nullId).orElseThrow().timeoutMs()).isEqualTo(30_000L);
        assertThat(store.get(nullId).orElseThrow().maxMessageBytes()).isEqualTo(4L * 1024 * 1024);
        GatewayResponse created =
                call(router, "POST", "/grpc", token, "{\"name\":\"valid\",\"target\":\"127.0.0.1:50051\"}");
        assertThat(created.status()).isEqualTo(201);
        String id = JSON.readTree(created.body()).path("id").asText();
        GrpcServiceRecord initial = store.get(id).orElseThrow();
        assertThat(initial.timeoutMs()).isEqualTo(30_000L);
        assertThat(initial.maxMessageBytes()).isEqualTo(4L * 1024 * 1024);
        String path = "/grpc/" + id;
        for (String invalid : List.of("null", "\"0\"", "0.0", "0.9", "true", "-1", "9223372036854775808", "{}", "[]")) {
            GatewayResponse response = call(
                    router, "PUT", path, token, "{\"version\":" + invalid + ",\"description\":\"must-not-write\"}");
            assertThat(response.status()).as("update version=%s", invalid).isEqualTo(400);
            assertThat(store.get(id).orElseThrow()).isEqualTo(initial);
        }
        assertThat(call(router, "PUT", path, token, "{\"version\":9223372036854775807}")
                        .status())
                .isEqualTo(409);
        assertThat(store.get(id).orElseThrow()).isEqualTo(initial);
        for (String field : List.of("timeout_ms", "max_message_bytes")) {
            for (String invalid : List.of("null", "1.5", "1.0", "\"10\"", "true", "0", "9223372036854775808")) {
                String json = "{\"version\":0,\"description\":\"must-not-write\",\"" + field + "\":" + invalid + "}";
                GatewayResponse response = call(router, "PUT", path, token, json);
                assertThat(response.status()).as("update %s=%s", field, invalid).isEqualTo(400);
                assertThat(new String(response.body(), StandardCharsets.UTF_8)).doesNotContain("NullPointerException");
                assertThat(store.get(id).orElseThrow()).isEqualTo(initial);
            }
        }
        GatewayResponse preserved = call(router, "PUT", path, token, "{\"version\":0,\"description\":\"updated\"}");
        assertThat(preserved.status()).isEqualTo(200);
        GrpcServiceRecord updated = store.get(id).orElseThrow();
        assertThat(updated.description()).isEqualTo("updated");
        assertThat(updated.version()).isEqualTo(1);
        assertThat(updated.timeoutMs()).isEqualTo(initial.timeoutMs());
        assertThat(updated.maxMessageBytes()).isEqualTo(initial.maxMessageBytes());
        GatewayResponse explicit =
                call(router, "PUT", path, token, "{\"version\":1,\"timeout_ms\":1000,\"max_message_bytes\":2048}");
        assertThat(explicit.status()).isEqualTo(200);
        assertThat(store.get(id).orElseThrow().timeoutMs()).isEqualTo(1000L);
        assertThat(store.get(id).orElseThrow().maxMessageBytes()).isEqualTo(2048L);
        assertThat(call(router, "PUT", path, token, "{\"description\":\"without-version\"}")
                        .status())
                .isEqualTo(200);
        GrpcServiceRecord withoutVersion = store.get(id).orElseThrow();
        assertThat(withoutVersion.description()).isEqualTo("without-version");
        assertThat(withoutVersion.version()).isEqualTo(3);
        assertThat(call(router, "PUT", path, token, "{\"version\":2,\"description\":\"stale\"}")
                        .status())
                .isEqualTo(409);
        assertThat(store.get(id).orElseThrow()).isEqualTo(withoutVersion);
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

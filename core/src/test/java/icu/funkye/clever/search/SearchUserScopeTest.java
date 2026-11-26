package icu.funkye.clever.search;

import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.auth.WorkloadCredentialService;
import icu.funkye.clever.auth.WorkloadKind;
import icu.funkye.clever.auth.WorkloadRecord;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcWorkloadCredentialStore;
import icu.funkye.clever.persistence.jdbc.JdbcWorkloadStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.server.NettyHttp1TestServer;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The global user directory must not be disclosed by a team-scoped credential. */
class SearchUserScopeTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String SECRET = "search-user-scope-test-signing-secret-123456789";

    @Test
    void scopedApiTokensCannotSearchTheGlobalUserDirectory() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL(
                "jdbc:h2:mem:search_scope_" + UUID.randomUUID().toString().replace("-", "")
                        + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.H2).migrate();
        JdbcIdentityStore identities = new JdbcIdentityStore(dataSource);
        identities.ensureBuiltInRoles();
        UserRecord admin = identities.createUser("search-admin", null, null, "hash", true, List.of());
        identities.createUser("private-user", "private@example.test", null, "hash", false, List.of());
        JdbcApiTokenStore tokens = new JdbcApiTokenStore(dataSource);
        LocalJwtService jwt = new LocalJwtService(Optional.of(SECRET));
        SessionTokenService sessions = new SessionTokenService(new JdbcSessionTokenStore(dataSource));
        JdbcWorkloadStore workloads = new JdbcWorkloadStore(dataSource);
        WorkloadCredentialService workloadCredentials =
                new WorkloadCredentialService(workloads, new JdbcWorkloadCredentialStore(dataSource));
        AuthService auth =
                new AuthService(CleverConfig.fromSystem(), jwt, tokens, identities, sessions, workloadCredentials);
        Router router = new Router();
        new SearchApi(auth, null, identities, null, null).register(router);

        long now = Instant.now().getEpochSecond();
        String session = sessions.issue(jwt, admin.id(), null, admin.version(), now, now + 3600)
                .token();
        GatewayResponse allowed = search(router, session, "entity_types=users");
        assertThat(allowed.status()).isEqualTo(200);
        assertThat(JSON.readTree(allowed.body()).path("count").asInt()).isEqualTo(2);

        for (Set<String> teams : List.of(Set.<String>of(), Set.of("team-a"))) {
            for (Set<String> permissions : List.of(Set.of("users.read"), Set.of("*"))) {
                ApiTokenRecord record = new ApiTokenRecord(
                        UUID.randomUUID().toString(),
                        admin.id(),
                        "search-token-" + UUID.randomUUID(),
                        permissions,
                        teams,
                        true,
                        now,
                        now + 3600,
                        null);
                tokens.create(record);
                String token = jwt.issueApiToken(record);
                assertThat(search(router, token, "entity_types=users").status()).isEqualTo(403);
                GatewayResponse mixed = search(router, token, "entity_types=users,teams");
                assertThat(mixed.status()).isEqualTo(200);
                JsonNode body = JSON.readTree(mixed.body());
                assertThat(body.path("results").has("users")).isFalse();
                assertThat(body.toString()).doesNotContain("private-user", "private@example.test");
            }
        }

        ApiTokenRecord unrestricted = new ApiTokenRecord(
                UUID.randomUUID().toString(),
                admin.id(),
                "unrestricted-admin",
                Set.of("users.read"),
                null,
                true,
                now,
                now + 3600,
                null);
        tokens.create(unrestricted);
        assertThat(search(router, jwt.issueApiToken(unrestricted), "entity_types=users")
                        .status())
                .isEqualTo(200);

        for (Set<String> teams : List.of(Set.<String>of(), Set.of("team-a"))) {
            for (Set<String> permissions : List.of(Set.of("users.read"), Set.of("*"))) {
                String id = UUID.randomUUID().toString();
                workloads.create(new WorkloadRecord(
                        id, WorkloadKind.AGENT, "agent-" + id, permissions, teams, true, admin.id(), now, now, 0));
                String workload = workloadCredentials
                        .issue(id, "search", Duration.ofHours(1), now)
                        .token();
                assertThat(search(router, workload, "entity_types=users").status())
                        .isEqualTo(403);
                GatewayRequest delegated = new GatewayRequest(
                        "GET",
                        "/v1/search",
                        "entity_types=users,teams",
                        Map.of(
                                "authorization",
                                List.of("Bearer " + session),
                                "clever-workload-authorization",
                                List.of("Bearer " + workload)),
                        new byte[0],
                        null);
                GatewayResponse response =
                        router.lookup("GET", "/v1/search").handler().handle(delegated);
                assertThat(response.status()).isEqualTo(200);
                assertThat(JSON.readTree(response.body()).path("results").has("users"))
                        .isFalse();
                assertThat(new String(response.body(), java.nio.charset.StandardCharsets.UTF_8))
                        .doesNotContain("private-user", "private@example.test");
            }
        }

        ApiTokenRecord scoped = new ApiTokenRecord(
                UUID.randomUUID().toString(),
                admin.id(),
                "http-scoped",
                Set.of("users.read"),
                Set.of("team-a"),
                true,
                now,
                now + 3600,
                null);
        tokens.create(scoped);
        try (NettyHttp1TestServer server = new NettyHttp1TestServer(router)) {
            String scopedToken = jwt.issueApiToken(scoped);
            assertThat(server.get("/v1/search?entity_types=users", scopedToken).statusCode())
                    .isEqualTo(403);
            var mixed = server.get("/v1/search?entity_types=users,teams", scopedToken);
            assertThat(mixed.statusCode()).isEqualTo(200);
            assertThat(mixed.body()).doesNotContain("private-user", "private@example.test");
            var adminHttp = server.get("/v1/search?entity_types=users", session);
            assertThat(adminHttp.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(adminHttp.body()).path("count").asInt()).isEqualTo(2);
            String id = UUID.randomUUID().toString();
            workloads.create(new WorkloadRecord(
                    id,
                    WorkloadKind.AGENT,
                    "http-agent",
                    Set.of("users.read"),
                    Set.of("team-a"),
                    true,
                    admin.id(),
                    now,
                    now,
                    0));
            String workload = workloadCredentials
                    .issue(id, "http", Duration.ofHours(1), now)
                    .token();
            assertThat(server.get("/v1/search?entity_types=users", workload).statusCode())
                    .isEqualTo(403);
            assertThat(server.get(
                                    "/v1/search?entity_types=users",
                                    session,
                                    Map.of("clever-workload-authorization", List.of("Bearer " + workload)))
                            .statusCode())
                    .isEqualTo(403);
        }
    }

    private static GatewayResponse search(Router router, String token, String query) throws Exception {
        GatewayRequest request = new GatewayRequest(
                "GET", "/v1/search", query, Map.of("authorization", List.of("Bearer " + token)), new byte[0], null);
        return router.lookup("GET", "/v1/search").handler().handle(request);
    }
}

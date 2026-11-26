package icu.funkye.clever.plugins;

import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.TeamRecord;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.auth.WorkloadCredentialService;
import icu.funkye.clever.auth.WorkloadKind;
import icu.funkye.clever.auth.WorkloadRecord;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcA2AAgentPluginBindingStore;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcToolPluginBindingStore;
import icu.funkye.clever.persistence.jdbc.JdbcWorkloadCredentialStore;
import icu.funkye.clever.persistence.jdbc.JdbcWorkloadStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RouteMatch;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.server.NettyHttp1TestServer;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Global plugin-binding config is not a team-scoped read resource. */
class ToolPluginBindingGlobalReadScopeTest {
    private static final String SECRET = "plugin-global-read-scope-test-signing-secret-1234567";
    private static final String PATH = "/v1/tools/plugin_bindings";
    private static final String A2A_PATH = "/v1/a2a-agents/plugin-bindings";

    @Test
    void onlyGlobalReadersCanListCrossTeamToolAndA2ABindingConfiguration() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:plugin_read_scope_" + UUID.randomUUID().toString().replace("-", "")
                        + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        JdbcIdentityStore identities = new JdbcIdentityStore(ds);
        identities.ensureBuiltInRoles();
        UserRecord admin = identities.createUser("plugin-read-admin", null, null, "hash", true, List.of());
        // A platform_viewer has global tools.read but no admin bypass or team memberships.
        UserRecord platformViewer = identities.createUser("plugin-read-viewer", null, null, "hash", false, List.of());
        TeamRecord own = identities.createTeam("plugin-own-team", null, null, List.of());
        TeamRecord other = identities.createTeam("plugin-other-team", null, null, List.of());

        ToolPluginBindingStore bindings = new JdbcToolPluginBindingStore(ds);
        ObjectMapper json = JsonMapper.builderWithJackson2Defaults().build();
        bindings.upsert(
                List.of(
                        new ToolPluginBindingStore.Seed(
                                own.id(),
                                "tool-own",
                                "security-plugin",
                                PluginMode.ENFORCE,
                                10,
                                json.createObjectNode()
                                        .put("marker", "OWN_TEAM_POLICY")
                                        .toString(),
                                null),
                        new ToolPluginBindingStore.Seed(
                                other.id(),
                                "tool-other",
                                "security-plugin",
                                PluginMode.ENFORCE,
                                10,
                                json.createObjectNode()
                                        .put("marker", "FOREIGN_TEAM_POLICY_PRIVATE")
                                        .toString(),
                                null)),
                List.of(),
                admin.id());
        A2AAgentPluginBindingStore agentBindings = new JdbcA2AAgentPluginBindingStore(ds);
        agentBindings.upsert(
                new A2AAgentPluginBindingStore.Seed(
                        own.id(),
                        "agent-own",
                        "security-plugin",
                        PluginMode.ENFORCE,
                        10,
                        json.createObjectNode()
                                .put("marker", "OWN_AGENT_POLICY")
                                .toString(),
                        "fail",
                        "own-ref"),
                admin.id());
        agentBindings.upsert(
                new A2AAgentPluginBindingStore.Seed(
                        other.id(),
                        "agent-other",
                        "security-plugin",
                        PluginMode.ENFORCE,
                        10,
                        json.createObjectNode()
                                .put("marker", "FOREIGN_AGENT_POLICY_PRIVATE")
                                .toString(),
                        "fail",
                        "foreign-policy"),
                admin.id());

        JdbcApiTokenStore tokens = new JdbcApiTokenStore(ds);
        LocalJwtService jwt = new LocalJwtService(Optional.of(SECRET));
        SessionTokenService sessions = new SessionTokenService(new JdbcSessionTokenStore(ds));
        JdbcWorkloadStore workloads = new JdbcWorkloadStore(ds);
        WorkloadCredentialService credentials =
                new WorkloadCredentialService(workloads, new JdbcWorkloadCredentialStore(ds));
        AuthService auth = new AuthService(CleverConfig.fromSystem(), jwt, tokens, identities, sessions, credentials);
        Router router = new Router();
        PluginRegistry plugins = new PluginRegistry(true, List.of());
        new ToolPluginBindingApi(auth, identities, plugins, bindings, null).register(router);
        new A2AAgentPluginBindingApi(auth, identities, plugins, agentBindings, null).register(router);

        long now = Instant.now().getEpochSecond();
        String session = sessions.issue(jwt, admin.id(), null, admin.version(), now, now + 3600)
                .token();
        String viewerSession = sessions.issue(jwt, platformViewer.id(), null, platformViewer.version(), now, now + 3600)
                .token();
        ApiTokenRecord scoped = new ApiTokenRecord(
                UUID.randomUUID().toString(),
                admin.id(),
                "team-scoped",
                Set.of("tools.read"),
                Set.of(own.id()),
                true,
                now,
                now + 3600,
                null);
        tokens.create(scoped);
        String scopedToken = jwt.issueApiToken(scoped);
        ApiTokenRecord global = new ApiTokenRecord(
                UUID.randomUUID().toString(),
                admin.id(),
                "global-reader",
                Set.of("tools.read"),
                null,
                true,
                now,
                now + 3600,
                null);
        tokens.create(global);
        String globalToken = jwt.issueApiToken(global);

        String workloadId = UUID.randomUUID().toString();
        workloads.create(new WorkloadRecord(
                workloadId,
                WorkloadKind.AGENT,
                "scoped-reader",
                Set.of("tools.read"),
                Set.of(own.id()),
                true,
                admin.id(),
                now,
                now,
                0));
        String workloadToken = credentials
                .issue(workloadId, "binding-read", Duration.ofHours(1), now)
                .token();

        // Both independently scoped credentials and a delegated admin session must fail closed.
        for (String token : List.of(scopedToken, workloadToken)) {
            assertDenied(router, PATH, null, authHeaders(token));
            assertDenied(router, PATH, "binding_reference_id=foreign-policy", authHeaders(token));
            assertDenied(router, A2A_PATH, null, authHeaders(token));
            assertDenied(router, A2A_PATH, "binding_reference_id=foreign-policy", authHeaders(token));
            // Even if the filter matches only authorized rows, the unscoped API still requires global authority.
            assertDenied(router, A2A_PATH, "binding_reference_id=own-ref", authHeaders(token));
        }
        Map<String, List<String>> delegated = Map.of(
                "authorization", List.of("Bearer " + session),
                "clever-workload-authorization", List.of("Bearer " + workloadToken));
        assertDenied(router, PATH, null, delegated);
        assertDenied(router, A2A_PATH, null, delegated);

        // The per-team read API remains useful for a reader granted that exact team.
        GatewayResponse ownResponse = call(router, PATH + "/" + own.id(), null, authHeaders(scopedToken));
        assertThat(ownResponse.status()).isEqualTo(200);
        assertThat(new String(ownResponse.body(), StandardCharsets.UTF_8))
                .contains("OWN_TEAM_POLICY")
                .doesNotContain("FOREIGN_TEAM_POLICY_PRIVATE");
        assertDenied(router, PATH + "/" + other.id(), null, authHeaders(scopedToken));
        GatewayResponse ownAgent = call(router, A2A_PATH + "/" + own.id(), null, authHeaders(scopedToken));
        assertThat(ownAgent.status()).isEqualTo(200);
        assertThat(new String(ownAgent.body(), StandardCharsets.UTF_8))
                .contains("OWN_AGENT_POLICY")
                .doesNotContain("FOREIGN_AGENT_POLICY_PRIVATE");
        assertDenied(router, A2A_PATH + "/" + other.id(), null, authHeaders(scopedToken));

        // Global read is an explicit authority: existing interactive admin and unrestricted
        // appropriately permitted API tokens can still list all teams.
        for (String token : List.of(session, viewerSession, globalToken)) {
            GatewayResponse allowed = call(router, PATH, null, authHeaders(token));
            assertThat(allowed.status()).isEqualTo(200);
            assertThat(new String(allowed.body(), StandardCharsets.UTF_8))
                    .contains("OWN_TEAM_POLICY", "FOREIGN_TEAM_POLICY_PRIVATE");
            GatewayResponse allAgent = call(router, A2A_PATH, null, authHeaders(token));
            assertThat(allAgent.status()).isEqualTo(200);
            assertThat(new String(allAgent.body(), StandardCharsets.UTF_8))
                    .contains("OWN_AGENT_POLICY", "FOREIGN_AGENT_POLICY_PRIVATE");
        }

        // Exercise the real HTTP boundary, not just a direct handler invocation.
        try (NettyHttp1TestServer server = new NettyHttp1TestServer(router)) {
            assertThat(server.get(PATH, scopedToken).statusCode()).isEqualTo(403);
            assertThat(server.get(PATH, workloadToken).statusCode()).isEqualTo(403);
            assertThat(server.get(PATH, session).statusCode()).isEqualTo(200);
            assertThat(server.get(PATH, globalToken).statusCode()).isEqualTo(200);
            assertThat(server.get(A2A_PATH, scopedToken).statusCode()).isEqualTo(403);
            assertThat(server.get(A2A_PATH, workloadToken).statusCode()).isEqualTo(403);
            assertThat(server.get(A2A_PATH, session).statusCode()).isEqualTo(200);
            assertThat(server.get(A2A_PATH, viewerSession).statusCode()).isEqualTo(200);
            assertThat(server.get(A2A_PATH, globalToken).statusCode()).isEqualTo(200);
        }
    }

    private static void assertDenied(Router router, String path, String query, Map<String, List<String>> headers)
            throws Exception {
        GatewayResponse denied = call(router, path, query, headers);
        assertThat(denied.status()).isEqualTo(403);
        assertThat(new String(denied.body(), StandardCharsets.UTF_8))
                .doesNotContain("FOREIGN_TEAM_POLICY_PRIVATE", "FOREIGN_AGENT_POLICY_PRIVATE");
    }

    private static Map<String, List<String>> authHeaders(String token) {
        return Map.of("authorization", List.of("Bearer " + token));
    }

    private static GatewayResponse call(Router router, String path, String query, Map<String, List<String>> headers)
            throws Exception {
        RouteMatch match = router.lookup("GET", path);
        assertThat(match).isNotNull();
        GatewayRequest request = new GatewayRequest("GET", path, query, headers, new byte[0], null);
        return match.handler().handle(request.withPathParams(match.pathParams()));
    }
}

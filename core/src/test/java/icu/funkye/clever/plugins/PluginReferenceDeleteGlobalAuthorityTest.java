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
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Unscoped reference deletes must not authorize from a stale per-team row snapshot. */
class PluginReferenceDeleteGlobalAuthorityTest {
    private static final String REFERENCE = "release-reference";
    private static final String TOOL_PATH = "/v1/tools/plugin_bindings";
    private static final String AGENT_PATH = "/v1/a2a-agents/plugin-bindings";

    @Test
    void scopedCredentialCannotDeleteByReferenceEvenWhenRowsInitiallyBelongToOneTeam() throws Exception {
        JdbcDataSource database = new JdbcDataSource();
        database.setURL(
                "jdbc:h2:mem:reference_delete_" + UUID.randomUUID().toString().replace("-", "")
                        + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(database, StandardDatabaseDialect.H2).migrate();
        JdbcIdentityStore identities = new JdbcIdentityStore(database);
        identities.ensureBuiltInRoles();
        UserRecord admin = identities.createUser("reference-delete-admin", null, null, "hash", true, List.of());
        TeamRecord own = identities.createTeam("reference-delete-own", null, null, List.of());
        TeamRecord foreign = identities.createTeam("reference-delete-other", null, null, List.of());
        JdbcToolPluginBindingStore toolBindings = new JdbcToolPluginBindingStore(database);
        JdbcA2AAgentPluginBindingStore agentBindings = new JdbcA2AAgentPluginBindingStore(database);
        toolBindings.upsert(
                List.of(new ToolPluginBindingStore.Seed(
                        own.id(), "tool-one", "plugin-one", PluginMode.ENFORCE, 10, "{}", REFERENCE)),
                List.of(),
                admin.id());
        agentBindings.upsert(
                new A2AAgentPluginBindingStore.Seed(
                        own.id(), "agent-one", "plugin-one", PluginMode.ENFORCE, 10, "{}", "fail", REFERENCE),
                admin.id());

        JdbcApiTokenStore tokens = new JdbcApiTokenStore(database);
        LocalJwtService jwt =
                new LocalJwtService(Optional.of("reference-delete-authority-test-signing-secret-123456789"));
        SessionTokenService sessions = new SessionTokenService(new JdbcSessionTokenStore(database));
        JdbcWorkloadStore workloads = new JdbcWorkloadStore(database);
        WorkloadCredentialService credentials =
                new WorkloadCredentialService(workloads, new JdbcWorkloadCredentialStore(database));
        AuthService auth = new AuthService(CleverConfig.fromSystem(), jwt, tokens, identities, sessions, credentials);
        Router router = new Router();
        PluginRegistry plugins = new PluginRegistry(true, List.of());
        new ToolPluginBindingApi(auth, identities, plugins, toolBindings, null).register(router);
        new A2AAgentPluginBindingApi(auth, identities, plugins, agentBindings, null).register(router);

        long now = Instant.now().getEpochSecond();
        ApiTokenRecord limited = new ApiTokenRecord(
                UUID.randomUUID().toString(),
                admin.id(),
                "team-plugin-manager",
                Set.of("tools.manage_plugins"),
                Set.of(own.id()),
                true,
                now,
                now + 3600,
                null);
        tokens.create(limited);
        String teamToken = jwt.issueApiToken(limited);
        ApiTokenRecord global = new ApiTokenRecord(
                UUID.randomUUID().toString(),
                admin.id(),
                "global-plugin-manager",
                Set.of("tools.manage_plugins"),
                null,
                true,
                now,
                now + 3600,
                null);
        tokens.create(global);
        String globalToken = jwt.issueApiToken(global);
        String adminSession = sessions.issue(jwt, admin.id(), null, admin.version(), now, now + 3600)
                .token();
        String workloadId = UUID.randomUUID().toString();
        workloads.create(new WorkloadRecord(
                workloadId,
                WorkloadKind.AGENT,
                "team-plugin-cleaner",
                Set.of("tools.manage_plugins"),
                Set.of(own.id()),
                true,
                admin.id(),
                now,
                now,
                0));
        String workloadToken = credentials
                .issue(workloadId, "team-reference-delete", Duration.ofHours(1), now)
                .token();
        Map<String, List<String>> delegated = Map.of(
                "authorization", List.of("Bearer " + adminSession),
                "clever-workload-authorization", List.of("Bearer " + workloadToken));

        // With a single team's rows, the old check-then-delete path returned 200.
        // That allowed a concurrent cross-team upsert to enter between the check
        // and the unscoped deletion transaction. Deny before touching either store.
        for (String scoped : List.of(teamToken, workloadToken)) {
            assertThat(delete(router, TOOL_PATH, scoped).status()).isEqualTo(403);
            assertThat(delete(router, AGENT_PATH, scoped).status()).isEqualTo(403);
        }
        assertThat(delete(router, TOOL_PATH, delegated).status()).isEqualTo(403);
        assertThat(delete(router, AGENT_PATH, delegated).status()).isEqualTo(403);
        assertThat(toolBindings.list(null, REFERENCE)).hasSize(1);
        assertThat(agentBindings.list(null, REFERENCE)).hasSize(1);

        // Normal exact-binding deletes must continue to work for the owning team.
        String ownToolId = toolBindings.list(own.id(), REFERENCE).getFirst().id();
        String ownAgentId = agentBindings.list(own.id(), REFERENCE).getFirst().id();
        assertThat(deleteSingle(router, TOOL_PATH + "/" + ownToolId, teamToken).status())
                .isEqualTo(200);
        assertThat(deleteSingle(router, AGENT_PATH + "/" + ownAgentId, teamToken)
                        .status())
                .isEqualTo(200);
        toolBindings.upsert(
                List.of(new ToolPluginBindingStore.Seed(
                        own.id(), "tool-one", "plugin-one", PluginMode.ENFORCE, 10, "{}", REFERENCE)),
                List.of(),
                admin.id());
        agentBindings.upsert(
                new A2AAgentPluginBindingStore.Seed(
                        own.id(), "agent-one", "plugin-one", PluginMode.ENFORCE, 10, "{}", "fail", REFERENCE),
                admin.id());

        // A genuinely global manager may delete references spanning teams.
        toolBindings.upsert(
                List.of(new ToolPluginBindingStore.Seed(
                        foreign.id(), "tool-two", "plugin-one", PluginMode.ENFORCE, 10, "{}", REFERENCE)),
                List.of(),
                admin.id());
        agentBindings.upsert(
                new A2AAgentPluginBindingStore.Seed(
                        foreign.id(), "agent-two", "plugin-one", PluginMode.ENFORCE, 10, "{}", "fail", REFERENCE),
                admin.id());
        assertThat(delete(router, TOOL_PATH, teamToken).status()).isEqualTo(403);
        assertThat(delete(router, AGENT_PATH, teamToken).status()).isEqualTo(403);
        assertThat(toolBindings.list(null, REFERENCE)).hasSize(2);
        assertThat(agentBindings.list(null, REFERENCE)).hasSize(2);
        assertThat(delete(router, TOOL_PATH, globalToken).status()).isEqualTo(200);
        assertThat(delete(router, AGENT_PATH, globalToken).status()).isEqualTo(200);
        assertThat(toolBindings.list(null, REFERENCE)).isEmpty();
        assertThat(agentBindings.list(null, REFERENCE)).isEmpty();
    }

    private static GatewayResponse deleteSingle(Router router, String path, String token) throws Exception {
        RouteMatch route = router.lookup("DELETE", path);
        assertThat(route).isNotNull();
        GatewayRequest request = new GatewayRequest(
                "DELETE", path, null, Map.of("authorization", List.of("Bearer " + token)), new byte[0], null);
        return route.handler().handle(request.withPathParams(route.pathParams()));
    }

    private static GatewayResponse delete(Router router, String path, String token) throws Exception {
        return delete(router, path, Map.of("authorization", List.of("Bearer " + token)));
    }

    private static GatewayResponse delete(Router router, String path, Map<String, List<String>> headers)
            throws Exception {
        RouteMatch route = router.lookup("DELETE", path);
        assertThat(route).isNotNull();
        GatewayRequest request =
                new GatewayRequest("DELETE", path, "binding_reference_id=" + REFERENCE, headers, new byte[0], null);
        return route.handler().handle(request.withPathParams(route.pathParams()));
    }
}

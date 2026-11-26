package icu.funkye.clever.servers;

import icu.funkye.clever.auth.*;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.jdbc.*;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.Router;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

class ServerAssociationCredentialFenceTest {
    @org.junit.jupiter.api.AfterEach
    void closeFixtures() {
        JdbcServerAssociationDeltaTest.Fixture.closeAll();
    }

    @Test
    void apiTokenAndWorkloadCredentialsCannotUseAssociationRoute() throws Exception {
        var f = new JdbcServerAssociationDeltaTest.Fixture();
        long now = Instant.now().getEpochSecond();
        var jwt = new LocalJwtService(Optional.of("server-delta-test-signing-secret-123456789"));
        var tokens = new JdbcApiTokenStore(f.ds);
        var apiRecord = new ApiTokenRecord(
                UUID.randomUUID().toString(),
                f.admin.id(),
                "admin-api",
                Set.of("*"),
                null,
                true,
                now,
                now + 3600,
                null);
        tokens.create(apiRecord);
        String apiToken = jwt.issueApiToken(apiRecord);
        var workloads = new JdbcWorkloadStore(f.ds);
        workloads.create(new WorkloadRecord(
                "workload", WorkloadKind.AGENT, "workload", Set.of("*"), null, null, true, f.admin.id(), now, now, 0));
        var workloadCredentials = new WorkloadCredentialService(workloads, new JdbcWorkloadCredentialStore(f.ds));
        String workloadToken = workloadCredentials
                .issue("workload", "agent", Duration.ofHours(1), now)
                .token();
        var auth =
                new AuthService(CleverConfig.fromSystem(), jwt, tokens, f.identities, f.sessions, workloadCredentials);
        var router = new Router();
        new ServerManagementApi(
                        f.servers,
                        new ServerRegistryService(f.servers, new JdbcRegistryStore(f.ds, f.cipher), null, f.agents),
                        auth,
                        f.identities)
                .register(router);
        assertThat(call(router, f.path, Map.of("authorization", List.of("Bearer " + apiToken))))
                .isEqualTo(403);
        assertThat(call(router, f.path, Map.of("authorization", List.of("Bearer " + workloadToken))))
                .isEqualTo(403);
        assertThat(call(
                        router,
                        f.path,
                        Map.of(
                                "authorization",
                                List.of("Bearer " + f.token),
                                AuthService.WORKLOAD_AUTHORIZATION_HEADER,
                                List.of("Bearer " + workloadToken))))
                .isEqualTo(403);
        assertThat(f.servers.get("server").orElseThrow().a2aAgentIds()).containsExactly("hidden");
        assertThat(f.servers.get("server").orElseThrow().version()).isZero();
        assertThat(f.outboxCount()).isZero();
    }

    @Test
    void bootstrapAndOidcPrincipalsAreRejectedAtSessionFence() throws Exception {
        var f = new JdbcServerAssociationDeltaTest.Fixture();
        var request = new GatewayRequest(
                "POST", f.path, null, Map.of("authorization", List.of("Bearer " + f.token)), new byte[0], null);
        assertThatThrownBy(() -> f.auth.requireLocalAdminSession(request.withPrincipal(Principal.bootstrap())))
                .isInstanceOf(AuthenticationException.class);
        var user = UserIdentity.from(f.admin);
        var oidc = new Principal(f.admin.id(), CredentialType.OIDC, Set.of("*"), Map.of(), null, true, user);
        assertThatThrownBy(() -> f.auth.requireLocalAdminSession(request.withPrincipal(oidc)))
                .isInstanceOf(AuthenticationException.class);
    }

    @Test
    void unsupportedStoresFailClosedWithoutAssociationOrOutbox() throws Exception {
        var f = new JdbcServerAssociationDeltaTest.Fixture();
        ServerRecord expected = f.servers.get("server").orElseThrow();
        ServerStore unsupported = new ServerStore() {
            public List<ServerRecord> list() {
                return List.of();
            }

            public Optional<ServerRecord> get(String id) {
                return Optional.empty();
            }

            public ServerRecord create(ServerRecord server) {
                throw new AssertionError("unexpected write");
            }

            public ServerRecord update(ServerRecord server) {
                throw new AssertionError("unexpected write");
            }

            public boolean delete(String id) {
                throw new AssertionError("unexpected write");
            }
        };
        assertThatThrownBy(() -> unsupported.changeAssociation(expected, f.target, true, f.session))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> new JdbcServerStore(f.ds).changeAssociation(expected, f.target, true, f.session))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(f.servers.get("server").orElseThrow().a2aAgentIds()).containsExactly("hidden");
        assertThat(f.outboxCount()).isZero();
    }

    private static int call(Router router, String path, Map<String, List<String>> headers) throws Exception {
        var match = router.lookup("POST", path);
        byte[] body = "{\"type\":\"a2a\",\"operation\":\"add\",\"id\":\"visible\",\"version\":0}"
                .getBytes(StandardCharsets.UTF_8);
        return match.handler()
                .handle(new GatewayRequest("POST", path, null, headers, body, null).withPathParams(match.pathParams()))
                .status();
    }
}

package icu.funkye.clever.servers;

import icu.funkye.clever.a2a.A2AAgentStore;
import icu.funkye.clever.auth.*;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.jdbc.*;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.Router;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class ServerAssociationAuthorityDomainTest {
    @org.junit.jupiter.api.AfterEach
    void closeFixtures() {
        JdbcServerAssociationDeltaTest.Fixture.closeAll();
    }

    @Test
    void exactSharedJdbcDomainWorksAndSeparateAuthorityFailsClosed() throws Exception {
        var authority = new JdbcServerAssociationDeltaTest.Fixture();
        var other = new JdbcServerAssociationDeltaTest.Fixture();
        assertThat(call(router(authority, authority.auth, authority.servers, authority.agents), authority.token))
                .isEqualTo(200);
        assertThat(call(router(other, authority.auth, other.servers, other.agents), authority.token))
                .isEqualTo(503);
        assertThat(other.servers.get("server").orElseThrow().a2aAgentIds()).containsExactly("hidden");
        assertThat(other.outboxCount()).isZero();
    }

    @Test
    void wrappersForIdentitySessionOrTargetAndFalseStoreFailClosed() throws Exception {
        var f = new JdbcServerAssociationDeltaTest.Fixture();
        var jwt = new LocalJwtService(Optional.of("server-delta-test-signing-secret-123456789"));
        var tokens = new JdbcApiTokenStore(f.ds);
        var sameDatabaseDifferentObject = new JdbcDataSource();
        sameDatabaseDifferentObject.setURL(f.ds.getURL());
        var differentSession = new SessionTokenService(new JdbcSessionTokenStore(sameDatabaseDifferentObject));
        var authWithOtherSession =
                new AuthService(CleverConfig.fromSystem(), jwt, tokens, f.identities, differentSession);
        assertThat(call(router(f, authWithOtherSession, f.servers, f.agents), f.token))
                .isEqualTo(503);

        IdentityStore identityProxy = (IdentityStore) Proxy.newProxyInstance(
                IdentityStore.class.getClassLoader(), new Class<?>[] {IdentityStore.class}, (p, method, args) -> {
                    try {
                        return method.invoke(f.identities, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        var authWithProxy = new AuthService(CleverConfig.fromSystem(), jwt, tokens, identityProxy, f.sessions);
        assertThat(call(router(f, authWithProxy, f.servers, f.agents), f.token)).isEqualTo(503);

        var otherAgents = new JdbcA2AAgentStore(sameDatabaseDifferentObject, f.cipher);
        assertThat(call(router(f, f.auth, f.servers, otherAgents), f.token)).isEqualTo(503);
        // Even identical raw DataSource objects are untrusted unless minted by the standard backend.
        var rawServer = new JdbcServerStore(f.ds, f.cipher);
        var rawIdentity = new JdbcIdentityStore(f.ds);
        var rawSessions = new SessionTokenService(new JdbcSessionTokenStore(f.ds));
        var rawAuth = new AuthService(CleverConfig.fromSystem(), jwt, tokens, rawIdentity, rawSessions);
        assertThat(call(router(f, rawAuth, rawServer, new JdbcA2AAgentStore(f.ds, f.cipher)), f.token))
                .isEqualTo(503);
        DataSource customProxy = (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (p, method, args) -> {
                    try {
                        return method.invoke(f.ds, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        var proxyServer = new JdbcServerStore(customProxy, f.cipher);
        var proxyIdentity = new JdbcIdentityStore(customProxy);
        var proxySessions = new SessionTokenService(new JdbcSessionTokenStore(customProxy));
        var proxyAuth = new AuthService(
                CleverConfig.fromSystem(), jwt, new JdbcApiTokenStore(customProxy), proxyIdentity, proxySessions);
        assertThat(call(router(f, proxyAuth, proxyServer, new JdbcA2AAgentStore(customProxy, f.cipher)), f.token))
                .isEqualTo(503);
        A2AAgentStore agentProxy = (A2AAgentStore) Proxy.newProxyInstance(
                A2AAgentStore.class.getClassLoader(), new Class<?>[] {A2AAgentStore.class}, (p, method, args) -> null);
        assertThat(call(router(f, f.auth, f.servers, agentProxy), f.token)).isEqualTo(503);

        ServerStore serverProxy = (ServerStore) Proxy.newProxyInstance(
                ServerStore.class.getClassLoader(), new Class<?>[] {ServerStore.class}, (p, method, args) -> {
                    try {
                        return method.invoke(f.servers, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        assertThat(call(router(f, f.auth, serverProxy, f.agents), f.token)).isEqualTo(503);
        assertThat(f.servers.get("server").orElseThrow().a2aAgentIds()).containsExactly("hidden");
        assertThat(f.servers.get("server").orElseThrow().version()).isZero();
        assertThat(f.outboxCount()).isZero();
    }

    private static Router router(
            JdbcServerAssociationDeltaTest.Fixture f, AuthService auth, ServerStore store, A2AAgentStore agents) {
        Router router = new Router();
        var registry = new ServerRegistryService(store, new JdbcRegistryStore(f.ds, f.cipher), null, agents);
        new ServerManagementApi(store, registry, auth, f.identities).register(router);
        return router;
    }

    private static int call(Router router, String token) throws Exception {
        String path = "/servers/server/associations";
        var match = router.lookup("POST", path);
        byte[] body = "{\"type\":\"a2a\",\"operation\":\"add\",\"id\":\"visible\",\"version\":0}"
                .getBytes(StandardCharsets.UTF_8);
        return match.handler()
                .handle(new GatewayRequest(
                                "POST", path, null, Map.of("authorization", List.of("Bearer " + token)), body, null)
                        .withPathParams(match.pathParams()))
                .status();
    }
}

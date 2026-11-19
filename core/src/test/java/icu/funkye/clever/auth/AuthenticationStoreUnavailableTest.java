package icu.funkye.clever.auth;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.management.ApiSecurity;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class AuthenticationStoreUnavailableTest {
    @Test
    void unavailableStoreIs503WithoutWriteAndInvalidCredentialsRemain401() throws Exception {
        JdbcDataSource database = new JdbcDataSource();
        database.setURL(
                "jdbc:h2:mem:auth_outage_" + UUID.randomUUID().toString().replace("-", "")
                        + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        AtomicBoolean unavailable = new AtomicBoolean();
        DataSource ds = (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getConnection") && unavailable.get()) {
                        throw new SQLException("sensitive database host and password");
                    }
                    try {
                        return method.invoke(database, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        JdbcIdentityStore identities = new JdbcIdentityStore(ds);
        identities.ensureBuiltInRoles();
        UserRecord user = identities.createUser("outage-user", null, null, "unused", true, List.of());
        JdbcApiTokenStore tokens = new JdbcApiTokenStore(ds);
        LocalJwtService jwt = new LocalJwtService(Optional.of("outage-test-jwt-secret-01234567890123456789"));
        SessionTokenService sessions = new SessionTokenService(new JdbcSessionTokenStore(ds));
        AuthService auth = new AuthService(CleverConfig.fromSystem(), jwt, tokens, identities, sessions);
        long now = Instant.now().getEpochSecond();
        String session = sessions.issue(jwt, user.id(), null, user.version(), now, now + 3600)
                .token();
        ApiTokenRecord apiRecord = new ApiTokenRecord(
                UUID.randomUUID().toString(), user.id(), "test", Set.of("*"), null, true, now, now + 3600, null);
        tokens.create(apiRecord);
        String apiToken = jwt.issueApiToken(apiRecord);
        AtomicInteger writes = new AtomicInteger();
        Router router = new Router();
        router.post("/protected", ApiSecurity.authenticated(auth, request -> {
            writes.incrementAndGet();
            return GatewayResponse.empty(204);
        }));

        assertThat(call(router, session).status()).isEqualTo(204);
        unavailable.set(true);
        for (String token : List.of(session, apiToken)) {
            GatewayResponse response = call(router, token);
            assertThat(response.status()).isEqualTo(503);
            assertThat(response.headers())
                    .containsEntry("cache-control", "no-store")
                    .doesNotContainKey("www-authenticate");
            assertThat(new String(response.body(), StandardCharsets.UTF_8))
                    .contains("unavailable")
                    .contains(token.equals(session) ? "Session catalog" : "API token catalog")
                    .doesNotContain("password", "host", token);
        }
        GatewayResponse invalid = call(router, "invalid-token");
        assertThat(invalid.status()).isEqualTo(401);
        assertThat(invalid.headers()).containsKey("www-authenticate");
        assertThat(writes).hasValue(1);
        unavailable.set(false);
        assertThat(call(router, session).status()).isEqualTo(204);
        assertThat(call(router, apiToken).status()).isEqualTo(204);
        assertThat(writes).hasValue(3);
    }

    private static GatewayResponse call(Router router, String token) throws Exception {
        GatewayRequest request = new GatewayRequest(
                "POST", "/protected", null, Map.of("authorization", List.of("Bearer " + token)), new byte[0], null);
        return router.lookup("POST", "/protected").handler().handle(request);
    }
}

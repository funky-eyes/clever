package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.LocalJwtService.TokenClaims;
import icu.funkye.clever.auth.SessionTokenRecord;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.security.SecretCipher;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcCompositeSnapshotLoaderTest {
    @Test
    void readCommittedSeesRevocationBeforeTheUserQueryAndReturnsNoPartialSnapshotOnFailure() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:composite_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        var identities = new JdbcIdentityStore(ds);
        identities.ensureBuiltInRoles();
        var user = identities.createUser("snapshot-user", null, null, "hash", false, List.of());
        long now = Instant.now().getEpochSecond();
        var sessions = new JdbcSessionTokenStore(ds);
        assertThat(sessions.createForUserVersion(
                        new SessionTokenRecord("s", user.id(), now, now + 600, 0), user.version()))
                .isTrue();
        var claims = new TokenClaims(user.id(), "s", "session", Set.of(), null, false, false, now, now + 600);
        AtomicBoolean changed = new AtomicBoolean();
        AtomicBoolean churn = new AtomicBoolean();
        AtomicInteger mutations = new AtomicInteger();
        AtomicInteger connections = new AtomicInteger();
        DataSource observed = (DataSource) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                    Object result = invoke(ds, method, args);
                    if (!method.getName().equals("getConnection")) return result;
                    connections.incrementAndGet();
                    Connection connection = (Connection) result;
                    return Proxy.newProxyInstance(
                            getClass().getClassLoader(),
                            new Class<?>[] {Connection.class},
                            (ignored, call, parameters) -> {
                                if (call.getName().equals("prepareStatement")
                                        && parameters[0] instanceof String sql
                                        && sql.startsWith("SELECT id,username,email,display_name,enabled,is_admin")
                                        && (churn.get() || changed.compareAndSet(false, true))) {
                                    mutations.incrementAndGet();
                                    try (var writer = ds.getConnection();
                                            var statement = writer.prepareStatement(
                                                    "UPDATE clever_user SET enabled=NOT enabled WHERE id=?")) {
                                        statement.setString(1, user.id());
                                        assertThat(statement.executeUpdate()).isEqualTo(1);
                                    }
                                }
                                return invoke(connection, call, parameters);
                            });
                });
        var loader = new JdbcCompositeSnapshotLoader(
                observed,
                SecretCipher.fromBase64(Optional.empty()),
                new JdbcToolDiscoverySnapshotData.Capabilities(false, false, false));
        var combined = loader.load();
        assertThat(connections).hasValue(1);
        assertThat(changed).isTrue();
        assertThat(combined.catalog().listGateways()).isEmpty();
        assertThatThrownBy(() -> combined.authentication().authenticate(claims, now, false))
                .isInstanceOf(AuthenticationException.class);
        assertThatThrownBy(() -> new JdbcAuthenticationSnapshotLoader(ds).load().authenticate(claims, now, false))
                .isInstanceOf(AuthenticationException.class);
        // Continuous changes must not publish a partial authorization view or spin without bound.
        churn.set(true);
        mutations.set(0);
        assertThatThrownBy(loader::load)
                .isInstanceOf(java.sql.SQLException.class)
                .hasMessage("Snapshot changed during READ COMMITTED refresh");
        assertThat(mutations).hasValue(3);
        churn.set(false);
        try (var c = ds.getConnection();
                var statement = c.createStatement()) {
            statement.execute("DROP TABLE clever_session_token");
        }
        assertThatThrownBy(loader::load).isInstanceOf(Exception.class);
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}

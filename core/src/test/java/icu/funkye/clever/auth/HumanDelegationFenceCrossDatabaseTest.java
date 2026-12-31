package icu.funkye.clever.auth;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuthenticationSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.GatewayRequest;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Exercises the live human authorization fence against the same databases as the production stores. */
class HumanDelegationFenceCrossDatabaseTest {
    @Test
    void postgres() throws Exception {
        verify("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    void mysql() throws Exception {
        verify("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    private static void verify(String engine, StandardDatabaseDialect dialect) throws Exception {
        assumeTrue("true".equals(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")));
        String prefix = "CLEVER_TEST_" + engine + "_";
        String url = System.getenv(prefix + "URL");
        assumeTrue(url != null && !url.isBlank());
        String user = System.getenv(prefix + "USER");
        String password = System.getenv(prefix + "PASSWORD");
        try (var database = pool(url, user, password, 10_000);
                var broken = pool(url, user, password + "-wrong", 1_000)) {
            new JdbcSchemaMigrator(database, dialect).migrate();
            var identities = new JdbcIdentityStore(database);
            identities.ensureBuiltInRoles();
            String suffix = UUID.randomUUID().toString();
            var owner = identities.createUser("fence-" + suffix, null, null, "hash", false, List.of());
            String team = identities
                    .createTeam("fence-" + suffix, "", owner.id(), List.of())
                    .id();
            var tokens = new JdbcApiTokenStore(database);
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    UUID.randomUUID().toString(),
                    owner.id(),
                    "fence",
                    Set.of("llm.invoke"),
                    Set.of(team),
                    false,
                    now,
                    now + 3600,
                    null);
            tokens.create(token);
            var jwt = new LocalJwtService(Optional.of("human-fence-cross-db-test-key-at-least-32-characters"));
            var request = new GatewayRequest(
                    "POST",
                    "/mcp",
                    null,
                    Map.of("authorization", List.of("Bearer " + jwt.issueApiToken(token))),
                    new byte[0],
                    null);
            var snapshot = new JdbcAuthenticationSnapshotLoader(database).load();
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(database));
            var auth = new AuthService(CleverConfig.fromSystem(), jwt, tokens, identities, sessions);
            var caller = auth.verifyApiCallerSnapshot(request, () -> snapshot);
            var verified = new OidcAuthenticator.VerifiedIdentity(
                    new OidcAuthenticator.OidcIdentity("https://issuer.example", "subject", null, null, false, null),
                    now + 3600);
            var oidcCaller = auth.oidcBoundLlmCaller(token.jti(), team, verified, () -> snapshot);
            assertThat(auth.authenticateMcpSnapshot(request, snapshot).subject())
                    .isEqualTo(owner.id());
            assertThat(caller.current()).isEqualTo(token);
            assertThat(oidcCaller.current()).isEqualTo(token);

            // Invalid credentials exercise the driver's real authentication failure while the snapshot stays warm.
            var failedAuth = new AuthService(
                    CleverConfig.fromSystem(), jwt, new JdbcApiTokenStore(broken), identities, sessions);
            assertThatThrownBy(() -> failedAuth.authenticateMcpSnapshot(request, snapshot))
                    .isInstanceOf(AuthenticationStoreUnavailableException.class);
            assertThatThrownBy(() -> failedAuth.verifyApiCallerSnapshot(request, () -> snapshot))
                    .isInstanceOf(AuthenticationStoreUnavailableException.class);
            assertThatThrownBy(() -> failedAuth
                            .oidcBoundLlmCaller(token.jti(), team, verified, () -> snapshot)
                            .current())
                    .isInstanceOf(AuthenticationStoreUnavailableException.class);
            // A working authority recovers without requiring a different snapshot generation.
            assertThat(auth.authenticateMcpSnapshot(request, snapshot).subject())
                    .isEqualTo(owner.id());
            assertThat(caller.current()).isEqualTo(token);

            // Disable the account and remove its role without refreshing the snapshot.
            try (var connection = database.getConnection();
                    var update = connection.prepareStatement("UPDATE clever_user SET enabled=? WHERE id=?")) {
                update.setBoolean(1, false);
                update.setString(2, owner.id());
                assertThat(update.executeUpdate()).isEqualTo(1);
                assertThatThrownBy(caller::current).isInstanceOf(AuthenticationException.class);
                assertThatThrownBy(oidcCaller::current).isInstanceOf(AuthenticationException.class);
                update.setBoolean(1, true);
                assertThat(update.executeUpdate()).isEqualTo(1);
            }
            try (var connection = database.getConnection();
                    var remove = connection.prepareStatement(
                            "DELETE FROM clever_user_role WHERE user_id=? AND scope_type=? AND scope_id=?")) {
                remove.setString(1, owner.id());
                remove.setString(2, RoleCatalog.Scope.TEAM.name());
                remove.setString(3, team);
                assertThat(remove.executeUpdate()).isPositive();
            }
            assertThatThrownBy(caller::current).isInstanceOf(AuthenticationException.class);
            assertThatThrownBy(oidcCaller::current).isInstanceOf(AuthenticationException.class);
            identities.assignRole(owner.id(), "team_admin", RoleCatalog.Scope.TEAM, team);
            assertThat(caller.current()).isEqualTo(token);

            // A separate store instance changes the durable membership; stale snapshots cannot retain delegation.
            var second = new JdbcIdentityStore(database);
            assertThat(second.removeTeamMember(team, owner.id())).isTrue();
            assertThatThrownBy(() -> auth.authenticateMcpSnapshot(request, snapshot))
                    .isInstanceOf(AuthenticationException.class);
            assertThatThrownBy(caller::current).isInstanceOf(AuthenticationException.class);
            assertThatThrownBy(oidcCaller::current).isInstanceOf(AuthenticationException.class);
            second.addTeamMembers(team, List.of(new MemberSeed(owner.id(), "team_admin")));
            assertThat(caller.current()).isEqualTo(token);
            assertThat(tokens.revoke(token.jti(), owner.id(), false, now + 1)).isTrue();
            assertThatThrownBy(() -> auth.authenticateMcpSnapshot(request, snapshot))
                    .isInstanceOf(AuthenticationException.class);
            assertThatThrownBy(caller::current).isInstanceOf(AuthenticationException.class);
            assertThatThrownBy(oidcCaller::current).isInstanceOf(AuthenticationException.class);
        }
    }

    private static HikariDataSource pool(String url, String user, String password, long timeoutMillis) {
        var config = new HikariConfig();
        config.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(3);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(timeoutMillis);
        config.setInitializationFailTimeout(-1);
        return new HikariDataSource(config);
    }
}

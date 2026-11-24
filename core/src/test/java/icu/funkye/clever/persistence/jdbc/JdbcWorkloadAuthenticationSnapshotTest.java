package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.*;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcWorkloadAuthenticationSnapshotTest {
    @Test
    void compositeAuthenticationSupportsDirectAndDelegatedWorkloadWithoutLiveStoreReads() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(
                "jdbc:h2:mem:workload-composite-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (HikariDataSource ds = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
            var identity = new JdbcIdentityStore(ds);
            identity.ensureBuiltInRoles();
            var user = identity.createUser("snapshot-workload-user", null, null, "hash", true, List.of());
            var jwt = new LocalJwtService(Optional.of("snapshot-workload-jwt-secret-at-least-32-characters"));
            long now = Instant.now().getEpochSecond();
            String token = jwt.issueSessionToken(user.id(), null, now - 1, now + 600);
            var claims = jwt.verify(token);
            var sessions = new JdbcSessionTokenStore(ds);
            assertThat(sessions.createForUserVersion(
                            new SessionTokenRecord(claims.jti(), user.id(), claims.issuedAt(), claims.expiresAt(), 0),
                            user.version()))
                    .isTrue();
            var workloads = new JdbcWorkloadStore(ds);
            workloads.create(new WorkloadRecord(
                    "w",
                    WorkloadKind.AGENT,
                    "agent",
                    Set.of("tools.read"),
                    null,
                    Set.of(),
                    true,
                    user.id(),
                    now,
                    now,
                    1));
            var credentials = new JdbcWorkloadCredentialStore(ds);
            var issued = new WorkloadCredentialService(workloads, credentials)
                    .issue("w", "primary", Duration.ofMinutes(5), now);
            var capabilities = new JdbcToolDiscoverySnapshotData.Capabilities(false, false, false);
            var loader = new JdbcCompositeSnapshotLoader(ds, SecretCipher.fromBase64(Optional.empty()), capabilities);
            var first = loader.load().authentication();
            AuthService auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    failing(ApiTokenStore.class),
                    failing(IdentityStore.class),
                    new SessionTokenService(failing(SessionTokenStore.class)));
            var direct = request(issued.token(), null);
            var delegated = request(token, issued.token());
            assertThat(auth.authenticateMcpSnapshot(direct, first).credentialType())
                    .isEqualTo(CredentialType.WORKLOAD_TOKEN);
            Principal effective = auth.authenticateMcpSnapshot(delegated, first);
            var verified = auth.authenticateMcpSnapshot(delegated, first, null);
            assertThat(auth.authenticateMcpSnapshot(delegated, first, verified.verified())
                            .principal())
                    .isEqualTo(effective);
            assertThat(effective.delegatedWorkload()).isTrue();
            assertThat(effective.permissions()).containsExactly("tools.read");
            assertThat(effective.workloadIdentity().allowsServer("s")).isFalse();
            assertThat(credentials.revoke(issued.credential().id(), "w", now)).isTrue();
            var revoked = loader.load().authentication();
            assertThatThrownBy(() -> auth.authenticateMcpSnapshot(direct, revoked))
                    .isInstanceOf(AuthenticationException.class);
            assertThatThrownBy(() -> auth.authenticateMcpSnapshot(delegated, revoked))
                    .isInstanceOf(AuthenticationException.class);
            assertThatThrownBy(() -> auth.authenticateMcpSnapshot(delegated, revoked, verified.verified()))
                    .isInstanceOf(AuthenticationException.class);
            var noWorkload = new JdbcCompositeSnapshotLoader(
                            ds, SecretCipher.fromBase64(Optional.empty()), capabilities, false)
                    .load()
                    .authentication();
            assertThatThrownBy(() -> auth.authenticateMcpSnapshot(direct, noWorkload))
                    .isInstanceOf(AuthenticationException.class);
            try (var c = ds.getConnection();
                    var s = c.createStatement()) {
                s.execute("DROP TABLE clever_workload_credential");
                s.execute("DROP TABLE clever_workload_server");
                s.execute("DROP TABLE clever_workload");
            }
            assertThat(new JdbcCompositeSnapshotLoader(
                                    ds, SecretCipher.fromBase64(Optional.empty()), capabilities, false)
                            .load()
                            .authentication())
                    .isNotNull();
            assertThatThrownBy(loader::load).isInstanceOf(Exception.class);
        }
    }

    private static GatewayRequest request(String primary, String delegated) {
        Map<String, List<String>> headers = delegated == null
                ? Map.of("authorization", List.of("Bearer " + primary))
                : Map.of(
                        "authorization",
                        List.of("Bearer " + primary),
                        AuthService.WORKLOAD_AUTHORIZATION_HEADER,
                        List.of("Bearer " + delegated));
        return new GatewayRequest("POST", "/mcp", null, headers, new byte[0], null);
    }

    @SuppressWarnings("unchecked")
    private static <T> T failing(Class<T> type) {
        return (T) java.lang.reflect.Proxy.newProxyInstance(
                type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
                    throw new AssertionError("Unexpected live store access");
                });
    }

    @Test
    void validatesExistingAndDelegatedWorkloadsWithTheOriginalAuthenticator() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(
                "jdbc:h2:mem:workload-snapshot-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (HikariDataSource dataSource = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.H2).migrate();
            var workloads = new JdbcWorkloadStore(dataSource);
            var credentials = new JdbcWorkloadCredentialStore(dataSource);
            var record = workloads.create(new WorkloadRecord(
                    "w",
                    WorkloadKind.AGENT,
                    "agent",
                    Set.of("tools.read"),
                    Set.of("team"),
                    Set.of(),
                    true,
                    "admin",
                    100,
                    100,
                    1));
            var live = new WorkloadCredentialService(workloads, credentials);
            var issued = live.issue("w", "primary", Duration.ofSeconds(10), 100);
            JdbcWorkloadAuthenticationSnapshot snapshot;
            try (Connection c = dataSource.getConnection()) {
                c.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);
                c.setAutoCommit(false);
                snapshot = JdbcWorkloadAuthenticationSnapshot.load(c, 100);
                c.commit();
            }
            WorkloadRecord cached = snapshot.authenticate(issued.token(), 101);
            assertThat(cached).isEqualTo(live.authenticate(issued.token(), 101));
            assertThat(cached.identity().unrestrictedServers()).isFalse();
            assertThat(cached.identity().allowsServer("another-server")).isFalse();
            Principal human = new Principal(
                    "u",
                    CredentialType.SESSION,
                    Set.of("tools.read", "tools.execute"),
                    Map.of(),
                    Set.of("team", "other"),
                    false,
                    new UserIdentity("u", "user", null, null));
            Principal delegated = cached.authorization().restrictUser(human, cached.identity());
            assertThat(delegated.permissions()).containsExactly("tools.read");
            assertThat(delegated.teams()).containsExactly("team");
            assertThat(delegated.workloadIdentity().allowsServer("another-server"))
                    .isFalse();
            assertThatThrownBy(() -> snapshot.authenticate(issued.token(), 110))
                    .isInstanceOf(AuthenticationException.class);
            String malformed = issued.token() + "X";
            assertThatThrownBy(() -> snapshot.authenticate(malformed, 101)).isInstanceOf(AuthenticationException.class);

            assertThat(credentials.revoke(issued.credential().id(), "w", 102)).isTrue();
            try (Connection c = dataSource.getConnection()) {
                c.setAutoCommit(false);
                var refreshed = JdbcWorkloadAuthenticationSnapshot.load(c, 102);
                c.commit();
                assertThatThrownBy(() -> refreshed.authenticate(issued.token(), 102))
                        .isInstanceOf(AuthenticationException.class);
            }
            var activeCredential = live.issue("w", "other", Duration.ofSeconds(10), 102);
            workloads.update(
                    new WorkloadRecord(
                            record.id(),
                            record.kind(),
                            record.name(),
                            record.permissions(),
                            record.teams(),
                            record.serverIds(),
                            false,
                            record.createdBy(),
                            record.createdAt(),
                            103,
                            record.version()),
                    record.version());
            try (Connection c = dataSource.getConnection()) {
                c.setAutoCommit(false);
                var disabled = JdbcWorkloadAuthenticationSnapshot.load(c, 103);
                c.commit();
                assertThatThrownBy(() -> disabled.authenticate(activeCredential.token(), 103))
                        .isInstanceOf(AuthenticationException.class);
            }
        }
    }
}

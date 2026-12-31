package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmRetryPolicy;
import icu.funkye.clever.llm.LlmRoutingSignal;
import icu.funkye.clever.llm.LlmSpendStore;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class JdbcLlmRoutingIsolationTest {
    private static final String URL = "http://127.0.0.1:1234/v1";
    private static final UpstreamTargetPolicy TARGETS = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);

    @Test
    void h2() throws Exception {
        verify(
                StandardDatabaseDialect.H2,
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE",
                "sa",
                "");
    }

    @Test
    void postgres() throws Exception {
        external(StandardDatabaseDialect.POSTGRESQL, "CLEVER_TEST_POSTGRES_");
    }

    @Test
    void mysql() throws Exception {
        external(StandardDatabaseDialect.MYSQL, "CLEVER_TEST_MYSQL_");
    }

    private static void external(StandardDatabaseDialect dialect, String prefix) throws Exception {
        String url = System.getenv(prefix + "URL");
        assumeTrue(url != null && !url.isBlank());
        verify(dialect, url, System.getenv(prefix + "USER"), System.getenv(prefix + "PASSWORD"));
    }

    private static void verify(StandardDatabaseDialect dialect, String url, String user, String password)
            throws Exception {
        try (var db = new TracedPool()) {
            db.setJdbcUrl(url);
            db.setUsername(user);
            db.setPassword(password);
            db.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
            new JdbcSchemaMigrator(db, dialect).migrate();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            assertAll(() -> signals(db, registry), () -> wildcard(db, registry));
        }
    }

    private static void signals(TracedPool db, JdbcLlmRegistry registry) throws Exception {
        db.clearTrace();
        for (var strategy : List.of(
                LlmRegistry.RoutingStrategy.LEAST_BUSY,
                LlmRegistry.RoutingStrategy.LEAST_LATENCY,
                LlmRegistry.RoutingStrategy.LEAST_COST)) {
            String provider = UUID.randomUUID().toString();
            var route = new LlmRegistry.Route(
                    "team",
                    "chat",
                    "model",
                    1,
                    provider,
                    1,
                    URL,
                    0,
                    "openai",
                    strategy,
                    1,
                    LlmRetryPolicy.DEFAULT,
                    null,
                    "upstream");
            var price = strategy == LlmRegistry.RoutingStrategy.LEAST_COST ? new LlmSpendStore.Pricing(0, null) : null;
            assertThat(registry.routingSignals(List.of(route), LlmRoutingSignal.Kind.CHAT, false))
                    .containsEntry(provider, new LlmRoutingSignal(price, null, 0));
        }
        db.assertReadCommitted();
    }

    private static void wildcard(TracedPool db, JdbcLlmRegistry registry) throws Exception {
        var identities = new JdbcIdentityStore(db);
        identities.ensureBuiltInRoles();
        String id = UUID.randomUUID().toString();
        var owner = identities.createUser("alias-" + id, null, null, "hash", false, List.of());
        String team =
                identities.createTeam("alias-" + id, "", owner.id(), List.of()).id();
        String provider = UUID.randomUUID().toString();
        registry.createProvider(
                new LlmRegistry.Provider(provider, team, "provider", URL, "openai", true, true, 0), "test-secret");
        var wildcard = model(registry, team, provider, "chat-*", true);
        long now = Instant.now().getEpochSecond();
        var token = new ApiTokenRecord(
                id, owner.id(), "caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
        registry.issue(token, Set.of(wildcard.id()));
        var selected = registry.resolveGranted(id, team, "chat-Beta");
        var stale = registry.resolveGranted(id, team, "chat-beta");
        var other = registry.resolveGranted(id, team, "chat-special");
        model(registry, team, provider, "chat-beta", false);
        model(registry, team, provider, "chat-s*", true);

        // An exact registration shadows the wildcard even when disabled. A more specific one needs its own grant.
        for (var denied : List.of(stale, other)) {
            assertThatThrownBy(() -> registry.dispatchGranted(id, denied, TARGETS, () -> {}, (m, a, u, key) -> {
                        throw new AssertionError("Shadowed wildcard must not dispatch");
                    }))
                    .isInstanceOf(LlmRegistry.Conflict.class);
        }

        // MySQL can treat the disabled lowercase registration as equal to the mixed-case request.
        db.clearTrace();
        var rendered = registry.dispatchGranted(id, selected, null, owner.id(), TARGETS, () -> {}, (m, a, u, key) -> {
            assertThat(m.selectedMemberId()).isEqualTo(owner.id());
            assertThat(key).isEqualTo("test-secret");
            return m.providerModel();
        });
        assertThat(rendered).isEqualTo("up-Beta");
        assertAll(
                db::assertReadCommitted,
                () -> assertThat(db.reads).as("one authoritative verification").isOne());
    }

    private static LlmRegistry.Model model(
            JdbcLlmRegistry registry, String team, String provider, String name, boolean enabled) throws Exception {
        var model = new LlmRegistry.Model(
                UUID.randomUUID().toString(), team, name, provider, name.contains("*") ? "up-*" : "pinned", enabled, 0);
        registry.createModel(model);
        return model;
    }

    /** Observe real SQL at prepare time, before Hikari restores the isolation on return to the pool. */
    private static final class TracedPool extends HikariDataSource {
        private final List<Integer> levels = new ArrayList<>();
        private int reads;

        void clearTrace() {
            levels.clear();
            reads = 0;
        }

        void assertReadCommitted() {
            assertThat(levels).isNotEmpty().containsOnly(Connection.TRANSACTION_READ_COMMITTED);
        }

        @Override
        public Connection getConnection() throws SQLException {
            var connection = super.getConnection();
            return (Connection) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                        if (method.getName().equals("setTransactionIsolation"))
                            throw new AssertionError("Routing must inherit the pool isolation");
                        if (method.getName().equals("prepareStatement")) {
                            levels.add(connection.getTransactionIsolation());
                            reads++;
                        }
                        try {
                            return method.invoke(connection, args);
                        } catch (InvocationTargetException error) {
                            throw error.getCause();
                        }
                    });
        }
    }
}

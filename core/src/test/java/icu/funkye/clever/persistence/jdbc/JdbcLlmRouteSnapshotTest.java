package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.llm.LlmHealthPolicy;
import icu.funkye.clever.llm.LlmHealthStore;
import icu.funkye.clever.llm.LlmModelNetworks;
import icu.funkye.clever.llm.LlmPassthroughMatch;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcLlmRouteSnapshotTest {
    @Test
    void readsGrantedRoutesInOneTransactionAndKeepsAnImmutableGeneration() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (var db = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("snapshot-owner", null, null, "hash", false, List.of());
            var team = identities
                    .createTeam("snapshot-team", "", owner.id(), List.of())
                    .id();
            var cipher = SecretCipher.fromBase64(
                    Optional.of(java.util.Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            var provider = new LlmRegistry.Provider(
                    "provider", team, "provider", "http://127.0.0.1:1234/v1", "openai", true, true, 0);
            registry.createProvider(provider, "provider-secret");
            var model = new LlmRegistry.Model("model", team, "chat", "provider", "upstream", true, 0);
            registry.createModel(model);
            var wildcard = new LlmRegistry.Model("wildcard", team, "chat-*", "provider", "upstream-*", true, 0);
            registry.createModel(wildcard);
            try (var connection = db.getConnection();
                    var update = connection.prepareStatement(
                            "UPDATE clever_llm_model SET instruction_policies=? WHERE id IN (?,?)")) {
                update.setString(1, "{\"primary\":\"preserve\",\"targets\":{}}");
                update.setString(2, model.id());
                update.setString(3, wildcard.id());
                assertThat(update.executeUpdate()).isEqualTo(2);
            }
            registry.createModel(
                    new LlmRegistry.Model("restricted", team, "chat-private", "provider", "private", true, 0));
            registry.createModel(
                    new LlmRegistry.Model("restricted-pattern", team, "chat-secret*", "provider", "secret-*", true, 0));
            long now = Instant.now().getEpochSecond();
            var caller = new ApiTokenRecord(
                    "caller", owner.id(), "caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            registry.issue(caller, Set.of(model.id(), wildcard.id()));
            JdbcLlmRouteSnapshot snapshot;
            try (var connection = db.getConnection()) {
                connection.setTransactionIsolation(java.sql.Connection.TRANSACTION_SERIALIZABLE);
                connection.setAutoCommit(false);
                var authentication = new JdbcAuthenticationSnapshotLoader(db).load(connection);
                try (var writer = db.getConnection();
                        var update =
                                writer.prepareStatement("UPDATE clever_llm_provider SET secret_enc=? WHERE id=?")) {
                    update.setString(1, cipher.encrypt("intervening-secret"));
                    update.setString(2, provider.id());
                    assertThat(update.executeUpdate()).isOne();
                }
                snapshot = JdbcLlmRouteSnapshot.load(connection, registry);
                var claims = new icu.funkye.clever.auth.LocalJwtService.TokenClaims(
                        owner.id(), "caller", "api", Set.of("llm.invoke"), Set.of(team), true, false, now, now + 3600);
                assertThat(authentication.apiToken(claims, now, false)).isEqualTo(caller);
                connection.commit();
            }
            assertThat(snapshot.exact("caller", team, "chat")).hasSize(1);
            var selected = snapshot.resolve("caller", team, "chat").getFirst();
            assertThat(selected.instructionPolicy()).isEqualTo(icu.funkye.clever.llm.LlmInstructionPolicy.PRESERVE);
            var expanded = snapshot.resolve("caller", team, "chat-test").getFirst();
            assertThat(expanded.instructionPolicy()).isEqualTo(icu.funkye.clever.llm.LlmInstructionPolicy.PRESERVE);
            var targetPolicy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var dispatched = new java.util.concurrent.atomic.AtomicInteger();
            var forged = selected.withHealth(new LlmHealthStore.Candidate(
                    new LlmHealthStore.Target(
                            selected.modelId(),
                            selected.modelVersion(),
                            selected.providerId(),
                            selected.providerVersion(),
                            LlmHealthPolicy.DEFAULT),
                    LlmHealthStore.Phase.HEALTHY));
            assertThatThrownBy(() -> snapshot.dispatch(
                            "caller",
                            forged,
                            null,
                            owner.id(),
                            targetPolicy,
                            () -> {},
                            (actual, adapter, endpoint, secret) -> {
                                dispatched.incrementAndGet();
                                return secret;
                            }))
                    .isInstanceOf(LlmRegistry.Conflict.class);
            assertThat(dispatched).hasValue(0);
            assertThat(snapshot.<String>dispatch(
                            "caller",
                            selected,
                            null,
                            owner.id(),
                            targetPolicy,
                            () -> {},
                            (actual, adapter, endpoint, secret) -> {
                                dispatched.incrementAndGet();
                                assertThat(actual.selectedMemberId()).isEqualTo(owner.id());
                                assertThat(actual.providerModel()).isEqualTo("upstream");
                                return secret;
                            }))
                    .isEqualTo("provider-secret");
            assertThatThrownBy(() -> snapshot.dispatch(
                            "caller",
                            selected,
                            null,
                            null,
                            targetPolicy,
                            () -> {
                                throw new LlmRegistry.Conflict();
                            },
                            (actual, adapter, endpoint, secret) -> {
                                dispatched.incrementAndGet();
                                return secret;
                            }))
                    .isInstanceOf(LlmRegistry.Conflict.class);
            assertThat(dispatched).hasValue(1);
            assertThat(snapshot.exact("other", team, "chat")).isEmpty();
            assertThat(snapshot.resolve("caller", team, "chat-test"))
                    .isEqualTo(registry.candidates("caller", team, "chat-test"));
            assertThat(snapshot.discover("caller", team))
                    .extracting(icu.funkye.clever.llm.LlmCallerStore.Alias::name)
                    .containsExactly("chat");
            assertThat(snapshot.model("caller", team, "model").providerModel()).isEqualTo("upstream");
            assertThat(snapshot.model("other", team, "model")).isNull();
            assertThat(snapshot.model("caller", team, "restricted")).isNull();
            assertThat(snapshot.policy("caller", team, "chat-private")).isNull();
            assertThat(snapshot.resolve("caller", team, "chat-private")).isEmpty();
            assertThat(snapshot.resolve("caller", team, "chat-secret-value")).isEmpty();
            assertThat(snapshot.resolve("other", team, "chat-test")).isEmpty();
            registry.replaceChatPolicy(team, model.id(), new LlmRegistry.ChatPolicy(0, null, 60));
            JdbcLlmRouteSnapshot policyChanged;
            try (var connection = db.getConnection()) {
                policyChanged = JdbcLlmRouteSnapshot.load(connection, registry);
                assertThat(snapshot.sameData(policyChanged)).isFalse();
                assertThat(snapshot.policyForRoute(selected).cacheTtlSeconds()).isZero();
                // Resolve both registrations independently of the snapshot map's iteration order.
                var updated = policyChanged.policy("caller", team, "chat");
                assertThat(updated.cacheTtlSeconds()).isEqualTo(60);
                assertThat(policyChanged.policyForRoute(selected)).isEqualTo(updated);
                assertThat(policyChanged.policyForRoute(expanded).cacheTtlSeconds())
                        .isZero();
            }
            try (var connection = db.getConnection();
                    var update =
                            connection.prepareStatement("UPDATE clever_llm_provider SET secret_enc=? WHERE id=?")) {
                update.setString(1, cipher.encrypt("rotated-secret"));
                update.setString(2, provider.id());
                assertThat(update.executeUpdate()).isOne();
            }
            try (var connection = db.getConnection()) {
                var rotated = JdbcLlmRouteSnapshot.load(connection, registry);
                assertThat(policyChanged.exact("caller", team, "chat"))
                        .isEqualTo(rotated.exact("caller", team, "chat"));
                assertThat(policyChanged.sameData(rotated)).isFalse();
            }
            assertOverlappingPassthroughMounts(db, registry, snapshot, team, provider.id());
            registry.updateProvider(
                    new LlmRegistry.Provider(
                            "provider", team, "provider", "http://127.0.0.1:1234/v1", "openai", false, true, 0),
                    false,
                    null);
            assertThat(snapshot.exact("caller", team, "chat")).hasSize(1);
            assertThat(snapshot.policyForRoute(selected).cacheTtlSeconds()).isZero();
            try (var connection = db.getConnection()) {
                var disabled = JdbcLlmRouteSnapshot.load(connection, registry);
                assertThat(disabled.exact("caller", team, "chat")).isEmpty();
                assertThat(disabled.model("caller", team, "model")).isNull();
                assertThat(disabled.policy("caller", team, "chat")).isNull();
                assertThatThrownBy(() -> disabled.policyForRoute(selected)).isInstanceOf(LlmRegistry.Conflict.class);
            }
        }
    }

    private static void assertOverlappingPassthroughMounts(
            HikariDataSource db, JdbcLlmRegistry registry, JdbcLlmRouteSnapshot original, String team, String provider)
            throws Exception {
        // JDBC loads by ID. Put the broad mount between its children to exercise both orders.
        registry.createModel(mount("a-reports", team, provider, "/native/reports"));
        registry.createModel(mount("b-root", team, provider, "/native"));
        registry.createModel(mount("c-charts", team, provider, "/native/charts"));
        assertThat(original.passthroughMount(team, null, "/native")).isNull();
        JdbcLlmRouteSnapshot current;
        try (var connection = db.getConnection()) {
            current = JdbcLlmRouteSnapshot.load(connection, registry);
        }
        for (var sample : java.util.Map.of(
                        "/native/reports/summary",
                        "a-reports",
                        "/native/reports-old",
                        "b-root",
                        "/native/charts",
                        "c-charts")
                .entrySet()) {
            var selected = current.passthroughMount(team, null, sample.getKey());
            assertThat(selected.id()).isEqualTo(sample.getValue());
            assertThat(registry.passthroughMount(team, null, sample.getKey())).contains(selected);
            assertThat(current.exact("caller", team, selected.alias())).isEmpty();
        }
        assertThat(current.passthroughMount("other", null, "/native/reports")).isNull();
        assertThat(current.passthroughMount(team, null, "/native-other")).isNull();
    }

    private static LlmRegistry.Model mount(String id, String team, String provider, String prefix) {
        return new LlmRegistry.Model(
                id,
                team,
                id,
                provider,
                "POST /native",
                true,
                0,
                LlmRegistry.Capability.PASSTHROUGH,
                null,
                null,
                java.util.Map.of(),
                null,
                java.util.Map.of(),
                null,
                LlmModelNetworks.NONE,
                new LlmPassthroughMatch(prefix, List.of()));
    }

    @Test
    void capturesAndRechecksBothProviderAccounts() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (var db = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("platform-owner", null, null, "hash", true, List.of());
            var team = identities
                    .createTeam("platform-team", "", owner.id(), List.of())
                    .id();
            var cipher = SecretCipher.fromBase64(
                    Optional.of(java.util.Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            var provider = new LlmRegistry.Provider(
                    "provider", LlmRegistry.PLATFORM, "provider", "http://127.0.0.1:1234/v1", "openai", true, true, 0);
            registry.createProvider(provider, "primary-secret");
            var model = new LlmRegistry.Model("model", LlmRegistry.PLATFORM, "chat", "provider", "upstream", true, 0);
            registry.createModel(model);
            registry.grantModel(model.id(), team);
            var granted = registry.models(team, "", 10).getFirst();
            long now = Instant.now().getEpochSecond();
            var caller = new ApiTokenRecord(
                    "caller", owner.id(), "caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            registry.issue(caller, Set.of(granted.id()));
            var accountStore = new JdbcLlmProviderAccountStore(db, cipher);
            accountStore.replaceSecondary(provider.id(), 0, 0, true, true, "secondary-secret");
            JdbcLlmRouteSnapshot snapshot;
            try (var connection = db.getConnection()) {
                snapshot = JdbcLlmRouteSnapshot.load(connection, registry);
            }
            try (var connection = db.getConnection()) {
                var unchanged = JdbcLlmRouteSnapshot.load(connection, registry);
                assertThat(unchanged.sameAccountCredential(snapshot, provider.id()))
                        .isTrue();
            }
            var route = snapshot.exact(caller.jti(), team, "chat").getFirst();
            var accounts = snapshot.accounts(provider.id());
            var plan = accounts.plan(route);
            assertThat(plan.pooled()).isTrue();
            assertThat(plan.choices()).hasSize(2);
            assertThat(accounts.credential(route, plan.choices().getFirst()).secret())
                    .isEqualTo("primary-secret");
            assertThat(accounts.credential(route, plan.choices().getLast()).secret())
                    .isEqualTo("secondary-secret");
            var targetPolicy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            assertThat(snapshot.<String>dispatch(
                            caller.jti(),
                            route,
                            plan.choices().getLast(),
                            owner.id(),
                            targetPolicy,
                            () -> {},
                            (actual, adapter, endpoint, secret) -> {
                                assertThat(actual.selectedAccountId())
                                        .isEqualTo(plan.choices().getLast().id());
                                return secret;
                            }))
                    .isEqualTo("secondary-secret");
            accountStore.replaceSecondary(provider.id(), 0, 1, true, true, "rotated-secret");
            try (var connection = db.getConnection()) {
                var newer = JdbcLlmRouteSnapshot.load(connection, registry);
                assertThat(snapshot.sameData(newer)).isFalse();
                assertThat(newer.sameAccountCredential(snapshot, provider.id())).isFalse();
                var next = newer.accounts(provider.id());
                assertThat(next.credential(route, next.plan(route).choices().getLast())
                                .secret())
                        .isEqualTo("rotated-secret");
            }
        }
    }
}

package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.ApiTokenStore;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.LocalJwtService.TokenClaims;
import icu.funkye.clever.auth.SessionTokenRecord;
import icu.funkye.clever.auth.SessionTokenStore;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.llm.LlmCallerStore;
import icu.funkye.clever.llm.LlmFileStore;
import icu.funkye.clever.llm.LlmHealthPolicy;
import icu.funkye.clever.llm.LlmJobStore;
import icu.funkye.clever.llm.LlmQuotaPolicy;
import icu.funkye.clever.llm.LlmQuotaStore;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmRetryPolicy;
import icu.funkye.clever.llm.LlmSpendStore;
import icu.funkye.clever.llm.LlmUsageStore;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class JdbcLlmCompositeSnapshotCrossDatabaseTest {
    @Test
    void h2PoolIsolation() throws Exception {
        String url = "jdbc:h2:mem:pool-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        try (var backend = new JdbcStorageBackend(config(url, "sa", "", "h2"), cipher)) {
            verifyPoolIsolation(backend, "h2");
        }
    }

    @Test
    void quotaTransactionInheritsIsolationWithoutSendingAnotherSet() throws Exception {
        var ds = new org.h2.jdbcx.JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID());
        try (var connection = ds.getConnection()) {
            var observed = (Connection) java.lang.reflect.Proxy.newProxyInstance(
                    Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                        if (method.getName().equals("setTransactionIsolation"))
                            throw new AssertionError("Quota must inherit the pool isolation");
                        return method.invoke(connection, args);
                    });
            JdbcLlmQuotaStore.transaction(observed);
            assertThat(connection.getAutoCommit()).isFalse();
            assertThat(connection.getTransactionIsolation()).isEqualTo(Connection.TRANSACTION_READ_COMMITTED);
            connection.rollback();
        }
    }

    private static void verifyPoolIsolation(JdbcStorageBackend backend, String dialect) throws Exception {
        var registry = (JdbcRegistryStore) backend.stores().require(RegistryStore.class);
        var source = registry.snapshotDataSource();
        String session =
                switch (dialect) {
                    case "postgresql" -> "SELECT pg_backend_pid()";
                    case "mysql" -> "SELECT CONNECTION_ID()";
                    default -> "SELECT SESSION_ID()";
                };
        // Hold three of this fixture's four slots so the next borrower must reuse the changed connection.
        try (var first = source.getConnection();
                var second = source.getConnection();
                var third = source.getConnection()) {
            for (var connection : List.of(first, second, third)) {
                assertThat(connection.getTransactionIsolation()).isEqualTo(Connection.TRANSACTION_READ_COMMITTED);
            }
            long id;
            try (var snapshot = source.getConnection()) {
                assertThat(snapshot.getTransactionIsolation()).isEqualTo(Connection.TRANSACTION_READ_COMMITTED);
                id = sessionId(snapshot, session);
                snapshot.setTransactionIsolation(Connection.TRANSACTION_READ_UNCOMMITTED);
                assertThat(snapshot.getTransactionIsolation()).isEqualTo(Connection.TRANSACTION_READ_UNCOMMITTED);
                snapshot.setAutoCommit(false);
                assertThat(sessionId(snapshot, session)).isEqualTo(id);
                snapshot.rollback();
            }
            try (var next = source.getConnection()) {
                assertThat(sessionId(next, session)).isEqualTo(id);
                assertThat(next.getAutoCommit()).isTrue();
                assertThat(next.getTransactionIsolation()).isEqualTo(Connection.TRANSACTION_READ_COMMITTED);
            }
        }
        assertThat(source.unwrap(HikariDataSource.class).getTransactionIsolation())
                .isEqualTo("TRANSACTION_READ_COMMITTED");
    }

    private static long sessionId(Connection connection, String sql) throws Exception {
        try (var statement = connection.createStatement();
                var rows = statement.executeQuery(sql)) {
            assertThat(rows.next()).isTrue();
            return rows.getLong(1);
        }
    }

    @Test
    void postgres() throws Exception {
        verify("POSTGRES", "postgresql");
    }

    @Test
    void mysql() throws Exception {
        verify("MYSQL", "mysql");
    }

    // Observe the real driver, including MySQL's binary subject grouping.
    private static int providerAggregates(java.sql.Connection delegate) throws Exception {
        var queries = new ArrayList<String>();
        JdbcLlmBudgetSnapshot.load(track(delegate, queries));
        return (int) queries.stream()
                .filter(sql -> sql.contains("GROUP BY s.currency,") && sql.contains("u.provider_id"))
                .count();
    }

    private static java.sql.Connection track(java.sql.Connection delegate, List<String> queries) {
        return (java.sql.Connection) java.lang.reflect.Proxy.newProxyInstance(
                java.sql.Connection.class.getClassLoader(),
                new Class<?>[] {java.sql.Connection.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("prepareStatement") && args[0] instanceof String sql) queries.add(sql);
                    try {
                        return method.invoke(delegate, args);
                    } catch (java.lang.reflect.InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
    }

    private static void checkPostgresReads(
            java.sql.Connection connection, JdbcLlmRegistry registry, String token, String team) throws Exception {
        var queries = new ArrayList<String>();
        var tracked = track(connection, queries);
        var snapshot = JdbcLlmRouteSnapshot.load(tracked, registry);
        assertThat(snapshot.discover(token, team))
                .extracting(LlmCallerStore.Alias::name)
                .containsExactly("bonus", "chat");
        assertThat(snapshot.exact(token, team, "background")).isEmpty();
        var grants = queries.stream()
                .filter(sql -> sql.contains("FROM clever_llm_token_model "))
                .toList();
        assertThat(grants).hasSize(1);
        // Re-execute the real snapshot query to measure wire cardinality without mocking the driver.
        int owners = 0;
        try (var statement = connection.prepareStatement(grants.getFirst())) {
            statement.setLong(1, Instant.now().getEpochSecond());
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    if (token.equals(rows.getString(1)) && team.equals(rows.getString(2))) owners++;
                }
            }
        }
        queries.clear();
        JdbcLlmBudgetSnapshot.load(tracked);
        var aggregates = queries.stream()
                .filter(sql -> sql.contains("GROUP BY s.currency,"))
                .toList();
        int rowsPerOwner = owners;
        org.junit.jupiter.api.Assertions.assertAll(
                () -> assertThat(rowsPerOwner)
                        .as("two grants for one token and team")
                        .isOne(),
                () -> assertThat(aggregates).as("provider-only window").anySatisfy(sql -> assertThat(sql)
                        .contains("u.provider_id")
                        .doesNotContain("u.caller_id", "u.member_id")),
                () -> assertThat(aggregates).as("caller and member window").anySatisfy(sql -> assertThat(sql)
                        .contains("u.caller_id", "u.member_id")
                        .doesNotContain("u.provider_id")));
    }

    private static void verify(String engine, String dialect) throws Exception {
        assumeTrue("true".equals(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")));
        String prefix = "CLEVER_TEST_" + engine + "_";
        String url = System.getenv(prefix + "URL");
        assumeTrue(url != null && !url.isBlank());
        var config = config(url, System.getenv(prefix + "USER"), System.getenv(prefix + "PASSWORD"), dialect);
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        try (var first = new JdbcStorageBackend(config, cipher);
                var second = new JdbcStorageBackend(config, cipher)) {
            verifyPoolIsolation(first, dialect);
            var stores = first.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            String suffix = UUID.randomUUID().toString();
            var owner = identities.createUser("llm-snapshot-" + suffix, null, null, "hash", false, List.of());
            String team = identities
                    .createTeam("llm-snapshot-" + suffix, "", owner.id(), List.of())
                    .id();
            var registry = stores.require(LlmRegistry.class);
            String providerId = UUID.randomUUID().toString();
            String modelId = UUID.randomUUID().toString();
            var provider = new LlmRegistry.Provider(
                    providerId, team, "provider", "http://127.0.0.1:1234/v1", "openai", true, true, 0);
            registry.createProvider(provider, "old-secret");
            registry.createModel(new LlmRegistry.Model(modelId, team, "chat", providerId, "upstream", true, 0));
            String backgroundProvider = UUID.randomUUID().toString();
            String backgroundModel = UUID.randomUUID().toString();
            registry.createProvider(
                    new LlmRegistry.Provider(
                            backgroundProvider,
                            team,
                            "background",
                            "http://127.0.0.1:1234/v1",
                            "openai",
                            true,
                            true,
                            0),
                    "background-secret");
            registry.createModel(new LlmRegistry.Model(
                    backgroundModel, team, "background", backgroundProvider, "upstream", true, 0));
            registry.replaceFallbacks(
                    team,
                    backgroundModel,
                    new LlmRegistry.Fallbacks(
                            0,
                            List.of(),
                            LlmRegistry.RoutingStrategy.FAILOVER,
                            1,
                            LlmRetryPolicy.DEFAULT,
                            new LlmHealthPolicy(2, 3000, new LlmHealthPolicy.Background(60, 4))));
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    UUID.randomUUID().toString(),
                    owner.id(),
                    "caller",
                    Set.of("llm.invoke"),
                    Set.of(team),
                    false,
                    now,
                    now + 3600,
                    null);
            String bonus = "m,{}" + suffix.replace("-", "");
            registry.createModel(new LlmRegistry.Model(bonus, team, "bonus", providerId, "bonus", true, 0));
            stores.require(LlmCallerStore.class).issue(token, Set.of(modelId, bonus));
            var video = new LlmJobStore.Entry(
                    UUID.randomUUID().toString(),
                    "video",
                    team,
                    token.jti(),
                    "chat",
                    modelId,
                    providerId,
                    0,
                    "upstream",
                    UUID.randomUUID().toString(),
                    Map.of(),
                    now,
                    0,
                    new LlmJobStore.Snapshot("{}", "queued", false, null, null, null, null));
            stores.require(LlmJobStore.class).insert(video);
            assertThat(JdbcLlmVideoSnapshotLoader.forVerifiedStores(stores).load())
                    .containsEntry(video.id(), video);
            var files = stores.require(LlmFileStore.class);
            var input = new LlmFileStore.Entry(
                    UUID.randomUUID().toString(),
                    team,
                    "chat",
                    modelId,
                    providerId,
                    0,
                    UUID.randomUUID().toString(),
                    "input.jsonl",
                    "fine-tune",
                    3,
                    now,
                    "processed",
                    null);
            var output = new LlmFileStore.Entry(
                    UUID.randomUUID().toString(),
                    team,
                    "chat",
                    modelId,
                    providerId,
                    0,
                    UUID.randomUUID().toString(),
                    "output.jsonl",
                    "fine-tune-results",
                    4,
                    now,
                    "processed",
                    null);
            files.insert(input);
            var fineTune = new LlmJobStore.Entry(
                    UUID.randomUUID().toString(),
                    "fine_tuning",
                    team,
                    token.jti(),
                    "chat",
                    modelId,
                    providerId,
                    0,
                    "upstream",
                    UUID.randomUUID().toString(),
                    Map.of(
                            "training_file",
                            new LlmJobStore.Input(input.id(), input.upstreamId(), input.alias(), modelId)),
                    now,
                    0,
                    new LlmJobStore.Snapshot("{}", "completed", true, null, null, null, null));
            stores.require(LlmJobStore.class).insert(fineTune, List.of(output));
            stores.require(LlmJobStore.class).rememberEvents(team, fineTune.id(), Map.of("event", "native-event"));
            assertThat(files.remove(team, output.id())).isTrue();
            var resourceSnapshot =
                    JdbcLlmResourceSnapshotLoader.forVerifiedStores(stores).load();
            assertThat(resourceSnapshot.files().get(input.id()).entry()).isEqualTo(input);
            assertThat(resourceSnapshot.files().get(output.id()).deleted()).isTrue();
            assertThat(resourceSnapshot.files().get(output.id()).sourceJobId()).isEqualTo(fineTune.id());
            assertThat(resourceSnapshot.jobs()).containsEntry(fineTune.id(), fineTune);
            assertThat(resourceSnapshot.events().get(fineTune.id())).containsEntry("event", "native-event");
            stores.require(LlmQuotaStore.class)
                    .replace(
                            team, LlmQuotaStore.Scope.MODEL, modelId, 0, new LlmQuotaStore.Limits(3L, 2L, 100L, 1000L));
            var policy = stores.require(LlmQuotaStore.class)
                    .createPolicy(
                            team,
                            new LlmQuotaPolicy.Definition(
                                    "cross-db",
                                    true,
                                    new LlmQuotaPolicy.Match(null, modelId, null),
                                    LlmQuotaPolicy.Group.TEAM,
                                    LlmQuotaPolicy.Window.HOUR,
                                    5,
                                    List.of()));
            var spend = stores.require(LlmUsageStore.class).spend();
            var price = new LlmSpendStore.Price(
                    LlmSpendStore.Currency.USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE);
            spend.replacePricing(providerId, "upstream", 0, price);
            spend.replaceBudget(team, new LlmSpendStore.Budget(0, LlmSpendStore.Currency.USD, BigDecimal.TEN));
            // Keep these two windows separate from other fixtures in the shared storage matrix.
            var providerBudget = new LlmSpendStore.ScopedBudget(
                    0,
                    LlmSpendStore.Currency.USD,
                    BigDecimal.TEN,
                    LlmSpendStore.Enforcement.BLOCK,
                    List.of(),
                    LlmSpendStore.Period.WEEK,
                    "Pacific/Chatham");
            var userBudget = new LlmSpendStore.ScopedBudget(
                    0,
                    LlmSpendStore.Currency.USD,
                    BigDecimal.TEN,
                    LlmSpendStore.Enforcement.BLOCK,
                    List.of(),
                    LlmSpendStore.Period.MONTH,
                    "Asia/Kathmandu");
            spend.replaceScopedBudget(team, LlmSpendStore.Scope.CALLER, token.jti(), userBudget);
            spend.replaceScopedBudget(team, LlmSpendStore.Scope.MEMBER, team, userBudget);
            spend.replaceScopedBudget(team, LlmSpendStore.Scope.PROVIDER, providerId, providerBudget);
            try (var connection = java.sql.DriverManager.getConnection(
                    url, System.getenv(prefix + "USER"), System.getenv(prefix + "PASSWORD"))) {
                int before = providerAggregates(connection);
                assertThat(before).isPositive();
                spend.replaceScopedBudget(team, LlmSpendStore.Scope.PROVIDER, backgroundProvider, providerBudget);
                assertThat(providerAggregates(connection)).isEqualTo(before);
                if ("POSTGRES".equals(engine))
                    checkPostgresReads(connection, (JdbcLlmRegistry) registry, token.jti(), team);
            }
            spend.createConditionalBudget(
                    team,
                    new LlmQuotaPolicy.Match(null, modelId, null),
                    new LlmSpendStore.ConditionalTerms(
                            LlmSpendStore.Currency.USD, BigDecimal.TEN, LlmSpendStore.Period.DAY, "UTC"));
            var claims = new TokenClaims(
                    owner.id(), token.jti(), "api", token.permissions(), token.teams(), true, false, now, now + 3600);
            var firstLoader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            var secondLoader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(second.stores());
            var firstGeneration = firstLoader.load();
            var secondGeneration = secondLoader.load();
            assertThat(firstGeneration.routes().healthTargets())
                    .anyMatch(target -> target.modelId().equals(backgroundModel));
            assertThat(firstGeneration.authentication().apiToken(claims, now, false))
                    .isEqualTo(token);
            assertThat(firstGeneration.routes().resolve(token.jti(), team, "chat"))
                    .hasSize(1);
            assertThat(firstGeneration.sameData(secondGeneration)).isTrue();
            var sessions = stores.require(SessionTokenStore.class);
            String sessionId = UUID.randomUUID().toString();
            assertThat(sessions.createForUserVersion(
                            new SessionTokenRecord(sessionId, owner.id(), now, now + 3600, 0), owner.version()))
                    .isTrue();
            var afterLogin = secondLoader.load();
            assertThat(firstGeneration.sameData(afterLogin)).isFalse();
            JdbcLlmCompositeSnapshotLoader.Snapshot.preparePublication(firstGeneration, afterLogin);
            assertThat(firstGeneration.samePolicyGeneration(afterLogin)).isTrue();
            assertThat(sessions.revoke(sessionId, owner.id(), now + 1)).isTrue();
            var afterLogout = secondLoader.load();
            JdbcLlmCompositeSnapshotLoader.Snapshot.preparePublication(afterLogin, afterLogout);
            assertThat(afterLogin.samePolicyGeneration(afterLogout)).isFalse();
            assertThat(firstGeneration
                            .quotas()
                            .limits()
                            .get(new JdbcLlmQuotaSnapshot.Key(team, LlmQuotaStore.Scope.MODEL, modelId))
                            .limits()
                            .rpm())
                    .isEqualTo(3L);

            var usage = (JdbcLlmUsageStore) stores.require(LlmUsageStore.class);
            var usageKey = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            var selectedModel = registry.model(team, modelId).orElseThrow();
            long started = System.currentTimeMillis();
            usage.recordDeferred(
                    usageKey,
                    token.jti(),
                    selectedModel,
                    false,
                    started,
                    1000,
                    false,
                    null,
                    null,
                    new LlmSpendStore.Pricing(1, price),
                    List.of(LlmQuotaStore.Scope.MODEL),
                    List.of(new JdbcLlmQuotaSnapshot.DeferredRate(
                            policy.id(),
                            policy.version(),
                            team,
                            LlmQuotaPolicy.Window.HOUR,
                            LlmQuotaPolicy.Window.HOUR.slot(started))));
            usage.recordDeferred(
                    usageKey,
                    token.jti(),
                    selectedModel,
                    false,
                    started,
                    1000,
                    false,
                    null,
                    null,
                    new LlmSpendStore.Pricing(1, price),
                    List.of(LlmQuotaStore.Scope.MODEL),
                    List.of(new JdbcLlmQuotaSnapshot.DeferredRate(
                            policy.id(),
                            policy.version(),
                            team,
                            LlmQuotaPolicy.Window.HOUR,
                            LlmQuotaPolicy.Window.HOUR.slot(started))));
            usage.finish(usageKey, LlmStreamOutcome.SUCCESS, new LlmUsageStore.Counts(4, 2, null, 6), 10, null);
            var afterReplay = secondLoader.load();
            var persisted = afterReplay
                    .quotas()
                    .limits()
                    .get(new JdbcLlmQuotaSnapshot.Key(team, LlmQuotaStore.Scope.MODEL, modelId));
            assertThat(persisted.requests()).isOne();
            assertThat(persisted.minuteTokens()).isEqualByComparingTo("6");
            assertThat(afterReplay
                            .quotas()
                            .counters()
                            .get(new JdbcLlmQuotaSnapshot.CounterKey(policy.id(), team))
                            .used())
                    .isOne();
            assertThat(afterReplay.budgets().teams().get(team).totals().charged())
                    .isEqualByComparingTo("0.000006");
            var budgetKey = new JdbcLlmBudgetSnapshot.ScopedKey(
                    team, LlmSpendStore.Scope.PROVIDER, icu.funkye.clever.persistence.StableKeyHash.sha256(providerId));
            assertThat(afterReplay.budgets().scoped().get(budgetKey).totals().charged())
                    .isEqualByComparingTo("0.000006");
            var callerKey = new JdbcLlmBudgetSnapshot.ScopedKey(
                    team, LlmSpendStore.Scope.CALLER, icu.funkye.clever.persistence.StableKeyHash.sha256(token.jti()));
            assertThat(afterReplay.budgets().scoped().get(callerKey).totals().charged())
                    .isEqualByComparingTo("0.000006");
            var unusedProvider = new JdbcLlmBudgetSnapshot.ScopedKey(
                    team,
                    LlmSpendStore.Scope.PROVIDER,
                    icu.funkye.clever.persistence.StableKeyHash.sha256(backgroundProvider));
            assertThat(afterReplay
                            .budgets()
                            .scoped()
                            .get(unusedProvider)
                            .totals()
                            .charged())
                    .isEqualByComparingTo("0");
            assertThat(afterReplay
                            .budgets()
                            .conditional()
                            .get(team)
                            .getFirst()
                            .totals()
                            .charged())
                    .isEqualByComparingTo("0.000006");
            assertThat(firstGeneration.sameData(afterReplay)).isFalse();
            JdbcLlmCompositeSnapshotLoader.Snapshot.preparePublication(firstGeneration, afterReplay);
            assertThat(firstGeneration.samePolicyGeneration(afterReplay)).isTrue();

            second.stores().require(LlmRegistry.class).updateProvider(provider, true, "rotated-secret");
            var refreshed = secondLoader.load();
            assertThat(afterReplay.sameData(refreshed)).isFalse();
            JdbcLlmCompositeSnapshotLoader.Snapshot.preparePublication(afterReplay, refreshed);
            assertThat(afterReplay.samePolicyGeneration(refreshed)).isFalse();
            var oldRoute =
                    firstGeneration.routes().resolve(token.jti(), team, "chat").getFirst();
            var freshRoute =
                    refreshed.routes().resolve(token.jti(), team, "chat").getFirst();
            var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            assertThat(firstGeneration.<String>dispatch(
                            token.jti(),
                            oldRoute,
                            null,
                            owner.id(),
                            targets,
                            () -> {},
                            (actual, adapter, endpoint, secret) -> secret))
                    .isEqualTo("old-secret");
            assertThat(refreshed.<String>dispatch(
                            token.jti(),
                            freshRoute,
                            null,
                            owner.id(),
                            targets,
                            () -> {},
                            (actual, adapter, endpoint, secret) -> secret))
                    .isEqualTo("rotated-secret");
            assertThatThrownBy(() -> refreshed.dispatch(
                            token.jti(),
                            oldRoute,
                            null,
                            owner.id(),
                            targets,
                            () -> {},
                            (actual, adapter, endpoint, secret) -> secret))
                    .isInstanceOf(LlmRegistry.Conflict.class);

            second.stores().require(ApiTokenStore.class).revoke(token.jti(), owner.id(), false, now + 1);
            var revoked = firstLoader.load();
            assertThat(revoked.routes().resolve(token.jti(), team, "chat")).isEmpty();
            assertThatThrownBy(() -> revoked.authentication().apiToken(claims, now + 1, false))
                    .isInstanceOf(AuthenticationException.class);
        }
    }

    static CleverConfig config(String url, String user, String password, String dialect) throws Exception {
        var defaults = CleverConfig.fromSystem();
        var components = CleverConfig.class.getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] values = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
            values[i] = switch (components[i].getName()) {
                case "databaseUrl" -> url;
                case "databaseDialect" -> dialect;
                case "databaseUser" -> user;
                case "databasePassword" -> password;
                case "databaseMaxPoolSize" -> 4;
                default -> components[i].getAccessor().invoke(defaults);
            };
        }
        return CleverConfig.class.getDeclaredConstructor(types).newInstance(values);
    }
}

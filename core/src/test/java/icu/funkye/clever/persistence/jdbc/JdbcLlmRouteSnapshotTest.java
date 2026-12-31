package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.llm.LlmHealthPolicy;
import icu.funkye.clever.llm.LlmHealthStore;
import icu.funkye.clever.llm.LlmModelNetworks;
import icu.funkye.clever.llm.LlmPassthroughMatch;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmSpendStore;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcLlmRouteSnapshotTest {
    private static <T> T jdbc(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }

    private static ResultSet rows(List<Object[]> values) {
        var iterator = values.iterator();
        return jdbc(ResultSet.class, new InvocationHandler() {
            Object[] current;

            @Override
            public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
                return switch (method.getName()) {
                    case "next" -> (current = iterator.hasNext() ? iterator.next() : null) != null;
                    case "close" -> null;
                    case "getString", "getLong", "getBigDecimal", "getArray" -> current[(int) args[0] - 1];
                    default -> throw new AssertionError(method);
                };
            }
        });
    }

    // Real SQL is covered by JdbcLlmCompositeSnapshotCrossDatabaseTest. Here we control the
    // PostgreSQL clock and result shapes to exercise statement and resource boundaries.
    private static Connection postgres(
            Connection delegate, java.util.function.BiFunction<String, List<Object>, List<Object[]>> read) {
        return jdbc(Connection.class, (proxy, method, args) -> switch (method.getName()) {
            case "getMetaData" ->
                jdbc(java.sql.DatabaseMetaData.class, (p, m, a) -> {
                    if (m.getName().equals("getDatabaseProductName")) return "PostgreSQL";
                    throw new AssertionError(m);
                });
            case "createStatement" ->
                jdbc(java.sql.Statement.class, (p, m, a) -> switch (m.getName()) {
                    case "executeQuery" -> rows(List.<Object[]>of(new Object[] {3_600_000L}));
                    case "close" -> null;
                    default -> throw new AssertionError(m);
                });
            case "prepareStatement" -> {
                String sql = (String) args[0];
                if (delegate != null && !sql.contains("FROM clever_llm_token_model "))
                    yield delegate.prepareStatement(sql.replace("clock_timestamp()", "CURRENT_TIMESTAMP"));
                var binds = new ArrayList<Object>();
                yield jdbc(PreparedStatement.class, (p, m, a) -> switch (m.getName()) {
                    case "setObject", "setLong" -> {
                        binds.add((int) a[0] - 1, a[1]);
                        yield null;
                    }
                    case "executeQuery" -> {
                        assertThat(sql.chars().filter(ch -> ch == '?').count()).isEqualTo((long) binds.size());
                        yield rows(read.apply(sql, binds));
                    }
                    case "close" -> null;
                    default -> throw new AssertionError(m);
                });
            }
            default -> throw new AssertionError(method);
        });
    }

    @Test
    void postgresScopesAndBindingsAreRecomputedAtTheTeamBatchBoundary() throws Exception {
        var policies = new ArrayList<Object[]>();
        var teams = new ArrayList<String>();
        String key = StableKeyHash.sha256("subject");
        for (int i = 0; i < 257; i++) {
            String team = "team-" + (1000 + i);
            teams.add(team);
            policies.add(new Object[] {
                i == 256 ? "PROVIDER" : "CALLER", 1L, "USD", BigDecimal.TEN, "BLOCK", "", "DAY", "UTC", team, key
            });
        }
        policies.add(
                new Object[] {"MEMBER", 1L, "USD", BigDecimal.TEN, "BLOCK", "", "DAY", "UTC", teams.getFirst(), key});
        var batches = new ArrayList<List<Object>>();
        var connection = postgres(null, (sql, binds) -> {
            if (sql.contains("FROM clever_llm_scoped_budget")) return policies;
            if (!sql.contains("GROUPING SETS")) return List.of();
            batches.add(binds);
            assertThat(binds).startsWith(3_600_000L, 3_600_000L).endsWith("USD", 0L, 86_400_000L);
            var chunk = binds.subList(2, binds.size() - 3);
            if (batches.size() == 1) {
                assertThat(chunk).containsExactlyElementsOf(teams.subList(0, 256));
                assertThat(sql)
                        .contains("GROUPING SETS ((u.caller_id),(u.member_id))")
                        .doesNotContain("u.provider_id");
                return List.of(
                        new Object[] {
                            "USD",
                            teams.getFirst(),
                            "CALLER",
                            "subject",
                            BigDecimal.ONE,
                            BigDecimal.ZERO,
                            BigDecimal.ZERO
                        },
                        new Object[] {
                            "USD",
                            teams.getFirst(),
                            "MEMBER",
                            "subject",
                            BigDecimal.TEN,
                            BigDecimal.ZERO,
                            BigDecimal.ZERO
                        });
            }
            assertThat(chunk).containsExactly(teams.getLast());
            assertThat(sql).contains("GROUPING SETS ((u.provider_id))").doesNotContain("u.caller_id", "u.member_id");
            return List.<Object[]>of(new Object[] {
                "USD", teams.getLast(), "PROVIDER", "subject", BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ZERO
            });
        });
        var snapshot = JdbcLlmBudgetSnapshot.load(connection);
        assertThat(batches).hasSize(2);
        assertThat(snapshot.scoped()).hasSize(258);
        var caller = new JdbcLlmBudgetSnapshot.ScopedKey(teams.getFirst(), LlmSpendStore.Scope.CALLER, key);
        var member = new JdbcLlmBudgetSnapshot.ScopedKey(teams.getFirst(), LlmSpendStore.Scope.MEMBER, key);
        var provider = new JdbcLlmBudgetSnapshot.ScopedKey(teams.getLast(), LlmSpendStore.Scope.PROVIDER, key);
        assertThat(snapshot.scoped().get(caller).totals().estimated()).isEqualByComparingTo("1");
        assertThat(snapshot.members().get(member).estimated()).isEqualByComparingTo("10");
        assertThat(snapshot.scoped().get(provider).totals().held()).isEqualByComparingTo("1");
    }

    @Test
    void loadsAllTeamMountsInOneQueryWithoutSharingARegistration() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        try (var db = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
            var teams = new java.util.ArrayList<String>();
            for (int i = 0; i < 3; i++) {
                String team =
                        identities.createTeam("team-" + i, "", null, List.of()).id();
                teams.add(team);
                String provider = "provider-" + i;
                registry.createProvider(
                        new LlmRegistry.Provider(
                                provider, team, "provider", "https://example.invalid/v1", "openai", true, false, 0),
                        null);
                registry.createModel(mount("mount-" + i, team, provider, "/same"));
            }
            try (var c = db.getConnection();
                    var sql = c.createStatement()) {
                assertThat(sql.executeUpdate("UPDATE clever_llm_model SET enabled=FALSE WHERE id='mount-2'"))
                        .isOne();
                sql.execute("SET QUERY_STATISTICS TRUE");
                var snapshot = JdbcLlmRouteSnapshot.load(c, registry);
                assertThat(snapshot.passthroughMount(teams.get(0), null, "/same")
                                .id())
                        .isEqualTo("mount-0");
                assertThat(snapshot.passthroughMount(teams.get(1), null, "/same")
                                .id())
                        .isEqualTo("mount-1");
                assertThat(snapshot.passthroughMount(teams.get(2), null, "/same"))
                        .isNull();
                try (var rows = sql.executeQuery(
                        """
                        SELECT SUM(execution_count) FROM information_schema.query_statistics
                        WHERE LOWER(sql_statement) LIKE 'select%passthrough_match%'
                        """)) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong(1))
                            .as("mount reads across all three teams")
                            .isOne();
                }
            }
        }
    }

    @Test
    void snapshotQueriesScaleWithBatchesAndRetainPerTokenGrants() throws Exception {
        var cfg = new HikariConfig();
        cfg.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        cfg.setUsername("sa");
        try (var db = new HikariDataSource(cfg)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var user = identities.createUser("batch-owner", null, null, "hash", false, List.of());
            var team = identities.createTeam("bulk", "", user.id(), List.of()).id();
            var registry = new JdbcLlmRegistry(
                    db,
                    SecretCipher.fromBase64(
                            Optional.of(java.util.Base64.getEncoder().encodeToString(new byte[32]))));
            var ids = new java.util.LinkedHashSet<String>();
            for (int i = 0; i < 20; i++) {
                ids.add("model-" + i);
                registry.createProvider(
                        new LlmRegistry.Provider(
                                "provider-" + i,
                                team,
                                "primary-" + i,
                                "https://example.com/v1",
                                "openai",
                                true,
                                true,
                                0),
                        "test-secret-" + i);
                registry.createModel(
                        new LlmRegistry.Model("model-" + i, team, "alias-" + i, "provider-" + i, "upstream", true, 0));
            }
            long now = Instant.now().getEpochSecond();
            for (int i = 0; i < 9; i++) {
                var token = new ApiTokenRecord(
                        "key-" + i,
                        user.id(),
                        "caller-" + i,
                        Set.of("llm.invoke"),
                        Set.of(team),
                        false,
                        now,
                        now + 3600,
                        null);
                registry.issue(token, i == 1 ? Set.of("model-0") : ids);
            }
            try (var c = db.getConnection();
                    var sql = c.createStatement()) {
                sql.executeUpdate("UPDATE clever_api_token SET suspended=TRUE WHERE jti='key-2'");
                sql.executeUpdate("UPDATE clever_api_token SET revoked_at=1 WHERE jti='key-3'");
                sql.executeUpdate("UPDATE clever_api_token SET expires_at=1 WHERE jti='key-4'");
                sql.execute("SET QUERY_STATISTICS TRUE");
                var snap = JdbcLlmRouteSnapshot.load(c, registry);
                assertThat(snap.exact("key-0", team, "alias-11")).hasSize(1);
                assertThat(snap.exact("key-1", team, "alias-0")).hasSize(1);
                assertThat(snap.exact("key-1", team, "alias-11")).isEmpty();
                assertThat(snap.policy("key-1", team, "alias-11")).isNull();
                assertThat(snap.model("key-1", team, "model-11")).isNull();
                for (int i = 2; i <= 4; i++)
                    assertThat(snap.exact("key-" + i, team, "alias-0")).isEmpty();
                try (var r = sql.executeQuery(
                        "SELECT SUM(execution_count) FROM information_schema.query_statistics WHERE LOWER(sql_statement) LIKE 'select%'")) {
                    r.next();
                    assertThat(r.getLong(1))
                            .as("bounded snapshot SELECTs for shared grants")
                            .isBetween(1L, 18L);
                }
                assertThat(snap.exact("key-0", team, "alias-0").getFirst())
                        .isSameAs(snap.exact("key-1", team, "alias-0").getFirst());
                try (var q = sql.executeQuery(
                        "SELECT sql_statement FROM information_schema.query_statistics WHERE LOWER(sql_statement) LIKE 'select%clever_llm_token_model %'")) {
                    assertThat(q.next()).isTrue();
                    assertThat(q.getString(1).toLowerCase(java.util.Locale.ROOT))
                            .as("model data read once per model, never joined into each grant")
                            .doesNotContain("join clever_llm_model ");
                }
                var freed = new java.util.concurrent.atomic.AtomicBoolean();
                var models = jdbc(java.sql.Array.class, (p, method, args) -> switch (method.getName()) {
                    case "getArray" -> new String[] {"model-0", "MODEL-1", "model-11"};
                    case "free" -> {
                        freed.set(true);
                        yield null;
                    }
                    default -> throw new AssertionError(method);
                });
                var grouped = JdbcLlmRouteSnapshot.load(
                        postgres(c, (query, binds) -> {
                            assertThat(query).contains("array_agg(g.model_id)", "GROUP BY");
                            return List.of(
                                    new Object[] {"key-0", team, models, "key-0"},
                                    new Object[] {"KEY-1", team, null, "key-1"});
                        }),
                        registry);
                assertThat(freed).isTrue();
                assertThat(grouped.discover("key-0", team))
                        .extracting(alias -> alias.name())
                        .containsExactly("alias-0", "alias-11");
                assertThat(grouped.discover("KEY-1", team)).isEmpty();
                freed.set(false);
                var broken = jdbc(java.sql.Array.class, (p, method, args) -> switch (method.getName()) {
                    case "getArray" -> throw new java.sql.SQLException("unreadable grant batch");
                    case "free" -> {
                        freed.set(true);
                        yield null;
                    }
                    default -> throw new AssertionError(method);
                });
                var failed =
                        postgres(c, (query, binds) -> List.<Object[]>of(new Object[] {"key-0", team, broken, "key-0"}));
                assertThatThrownBy(() -> JdbcLlmRouteSnapshot.load(failed, registry))
                        .isInstanceOf(java.sql.SQLException.class)
                        .hasMessage("unreadable grant batch");
                assertThat(freed).isTrue();
                assertThat(grouped.discover("key-0", team)).hasSize(2);
                var protectedRoute = snap.exact("key-0", team, "alias-11").getFirst();
                assertThatThrownBy(() -> snap.budgetModel("key-1", protectedRoute, null, user.id()))
                        .isInstanceOf(LlmRegistry.Conflict.class);
                assertThat(snap.policyForRoute(protectedRoute)).isSameAs(snap.policy("key-0", team, "alias-11"));
                assertThatThrownBy(() -> snap.policyForRoute(new LlmRegistry.Route(
                                "wrong-team",
                                "alias-11",
                                "model-11",
                                1,
                                "provider-11",
                                1,
                                "https://example.com/v1",
                                0,
                                "openai")))
                        .isInstanceOf(LlmRegistry.Conflict.class);
                assertThatThrownBy(() -> snap.policyForRoute(new LlmRegistry.Route(
                                team,
                                "wrong-alias",
                                "model-11",
                                1,
                                "provider-11",
                                1,
                                "https://example.com/v1",
                                0,
                                "openai")))
                        .isInstanceOf(LlmRegistry.Conflict.class);
                assertThat(snap.discover("key-1", team)).hasSize(1);
                assertThat(snap.discover("key-1", "wrong-team")).isEmpty();
                sql.executeUpdate("DELETE FROM clever_llm_token_model WHERE token_id='key-0' AND model_id='model-0'");
                var next = JdbcLlmRouteSnapshot.load(c, registry);
                assertThat(next.sameData(snap)).isFalse();
                assertThat(next.exact("key-0", team, "alias-0")).isEmpty();
                assertThat(next.exact("key-1", team, "alias-0")).hasSize(1);
                sql.executeUpdate("UPDATE clever_llm_model SET chat_guardrails='invalid' WHERE id='model-11'");
                assertThatThrownBy(() -> JdbcLlmRouteSnapshot.load(c, registry))
                        .isInstanceOf(java.sql.SQLException.class)
                        .hasMessage("Invalid stored Chat policy");
                assertThat(next.exact("key-0", team, "alias-11")).hasSize(1);
                assertThat(snap.exact("key-0", team, "alias-0")).hasSize(1);
            }
        }
    }

    @Test
    void registrationIndexRequiresExactIdentifiersWhenDatabaseIgnoresCase() throws Exception {
        var cfg = new HikariConfig();
        cfg.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;IGNORECASE=TRUE");
        cfg.setUsername("sa");
        try (var db = new HikariDataSource(cfg)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("exact-grant", null, null, "hash", false, List.of());
            String team = "exact-team";
            try (var conn = db.getConnection();
                    var st = conn.createStatement()) {
                st.executeUpdate(
                        "INSERT INTO clever_team(id,name,created_at,updated_at,version) VALUES('exact-team','exact-team',1,1,1)");
                st.executeUpdate("INSERT INTO clever_team_member(team_id,user_id,created_at) VALUES('exact-team','"
                        + owner.id() + "',1)");
            }
            var registry = new JdbcLlmRegistry(
                    db,
                    SecretCipher.fromBase64(
                            Optional.of(java.util.Base64.getEncoder().encodeToString(new byte[32]))));
            registry.createProvider(
                    new LlmRegistry.Provider("p", team, "primary", "https://example.com/v1", "openai", true, true, 0),
                    "test-secret");
            registry.createModel(new LlmRegistry.Model("model", team, "alias", "p", "upstream", true, 0));
            long now = Instant.now().getEpochSecond();
            registry.issue(
                    new ApiTokenRecord(
                            "caller",
                            owner.id(),
                            "name",
                            Set.of("llm.invoke"),
                            Set.of(team),
                            false,
                            now,
                            now + 3600,
                            null),
                    Set.of("model"));
            try (var c = db.getConnection();
                    var sql = c.createStatement()) {
                var first = JdbcLlmRouteSnapshot.load(c, registry);
                assertThat(first.discover("caller", team)).hasSize(1);
                String upper = team.toUpperCase(java.util.Locale.ROOT);
                // Insert the actual spellings. In-place case-only updates can leave an H2 index
                // returning its original spelling for a covering read.
                sql.executeUpdate("DELETE FROM clever_llm_token_model");
                sql.executeUpdate(
                        "INSERT INTO clever_llm_model(id,team_id,name,provider_id,provider_model,enabled,version) VALUES('other','EXACT-TEAM','alt','p','upstream',TRUE,0)");
                try (var insert = c.prepareStatement(
                        "INSERT INTO clever_llm_token_model(token_id,model_id,team_id) VALUES(?,?,?)")) {
                    for (var grant : List.of(
                            List.of("CALLER", "model", team),
                            List.of("caller", "MODEL", team),
                            List.of("caller", "model", upper),
                            List.of("caller", "other", upper))) {
                        insert.setString(1, grant.get(0));
                        insert.setString(2, grant.get(1));
                        insert.setString(3, grant.get(2));
                        assertThat(insert.executeUpdate()).isOne();
                        try (var r = sql.executeQuery("SELECT token_id,model_id,team_id FROM clever_llm_token_model")) {
                            assertThat(r.next()).isTrue();
                            assertThat(List.of(r.getString(1), r.getString(2), r.getString(3)))
                                    .isEqualTo(grant);
                        }
                        var changed = JdbcLlmRouteSnapshot.load(c, registry);
                        assertThat(changed.discover("caller", team)).isEmpty();
                        assertThat(changed.discover("CALLER", team)).isEmpty();
                        assertThat(changed.discover("caller", upper)).isEmpty();
                        sql.executeUpdate("DELETE FROM clever_llm_token_model");
                    }
                }
                assertThat(first.discover("caller", team)).hasSize(1);
            }
        }
    }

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
                connection.setAutoCommit(false);
                var authentication = new JdbcAuthenticationSnapshotLoader(db).load(connection);
                var original = JdbcLlmRouteSnapshot.load(connection, registry);
                try (var writer = db.getConnection();
                        var update =
                                writer.prepareStatement("UPDATE clever_llm_provider SET secret_enc=? WHERE id=?")) {
                    update.setString(1, cipher.encrypt("intervening-secret"));
                    update.setString(2, provider.id());
                    assertThat(update.executeUpdate()).isOne();
                }
                snapshot = JdbcLlmRouteSnapshot.load(connection, registry);
                assertThat(original.sameData(snapshot)).isFalse();
                var previousRoute = original.resolve("caller", team, "chat").getFirst();
                assertThat(original.<String>dispatch(
                                "caller",
                                previousRoute,
                                null,
                                owner.id(),
                                new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                                () -> {},
                                (actual, adapter, endpoint, secret) -> secret))
                        .isEqualTo("provider-secret");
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
                    .isEqualTo("intervening-secret");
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

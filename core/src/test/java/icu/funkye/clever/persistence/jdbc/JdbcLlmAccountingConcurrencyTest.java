package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.llm.LlmBudgetTags;
import icu.funkye.clever.llm.LlmQuotaPolicy;
import icu.funkye.clever.llm.LlmQuotaStore;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmRoutingSignal;
import icu.funkye.clever.llm.LlmSpendStore;
import icu.funkye.clever.llm.LlmUsageStore;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.UPSTREAM_ERROR;
import static icu.funkye.clever.persistence.jdbc.JdbcLlmSpendStore.statement;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class JdbcLlmAccountingConcurrencyTest {
    @Test
    void h2() throws Exception {
        run(
                StandardDatabaseDialect.H2,
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE",
                "sa",
                "");
    }

    @Test
    void callerLookupUsesTheWholeTeamCurrencyWindowToChooseItsPlan() throws Exception {
        var usd = LlmSpendStore.Currency.USD;
        var window = new LlmSpendStore.Window(10, 20);
        var caller = LlmSpendStore.Scope.CALLER;
        try (var c = java.sql.DriverManager.getConnection("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL");
                var s = c.createStatement()) {
            s.execute("CREATE TABLE clever_llm_spend(team_id VARCHAR, currency VARCHAR, admitted_ms BIGINT)");
            s.execute("INSERT INTO clever_llm_spend SELECT 'a','USD',10 FROM SYSTEM_RANGE(1,2048)");
            s.execute("INSERT INTO clever_llm_spend VALUES ('b','USD',10),('a','CNY',10),('a','USD',9),('a','USD',20)");
            assertThat(JdbcLlmSpendStore.useCallerLookup(c, "PostgreSQL", caller, "a", usd, window))
                    .isTrue();
            assertThat(JdbcLlmSpendStore.useCallerLookup(
                            c, "PostgreSQL", LlmSpendStore.Scope.PROVIDER, "a", usd, window))
                    .isFalse();
            assertThat(JdbcLlmSpendStore.useCallerLookup(c, "MySQL", caller, "a", usd, window))
                    .isFalse();
            s.execute("INSERT INTO clever_llm_spend VALUES ('a','USD',19)");
            assertThat(JdbcLlmSpendStore.useCallerLookup(c, "PostgreSQL", caller, "a", usd, window))
                    .isFalse();
        }
    }

    @Test
    void postgres() throws Exception {
        external(StandardDatabaseDialect.POSTGRESQL, "POSTGRES");
    }

    @Test
    void mysql() throws Exception {
        external(StandardDatabaseDialect.MYSQL, "MYSQL");
    }

    private static void mixedMembersDuringAdminRemoval(DataSource db) throws Exception {
        var identities = new JdbcIdentityStore(db);
        identities.ensureBuiltInRoles();
        var ids = new ArrayList<String>();
        for (int i = 0; i < 3; i++) {
            var user = identities.createUser("mixed-" + UUID.randomUUID(), null, null, "hash", false, List.of());
            ids.add(user.id());
        }
        ids.sort(String::compareTo);
        String admin = ids.get(0), newcomer = ids.get(1), backup = ids.get(2);
        String team = identities
                .createTeam(
                        "mixed-" + UUID.randomUUID(),
                        "",
                        admin,
                        List.of(new icu.funkye.clever.auth.MemberSeed(backup, "team_admin")))
                .id();
        // The lower ID is already a member. Its duplicate INSERT rolls back to a savepoint
        // before the new member's FK can take a key-share lock on the team.
        var batch = List.of(
                new icu.funkye.clever.auth.MemberSeed(newcomer, "developer"),
                new icu.funkye.clever.auth.MemberSeed(admin, "viewer"));
        var lockedMember = new CountDownLatch(1);
        var removing = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var writer = new JdbcIdentityStore(wrap(db, (sql, phase) -> {
            if (phase.equals("after") && sql.contains("FROM clever_team_member") && sql.contains("FOR UPDATE")) {
                lockedMember.countDown();
                await(resume);
            }
        }));
        var remover = new JdbcIdentityStore(wrap(db, (sql, phase) -> {
            if (phase.equals("before") && sql.contains("FROM clever_team WHERE id=? FOR UPDATE")) removing.countDown();
        }));
        try (var pool = Executors.newFixedThreadPool(2)) {
            var added = pool.submit(() -> writer.addTeamMembers(team, batch));
            try {
                await(lockedMember);
                // Probe before the remover starts so only the additive transaction can block NOWAIT.
                assertLocked(db, "SELECT id FROM clever_team WHERE id=? FOR UPDATE NOWAIT", team);
                var removed = pool.submit(() -> remover.removeTeamMemberPreservingAdmin(team, admin));
                await(removing);
                resume.countDown();
                assertThat(added.get(10, TimeUnit.SECONDS))
                        .extracting(member -> member.userId() + ":" + member.role())
                        .containsExactlyInAnyOrder(admin + ":team_admin", newcomer + ":developer");
                assertThat(removed.get(10, TimeUnit.SECONDS)).isTrue();
            } finally {
                resume.countDown();
            }
        }
        assertThat(identities.listTeamMembers(team))
                .extracting(member -> member.userId() + ":" + member.role())
                .containsExactlyInAnyOrder(backup + ":team_admin", newcomer + ":developer");
    }

    private static void registryWriteDuringDirectAdmission(DataSource db, boolean grant) throws Exception {
        var team = new JdbcIdentityStore(db)
                .createTeam("routed-" + UUID.randomUUID(), "", null, List.of())
                .id();
        var cipher = SecretCipher.fromBase64(Optional.empty());
        var catalog = new JdbcLlmRegistry(db, cipher);
        var model = transientModel(team);
        String candidate = UUID.randomUUID().toString();
        String provider = UUID.randomUUID().toString();
        if (grant) {
            catalog.createProvider(
                    new LlmRegistry.Provider(
                            provider,
                            LlmRegistry.PLATFORM,
                            "p-" + provider,
                            "https://example.invalid/v1",
                            "openai",
                            true,
                            false,
                            0),
                    null);
            catalog.createModel(new LlmRegistry.Model(
                    candidate, LlmRegistry.PLATFORM, "m-" + candidate, provider, "wire", true, 0));
            assertThatThrownBy(() -> catalog.grantModel(candidate, LlmRegistry.PLATFORM))
                    .isInstanceOf(java.util.NoSuchElementException.class);
        }
        var policy = new JdbcLlmQuotaPolicies(db)
                .create(
                        team,
                        LlmQuotaPolicy.fromJson(
                                """
                {"name":"routed","group_by":"team","window":"day","max_requests":3}
                """));
        var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        // The direct API serializes enabled rate policies on the scope, then reserves spend on the team.
        var scopeHeld = new CountDownLatch(1);
        var registryAtScope = new CountDownLatch(1);
        var usage = new JdbcLlmUsageStore(wrap(db, (sql, phase) -> {
            if (phase.equals("after") && sql.contains("FROM clever_llm_scope") && sql.contains("FOR UPDATE")) {
                scopeHeld.countDown();
                await(registryAtScope);
            }
        }));
        var writer = new JdbcLlmRegistry(
                wrap(db, (sql, phase) -> {
                    if (phase.equals("before")
                            && (sql.stripLeading().startsWith("INSERT INTO clever_llm_scope")
                                    || sql.stripLeading()
                                            .startsWith(
                                                    grant
                                                            ? "INSERT INTO clever_llm_model"
                                                            : "INSERT INTO clever_llm_provider"))) {
                        registryAtScope.countDown();
                    }
                }),
                cipher);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var admission = executor.submit(() -> usage.beginRoutedAdmission(
                    key, "caller", model, false, System.currentTimeMillis(), 60_000, false, null, null));
            try {
                await(scopeHeld);
                var registration = executor.submit(() -> {
                    if (grant) writer.grantModel(candidate, team);
                    else
                        writer.createProvider(
                                new LlmRegistry.Provider(
                                        provider,
                                        team,
                                        "p-" + provider,
                                        "https://example.invalid/v1",
                                        "openai",
                                        true,
                                        false,
                                        0),
                                null);
                    return true;
                });
                assertThat(admission.get(12, TimeUnit.SECONDS).admitted()).isTrue();
                assertThat(registration.get(12, TimeUnit.SECONDS)).isTrue();
            } finally {
                registryAtScope.countDown();
            }
        }
        assertRows(db, "clever_llm_usage", "request_id", key.requestId(), 1);
        assertRows(db, "clever_llm_rate_counter", "policy_id", policy.id(), 1);
        if (grant)
            assertThat(catalog.models(team, "", 10))
                    .extracting(LlmRegistry.Model::catalogModelId)
                    .containsExactly(candidate);
        else assertThat(catalog.provider(team, provider)).isPresent();
    }

    private static void policyDuringDeferredBatch(DataSource db, boolean delete) throws Exception {
        String team = new JdbcIdentityStore(db)
                .createTeam("batch-rate-" + UUID.randomUUID(), "", null, List.of())
                .id();
        var policy = new JdbcLlmQuotaPolicies(db)
                .create(
                        team,
                        LlmQuotaPolicy.fromJson(
                                """
                                {"name":"batch","window":"day","max_requests":5}
                                """));
        var replacement = LlmQuotaPolicy.fromJson(
                """
                {"name":"batch","window":"hour","max_requests":5}
                """);
        var usd = LlmSpendStore.Currency.USD;
        var price = new LlmSpendStore.Pricing(
                1, new LlmSpendStore.Price(usd, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
        // An active team budget is required for PostgreSQL to commit the batch without fallback.
        new JdbcLlmUsageStore(db).spend().replaceBudget(team, new LlmSpendStore.Budget(0, usd, BigDecimal.TEN));
        long started;
        try (var c = db.getConnection()) {
            started = JdbcLlmQuotaStore.now(c);
        }
        var window = policy.definition().window();
        var rate = new JdbcLlmQuotaSnapshot.DeferredRate(
                policy.id(), policy.version(), team, window, window.slot(started));
        var receipt = new icu.funkye.clever.llm.LlmUsageEvent.AttemptCompleted(
                new LlmUsageStore.Key(UUID.randomUUID().toString(), 1),
                "caller",
                transientModel(team),
                false,
                started,
                60_000,
                false,
                null,
                null,
                price,
                List.of(),
                List.of(rate),
                SUCCESS,
                new LlmUsageStore.Counts(8, 3, 2L, 11),
                null,
                25,
                4L,
                false,
                false);
        assertThat(JdbcLlmUsageStore.batchable(receipt)).isTrue();

        // The editor owns the scope. If the batch already owns the policy at INSERT, the usage FK closes the cycle.
        var writerReady = new CountDownLatch(1);
        var batchAtScope = new CountDownLatch(1);
        String mutation = delete ? "DELETE FROM clever_llm_rate_policy" : "UPDATE clever_llm_rate_policy";
        var policies = new JdbcLlmQuotaPolicies(wrap(db, (sql, phase) -> {
            if (phase.equals("before") && sql.stripLeading().startsWith(mutation)) {
                writerReady.countDown();
                await(batchAtScope);
            }
        }));
        var usage = new JdbcLlmUsageStore(wrap(db, (sql, phase) -> {
            if (phase.equals("before") && sql.startsWith(JdbcLlmUsageStore.USAGE_COLUMNS)) batchAtScope.countDown();
        }));
        try (var pool = Executors.newFixedThreadPool(2)) {
            var writer = pool.submit(() -> {
                if (delete) policies.delete(team, policy.id(), policy.version());
                else policies.replace(team, policy.id(), policy.version(), replacement);
                return true;
            });
            try {
                await(writerReady);
                var batch = pool.submit(() -> usage.recordBatch(List.of(receipt)));
                assertThat(writer.get(10, TimeUnit.SECONDS)).isTrue();
                assertThat(batch.get(10, TimeUnit.SECONDS)).isTrue();
            } finally {
                batchAtScope.countDown();
            }
        }
        assertRows(db, "clever_llm_usage", "request_id", receipt.requestId(), 1);
        assertRows(db, "clever_llm_spend", "request_id", receipt.requestId(), 1);
        assertRows(db, "clever_llm_rate_counter", "policy_id", policy.id(), 0);
        assertRows(db, "clever_llm_rate_policy", "id", policy.id(), delete ? 0 : 1);
    }

    private static void policyDuringDeferredRate(DataSource db, boolean delete) throws Exception {
        var team = new JdbcIdentityStore(db)
                .createTeam("rate-race-" + UUID.randomUUID(), "", null, List.of())
                .id();
        var policy = new JdbcLlmQuotaPolicies(db)
                .create(
                        team,
                        LlmQuotaPolicy.fromJson(
                                """
                        {"name":"rate-race","window":"day","max_requests":5}
                        """));
        var replacement = LlmQuotaPolicy.fromJson(
                """
                {"name":"rate-race","window":"hour","max_requests":5}
                """);
        var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        var window = policy.definition().window();
        long started;
        try (var c = db.getConnection()) {
            started = JdbcLlmQuotaStore.now(c);
        }
        var rate = new JdbcLlmQuotaSnapshot.DeferredRate(
                policy.id(), policy.version(), team, window, window.slot(started));

        // Pause the writer after it locks the scope but before it changes the policy.
        // A replay must reach the scope before it locks the policy. The usage FK also takes this lock.
        var writerReady = new CountDownLatch(1);
        var replayAtScope = new CountDownLatch(1);
        String mutation = delete ? "DELETE FROM clever_llm_rate_policy" : "UPDATE clever_llm_rate_policy";
        var policies = new JdbcLlmQuotaPolicies(wrap(db, (sql, phase) -> {
            if (phase.equals("before") && sql.stripLeading().startsWith(mutation)) {
                writerReady.countDown();
                await(replayAtScope);
            }
        }));
        var usage = new JdbcLlmUsageStore(wrap(db, (sql, phase) -> {
            if (!phase.equals("before")) return;
            if (sql.startsWith(JdbcLlmUsageStore.USAGE_COLUMNS)
                    || (sql.contains("clever_llm_scope")
                            && (sql.contains("FOR UPDATE")
                                    || sql.contains("FOR SHARE")
                                    || sql.contains("LOCK IN SHARE MODE")))) replayAtScope.countDown();
        }));
        try (var pool = Executors.newFixedThreadPool(2)) {
            var writer = pool.submit(() -> {
                if (delete) policies.delete(team, policy.id(), policy.version());
                else policies.replace(team, policy.id(), policy.version(), replacement);
                return true;
            });
            try {
                await(writerReady);
                var replay = pool.submit(() -> {
                    usage.recordDeferred(
                            key,
                            "caller",
                            transientModel(team),
                            false,
                            started,
                            60_000,
                            false,
                            null,
                            null,
                            null,
                            List.of(),
                            List.of(rate));
                    return true;
                });
                assertThat(writer.get(10, TimeUnit.SECONDS)).isTrue();
                assertThat(replay.get(10, TimeUnit.SECONDS)).isTrue();
            } finally {
                replayAtScope.countDown();
            }
        }
        assertRows(db, "clever_llm_usage", "request_id", key.requestId(), 1);
        assertRows(db, "clever_llm_rate_counter", "policy_id", policy.id(), 0);
        assertRows(db, "clever_llm_rate_policy", "id", policy.id(), delete ? 0 : 1);
        if (!delete) assertThat(policies.get(team, policy.id()).definition()).isEqualTo(replacement);
    }

    private static void quotaDuringDeferredQuote(DataSource db) throws Exception {
        String team = new JdbcIdentityStore(db)
                .createTeam("quota-race-" + UUID.randomUUID(), "", null, List.of())
                .id();
        String provider = UUID.randomUUID().toString();
        var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        registry.createProvider(
                new LlmRegistry.Provider(provider, team, "p", "https://example.invalid/v1", "openai", true, false, 0),
                null);
        var model = new LlmRegistry.Model(UUID.randomUUID().toString(), team, "chat", provider, "vendor", true, 0);
        registry.createModel(model);
        var scope = LlmQuotaStore.Scope.MODEL;
        var quota = new JdbcLlmQuotaStore(db);
        var first = quota.replace(team, scope, model.id(), 0, new LlmQuotaStore.Limits(10L, null, null, null));
        var limits = new LlmQuotaStore.Limits(20L, null, null, null);
        var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        var price = new LlmSpendStore.Pricing(
                1,
                new LlmSpendStore.Price(
                        LlmSpendStore.Currency.USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));

        // The replay has already updated the model quota and will next invalidate the team's budget.
        // A concurrent quota edit must not hold the team row while waiting for the same quota.
        var reserved = new CountDownLatch(1);
        var editing = new CountDownLatch(1);
        var usage = new JdbcLlmUsageStore(wrap(db, (sql, phase) -> {
            if (phase.equals("after") && sql.startsWith(JdbcLlmUsageStore.USAGE_COLUMNS)) {
                reserved.countDown();
                await(editing);
            }
        }));
        var writer = new JdbcLlmQuotaStore(wrap(db, (sql, phase) -> {
            if (phase.equals("before") && sql.startsWith("UPDATE clever_llm_quota SET rpm=")) editing.countDown();
        }));
        try (var pool = Executors.newFixedThreadPool(2)) {
            var replay = pool.submit(() -> {
                record(usage, key, model, System.currentTimeMillis(), price);
                return true;
            });
            try {
                await(reserved);
                var edit = pool.submit(() -> writer.replace(team, scope, model.id(), first.version(), limits));
                assertThat(edit.get(10, TimeUnit.SECONDS).version()).isEqualTo(first.version() + 1);
                assertThat(replay.get(10, TimeUnit.SECONDS)).isTrue();
            } finally {
                editing.countDown();
            }
        }
        assertThat(quota.get(team, scope, model.id()).limits()).isEqualTo(limits);
        assertRows(db, "clever_llm_usage", "request_id", key.requestId(), 1);
        assertRows(db, "clever_llm_spend", "request_id", key.requestId(), 1);
    }

    private static void concurrentScopeInitialization(DataSource db, boolean removed) throws Exception {
        String team = new JdbcIdentityStore(db)
                .createTeam("scope-race-" + UUID.randomUUID(), "", null, List.of())
                .id();
        var peerCreated = new java.util.concurrent.atomic.AtomicBoolean();
        var checked = new java.util.concurrent.atomic.AtomicBoolean();
        var policies = new JdbcLlmQuotaPolicies(wrap(db, (sql, phase) -> {
            if (!phase.equals("before")) return;
            try {
                if (sql.startsWith("SELECT id FROM clever_team WHERE id=? FOR UPDATE")
                        && peerCreated.compareAndSet(false, true)) {
                    try (var peer = db.getConnection()) {
                        JdbcLlmRegistry.ensureTeamScope(peer, team);
                    }
                } else if (removed && peerCreated.get() && sql.contains("FROM clever_llm_scope s")) {
                    try (var peer = db.getConnection();
                            var delete = statement(peer, "DELETE FROM clever_llm_scope WHERE id=?", team)) {
                        assertThat(delete.executeUpdate()).isOne();
                    }
                } else if (sql.stripLeading().startsWith("INSERT INTO clever_llm_rate_policy")) {
                    try (var peer = db.getConnection();
                            var lock =
                                    statement(peer, "SELECT id FROM clever_team WHERE id=? FOR UPDATE NOWAIT", team);
                            var rows = lock.executeQuery()) {
                        assertThat(rows.next()).isTrue();
                        checked.set(true);
                    }
                }
            } catch (java.sql.SQLException e) {
                throw new AssertionError("A competing scope creator must not leave the parent locked", e);
            }
        }));
        var definition = LlmQuotaPolicy.fromJson(
                """
                {"name":"initialization-race","window":"hour","max_requests":5}
                """);
        if (removed) {
            assertThatThrownBy(() -> policies.create(team, definition))
                    .isInstanceOf(java.util.NoSuchElementException.class);
            assertRows(db, "clever_llm_rate_policy", "team_id", team, 0);
        } else {
            var policy = policies.create(team, definition);
            assertThat(policies.get(team, policy.id())).isEqualTo(policy);
        }
        assertThat(peerCreated).isTrue();
        assertThat(checked.get()).isEqualTo(!removed);
    }

    private static void policyDuringDeferredQuote(DataSource db) throws Exception {
        String team = new JdbcIdentityStore(db)
                .createTeam("quote-race-" + UUID.randomUUID(), "", null, List.of())
                .id();
        try (var c = db.getConnection()) {
            JdbcLlmRegistry.ensureTeamScope(c, team);
        }
        var model = transientModel(team);
        var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        var usd = LlmSpendStore.Currency.USD;
        var price = new LlmSpendStore.Pricing(
                1, new LlmSpendStore.Price(usd, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
        var definition = new LlmQuotaPolicy.Definition(
                "quote-race",
                true,
                new LlmQuotaPolicy.Match(null, null, null),
                LlmQuotaPolicy.Group.TEAM,
                LlmQuotaPolicy.Window.MINUTE,
                5,
                List.of());
        // The usage FK holds a shared lock on the scope. Release the quote to lock the team
        // just as the policy requests that scope exclusively. Both transactions must commit.
        var inserted = new CountDownLatch(1);
        var lockingScope = new CountDownLatch(1);
        var usage = new JdbcLlmUsageStore(wrap(db, (sql, phase) -> {
            if (phase.equals("after") && sql.startsWith(JdbcLlmUsageStore.USAGE_COLUMNS)) {
                inserted.countDown();
                await(lockingScope);
            }
        }));
        var policies = new JdbcLlmQuotaPolicies(wrap(db, (sql, phase) -> {
            if (phase.equals("before") && sql.contains("FROM clever_llm_scope") && sql.contains("FOR UPDATE"))
                lockingScope.countDown();
        }));
        try (var pool = Executors.newFixedThreadPool(2)) {
            var quote = pool.submit(() -> {
                usage.recordDeferred(
                        key, "caller", model, false, System.currentTimeMillis(), 60_000, false, null, null, price);
                return true;
            });
            try {
                await(inserted);
                var policy = pool.submit(() -> policies.create(team, definition));
                assertThat(policy.get(10, TimeUnit.SECONDS).definition()).isEqualTo(definition);
                assertThat(quote.get(10, TimeUnit.SECONDS)).isTrue();
            } finally {
                lockingScope.countDown();
            }
        }
        assertRows(db, "clever_llm_usage", "request_id", key.requestId(), 1);
        assertRows(db, "clever_llm_spend", "request_id", key.requestId(), 1);
        assertRows(db, "clever_llm_rate_policy", "team_id", team, 1);
    }

    private static void checkPolicyMemberLocks(DataSource db, StandardDatabaseDialect dialect) throws Exception {
        var identities = new JdbcIdentityStore(db);
        identities.ensureBuiltInRoles();
        var ids = new ArrayList<String>();
        for (int i = 0; i < 3; i++) {
            var user = identities.createUser("selector-" + UUID.randomUUID(), null, null, "hash", false, List.of());
            ids.add(user.id());
        }
        ids.sort(String::compareTo);
        var seeds = ids.stream()
                .map(id -> new icu.funkye.clever.auth.MemberSeed(id, "developer"))
                .toList();
        String team = identities
                .createTeam("selectors-" + UUID.randomUUID(), "", null, seeds)
                .id();
        try (var c = db.getConnection()) {
            JdbcLlmRegistry.ensureTeamScope(c, team);
        }
        // Probe after each selected membership and again after INSERT, before the writer commits.
        var observed = new ArrayList<List<String>>();
        var probed = wrap(db, (sql, phase) -> {
            if (!phase.equals("after")
                    || !((sql.contains("FROM clever_team_member") && sql.contains("FOR UPDATE"))
                            || sql.stripLeading().startsWith("INSERT INTO clever_llm_rate_policy"))) return;
            var locked = new ArrayList<String>();
            try (var peer = db.getConnection()) {
                peer.setAutoCommit(false);
                String lock = "SELECT user_id FROM clever_team_member WHERE team_id=? AND user_id=? FOR UPDATE NOWAIT";
                for (var id : ids) {
                    try (var s = statement(peer, lock, team, id);
                            var row = s.executeQuery()) {
                        assertThat(row.next()).isTrue();
                    } catch (SQLException blocked) {
                        if (dialect == StandardDatabaseDialect.MYSQL)
                            assertThat(blocked.getErrorCode()).isEqualTo(3572);
                        else
                            assertThat(blocked.getSQLState())
                                    .isEqualTo(dialect == StandardDatabaseDialect.H2 ? "HYT00" : "55P03");
                        locked.add(id);
                    } finally {
                        peer.rollback(); // A failed NOWAIT aborts the PostgreSQL transaction.
                    }
                }
                // Only policy edits must leave the team unlocked. An additive membership INSERT can hold its FK.
                if (!sql.startsWith("SELECT 1 FROM clever_team_member")) {
                    try (var s = statement(peer, "SELECT id FROM clever_team WHERE id=? FOR UPDATE NOWAIT", team);
                            var row = s.executeQuery()) {
                        assertThat(row.next()).isTrue();
                    }
                    peer.rollback();
                }
                observed.add(locked);
            } catch (SQLException failure) {
                throw new AssertionError(failure);
            }
        });
        var policies = new JdbcLlmQuotaPolicies(probed);
        policies.create(
                team,
                LlmQuotaPolicy.fromJson(
                        """
                        {"name":"direct","match":{"member_id":"%s"},"window":"day","max_requests":1}
                        """
                                .formatted(ids.get(1))));
        var definition = LlmQuotaPolicy.fromJson(
                """
                {"name":"members","match":{"member_id":"%s"},"window":"day","max_requests":1,
                 "conditions":[{"dimension":"member","operator":"in","value":["%s","%s"]}]}
                """
                        .formatted(ids.get(1), ids.get(1), ids.get(0)));
        var saved = policies.create(team, definition);
        var direct = List.of(ids.get(1));
        var both = ids.subList(0, 2);
        assertThat(observed).containsExactly(direct, direct, List.of(ids.get(0)), both, both);
        assertThat(policies.get(team, saved.id())).isEqualTo(saved);
        // The "selector-" login sorts after either UUID but belongs to the lower ID.
        String alias = identities.findUserById(ids.get(0)).orElseThrow().username();
        var reverse = List.of(
                new icu.funkye.clever.auth.MemberSeed(ids.get(1), "viewer"),
                new icu.funkye.clever.auth.MemberSeed(alias, "viewer"),
                new icu.funkye.clever.auth.MemberSeed(ids.get(0), "developer"));
        // The additive team API must use the same canonical order, even for a reversed login/ID batch.
        observed.clear();
        var members = new JdbcIdentityStore(probed);
        var added = members.addTeamMembers(team, reverse);
        assertThat(added)
                .extracting(icu.funkye.clever.auth.TeamMemberRecord::userId)
                .containsExactlyInAnyOrderElementsOf(both);
        assertThat(observed).containsExactly(List.of(ids.get(0)), both);
        try (var c = db.getConnection()) {
            for (String id : both) {
                try (var s = statement(
                                c,
                                "SELECT role_name FROM clever_user_role WHERE user_id=? AND scope_type='TEAM' AND scope_id=? ORDER BY role_name",
                                id,
                                team);
                        var rows = s.executeQuery()) {
                    var roles = new ArrayList<String>();
                    while (rows.next()) roles.add(rows.getString(1));
                    assertThat(roles).containsExactly("developer", "viewer");
                }
            }
        }
    }

    private static void checkPolicyScopeOwnership(DataSource db) throws Exception {
        var identities = new JdbcIdentityStore(db);
        var policies = new JdbcLlmQuotaPolicies(db);
        var definition = LlmQuotaPolicy.fromJson(
                """
                {"name":"ownership","window":"day","max_requests":1}
                """);
        String missing = UUID.randomUUID().toString();
        assertThatThrownBy(() -> policies.create(missing, definition))
                .isInstanceOf(java.util.NoSuchElementException.class);
        assertRows(db, "clever_llm_scope", "id", missing, 0);
        String team = identities
                .createTeam("scope-" + UUID.randomUUID(), "", null, List.of())
                .id();
        String other = identities
                .createTeam("owner-" + UUID.randomUUID(), "", null, List.of())
                .id();
        // A foreign key alone permits a scope ID to point at a different team's row.
        try (var c = db.getConnection();
                var insert = statement(c, "INSERT INTO clever_llm_scope(id,team_id) VALUES(?,?)", team, other);
                var cleanup = statement(c, "DELETE FROM clever_llm_scope WHERE id=?", team)) {
            insert.executeUpdate();
            try {
                assertThatThrownBy(() -> policies.create(team, definition))
                        .isInstanceOf(java.util.NoSuchElementException.class);
                assertRows(db, "clever_llm_rate_policy", "team_id", team, 0);
            } finally {
                cleanup.executeUpdate();
            }
        }
        var created = policies.create(team, definition);
        assertThat(policies.get(team, created.id())).isEqualTo(created);
        policies.delete(team, created.id(), 0);
    }

    /** A reservation against the old window must not survive a completed window change. */
    private void policyWindowChangeRacingAnOldRateReservation(DataSource db) throws Exception {
        String team = new JdbcIdentityStore(db)
                .createTeam("policy-race-" + UUID.randomUUID(), "", null, List.of())
                .id();
        var policies = new JdbcLlmQuotaPolicies(db);
        var match = new LlmQuotaPolicy.Match(null, null, null);
        var minute = policies.create(
                team,
                new LlmQuotaPolicy.Definition(
                        "race-" + UUID.randomUUID(),
                        true,
                        match,
                        LlmQuotaPolicy.Group.TEAM,
                        LlmQuotaPolicy.Window.MINUTE,
                        5,
                        List.of()));
        // Pause immediately before the policy version update.
        var beforeUpdate = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        BiConsumer<String, String> hook = (sql, phase) -> {
            if (phase.equals("before") && sql.startsWith("UPDATE clever_llm_rate_policy SET version=version+1")) {
                beforeUpdate.countDown();
                await(release);
            }
        };
        try (var pool = Executors.newSingleThreadExecutor()) {
            var replacing = pool.submit(() -> new JdbcLlmQuotaPolicies(wrap(db, hook))
                    .replace(
                            team,
                            minute.id(),
                            minute.version(),
                            new LlmQuotaPolicy.Definition(
                                    minute.definition().name(),
                                    true,
                                    match,
                                    LlmQuotaPolicy.Group.TEAM,
                                    LlmQuotaPolicy.Window.HOUR,
                                    5,
                                    List.of())));
            try {
                assertThat(beforeUpdate.await(5, TimeUnit.SECONDS)).isTrue();
                // The old minute window is reserved on another connection while the change is paused.
                try (var other = db.getConnection()) {
                    other.setAutoCommit(false);
                    JdbcLlmQuotaPolicies.reserveDeferred(
                            other,
                            new JdbcLlmQuotaSnapshot.DeferredRate(
                                    minute.id(), minute.version(), team, LlmQuotaPolicy.Window.MINUTE, 2),
                            120_000);
                    other.commit();
                }
                release.countDown();
                assertThat(replacing.get(5, TimeUnit.SECONDS).version()).isOne();
            } finally {
                release.countDown();
            }
        }
        // The reservation made against the old window must not survive the completed change.
        try (var c = db.getConnection();
                var rows = c.prepareStatement(
                        "SELECT window_slot,requests_used FROM clever_llm_rate_counter WHERE policy_id=? AND bucket_id=?")) {
            rows.setString(1, minute.id());
            rows.setString(2, team);
            try (var r = rows.executeQuery()) {
                assertThat(r.next()).isFalse();
            }
        }
        // A reservation in the new window succeeds from a clean counter.
        try (var c = db.getConnection()) {
            c.setAutoCommit(false);
            JdbcLlmQuotaPolicies.reserveDeferred(
                    c,
                    new JdbcLlmQuotaSnapshot.DeferredRate(minute.id(), 1, team, LlmQuotaPolicy.Window.HOUR, 1),
                    3_600_000);
            c.commit();
        }
        try (var c = db.getConnection();
                var rows = c.prepareStatement(
                        "SELECT window_slot,requests_used FROM clever_llm_rate_counter WHERE policy_id=? AND bucket_id=?")) {
            rows.setString(1, minute.id());
            rows.setString(2, team);
            try (var r = rows.executeQuery()) {
                assertThat(r.next()).isTrue();
                assertThat(r.getLong(1)).isOne();
                assertThat(r.getLong(2)).isOne();
            }
        }
    }

    /**
     * Independent caller budgets admit in parallel, while callers sharing one budget serialize on it. The first
     * hold is a real uncommitted admission, paused after its spend row is inserted.
     */
    private void checkCallerBudgetAdmission(DataSource db) throws Exception {
        var identity = new JdbcIdentityStore(db);
        String owner = UUID.randomUUID().toString();
        String team = identity.createTeam("budget-race-" + UUID.randomUUID(), "", null, List.of())
                .id();
        var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        String provider = UUID.randomUUID().toString();
        registry.createProvider(
                new LlmRegistry.Provider(
                        provider,
                        team,
                        "p-" + UUID.randomUUID(),
                        "https://example.invalid/v1",
                        "openai",
                        true,
                        false,
                        0),
                null);
        var spend = new JdbcLlmUsageStore(db).spend();
        var usd = LlmSpendStore.Currency.USD;
        // Each pending attempt holds the whole caller budget until settlement.
        var pricing = spend.replacePricing(
                provider,
                "wire",
                0,
                new LlmSpendStore.Price(usd, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
        var first = new LlmRegistry.Model(UUID.randomUUID().toString(), team, "one", provider, "wire", true, 1);
        var second = new LlmRegistry.Model(UUID.randomUUID().toString(), team, "two", provider, "wire", true, 1);
        registry.createModel(first);
        registry.createModel(second);
        String alice = caller(registry, team, owner);
        String bob = caller(registry, team, owner);
        // Keep the same budget day across both held transactions and the ledger-growth checks.
        String zone;
        try (var c = db.getConnection()) {
            long now = JdbcLlmQuotaStore.now(c);
            zone = LlmSpendStore.Period.DAY.window(now, "UTC").resetsAtMs() - now < 3600000L ? "Asia/Shanghai" : "UTC";
        }
        for (String caller : List.of(alice, bob)) {
            spend.replaceScopedBudget(
                    team,
                    LlmSpendStore.Scope.CALLER,
                    caller,
                    new LlmSpendStore.ScopedBudget(
                            0,
                            usd,
                            BigDecimal.ONE,
                            LlmSpendStore.Enforcement.BLOCK,
                            List.of(),
                            LlmSpendStore.Period.DAY,
                            zone));
        }
        var route =
                new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 60000, pricing.version(), null, pricing);
        // No model or team quota exists, so a refusal below can only come from the caller budget.
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        BiConsumer<String, String> hook = (sql, phase) -> {
            if (phase.equals("after") && sql.stripLeading().startsWith("INSERT INTO clever_llm_spend")) {
                held.countDown();
                await(release);
            }
        };
        var pausing = new JdbcLlmUsageStore(wrap(db, hook));
        var plain = new JdbcLlmUsageStore(db);
        var heldKey = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        var bobKey = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        var racingKey = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        try (var pool = Executors.newFixedThreadPool(3)) {
            var holding = pool.submit(() -> pausing.beginAccounting(
                    heldKey, alice, first, false, System.currentTimeMillis(), 60000, false, route, null));
            try {
                assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
                // Alice's uncommitted hold must not block Bob, whose budget is independent.
                var admitting = pool.submit(() -> plain.beginAccounting(
                        bobKey, bob, first, false, System.currentTimeMillis(), 60000, false, route, null));
                assertThat(admitting.get(3, TimeUnit.SECONDS).admitted()).isTrue();
                // Check the actual PostgreSQL locks before releasing the first transaction.
                assertAccountingLocks(db, team, alice);
                var refusing = pool.submit(() -> assertThatThrownBy(() -> plain.beginAccounting(
                                racingKey, alice, second, false, System.currentTimeMillis(), 60000, false, route, null))
                        .isInstanceOf(LlmSpendStore.Exceeded.class));
                // Verify the contender has actually reached the locked budget before committing Alice's hold.
                awaitBudgetWait(db, "%clever_llm_scoped_budget%FOR UPDATE%");
                release.countDown();
                assertThat(holding.get(5, TimeUnit.SECONDS).admitted()).isTrue();
                refusing.get(5, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }
        // The refused attempt wrote nothing: its usage and spend rows are both absent.
        assertRows(db, "clever_llm_usage", "request_id", racingKey.requestId(), 0);
        assertRows(db, "clever_llm_spend", "request_id", racingKey.requestId(), 0);
        assertRows(db, "clever_llm_spend", "team_id", team, 2);
        assertThat(spend.scopedBudget(team, LlmSpendStore.Scope.CALLER, alice)
                        .totals()
                        .held())
                .isEqualByComparingTo("1");
        assertThat(spend.scopedBudget(team, LlmSpendStore.Scope.CALLER, bob)
                        .totals()
                        .held())
                .isEqualByComparingTo("1");

        var updating = new CountDownLatch(1);
        var commit = new CountDownLatch(1);
        var finishing = new JdbcLlmUsageStore(wrap(db, (sql, phase) -> {
            if (phase.equals("after") && sql.stripLeading().startsWith("UPDATE clever_llm_spend SET quote_state=")) {
                updating.countDown();
                await(commit);
            }
        }));
        var counts = new LlmUsageStore.Counts(3, 2, null, 5);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var settling = pool.submit(() -> finishing.finish(heldKey, SUCCESS, counts, 1, null));
            try {
                assertThat(updating.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(pool.submit(() -> plain.finish(bobKey, SUCCESS, counts, 1, null))
                                .get(3, TimeUnit.SECONDS))
                        .isTrue();
                assertAccountingLocks(db, team, alice);
            } finally {
                commit.countDown();
            }
            assertThat(settling.get(5, TimeUnit.SECONDS)).isTrue();
        }
        for (String id : List.of(alice, bob)) {
            var totals =
                    spend.scopedBudget(team, LlmSpendStore.Scope.CALLER, id).totals();
            assertThat(totals.held()).isZero();
            assertThat(totals.estimated()).isEqualByComparingTo("0.000005");
        }
        // No team budget exists yet, so the caller aggregation below takes the scoped path.
        checkColdCallerBudget(db, alice, first, pricing.version(), heldKey.requestId());

        // A first team budget published while an admission waits must be visible to the waiting transaction.
        var publishing = new CountDownLatch(1);
        var publish = new CountDownLatch(1);
        var writer = new JdbcLlmUsageStore(wrap(db, (sql, phase) -> {
            if (phase.equals("after") && sql.stripLeading().startsWith("INSERT INTO clever_llm_team_budget")) {
                publishing.countDown();
                await(publish);
            }
        }));
        String unbudgeted = caller(registry, team, owner);
        var blocked = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var writing = pool.submit(() -> writer.spend()
                    .replaceBudget(
                            team,
                            new LlmSpendStore.Budget(0, usd, BigDecimal.ZERO, LlmSpendStore.Period.MONTH, "UTC")));
            try {
                assertThat(publishing.await(5, TimeUnit.SECONDS)).isTrue();
                var waiting = pool.submit(() -> assertThatThrownBy(() -> plain.beginAccounting(
                                blocked,
                                unbudgeted,
                                second,
                                false,
                                System.currentTimeMillis(),
                                60000,
                                false,
                                route,
                                null))
                        .isInstanceOf(LlmSpendStore.Exceeded.class));
                awaitBudgetWait(db, "%clever_team%FOR SHARE%");
                publish.countDown();
                writing.get(5, TimeUnit.SECONDS);
                waiting.get(5, TimeUnit.SECONDS);
            } finally {
                publish.countDown();
            }
        }
        assertRows(db, "clever_llm_usage", "request_id", blocked.requestId(), 0);
        assertRows(db, "clever_llm_spend", "request_id", blocked.requestId(), 0);
    }

    private static void awaitBudgetWait(DataSource db, String pattern) throws Exception {
        try (var c = db.getConnection();
                var s = c.prepareStatement(
                        """
                SELECT 1 FROM pg_stat_activity
                WHERE datname=current_database() AND pid<>pg_backend_pid()
                  AND query LIKE ?
                  AND cardinality(pg_blocking_pids(pid))>0
                """)) {
            s.setString(1, pattern);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            do {
                try (var r = s.executeQuery()) {
                    if (r.next()) return;
                }
                Thread.sleep(10);
            } while (System.nanoTime() < deadline);
            throw new AssertionError("Admission did not wait on " + pattern);
        }
    }

    // The first executions see a tiny ledger. A reused plan must not read the same spend range for every
    // matching usage row after the ledger grows. Count tuples in this transaction, not elapsed time.
    private static void checkColdCallerBudget(
            DataSource db, String caller, LlmRegistry.Model model, long priceVersion, String settled) throws Exception {
        var batches = new ArrayList<String>();
        var observed = wrap(db, (sql, phase) -> {
            if (phase.equals("before") && sql.contains("FROM clever_llm_spend") && sql.contains("LIMIT 64"))
                batches.add(sql);
        });
        try (var c = observed.getConnection();
                var s = c.createStatement()) {
            JdbcLlmQuotaStore.transaction(c);
            try {
                s.execute("SET LOCAL plan_cache_mode = force_generic_plan");
                try (var usage = statement(
                                c,
                                "CREATE TEMP TABLE seed_usage ON COMMIT DROP AS SELECT * FROM clever_llm_usage WHERE request_id=?",
                                settled);
                        var spend = statement(
                                c,
                                "CREATE TEMP TABLE seed_spend ON COMMIT DROP AS SELECT * FROM clever_llm_spend WHERE request_id=?",
                                settled)) {
                    usage.execute();
                    spend.execute();
                }
                s.execute("CREATE TEMP TABLE clever_llm_usage (LIKE clever_llm_usage INCLUDING ALL) ON COMMIT DROP");
                s.execute("CREATE TEMP TABLE clever_llm_spend (LIKE clever_llm_spend INCLUDING ALL) ON COMMIT DROP");
                // These synthetic tables replace the ledger for this transaction. Force the cold backfill path
                // rather than reading a valid balance built from the permanent ledger before this test.
                s.execute(
                        "CREATE TEMP TABLE clever_llm_budget_balance (LIKE clever_llm_budget_balance INCLUDING ALL) ON COMMIT DROP");
                var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
                for (int from : List.of(1, 5, 513)) {
                    int to = from == 1 ? 4 : from == 5 ? 512 : 8192;
                    try (var usage = statement(
                                    c,
                                    """
                            INSERT INTO pg_temp.clever_llm_usage
                            SELECT (jsonb_populate_record(seed, jsonb_build_object('request_id', ((i+1)/2)::text, 'attempt_no', 1+((i-1)%2),
                                'caller_id',CASE WHEN i<=512 AND i%8=1 THEN ? ELSE 'other' END))).*
                            FROM seed_usage seed CROSS JOIN generate_series(?,?) i
                            """,
                                    caller,
                                    from,
                                    to);
                            var spend = statement(
                                    c,
                                    """
                            INSERT INTO pg_temp.clever_llm_spend
                            SELECT (jsonb_populate_record(seed, jsonb_build_object('request_id', ((i+1)/2)::text, 'attempt_no', 1+((i-1)%2), 'estimated_amount',1,
                                'admitted_ms',floor(extract(epoch FROM clock_timestamp())*1000)::bigint))).*
                            FROM seed_spend seed CROSS JOIN generate_series(?,?) i
                            """,
                                    from,
                                    to)) {
                        usage.executeUpdate();
                        spend.executeUpdate();
                    }
                    if (from == 1) {
                        for (int i = 0; i < 10; i++)
                            assertThatThrownBy(
                                            () -> JdbcLlmSpendStore.reserve(c, key, caller, model, 60000, priceVersion))
                                    .isInstanceOf(LlmSpendStore.Exceeded.class);
                    }
                    if (to == 4) continue;
                    if (to == 8192) {
                        // A small caller in a large window should retain the selective join after ANALYZE.
                        s.execute(
                                "UPDATE pg_temp.clever_llm_usage SET caller_id='other' WHERE request_id<>'1' AND caller_id<>'other'");
                        s.execute("ANALYZE pg_temp.clever_llm_usage");
                        s.execute("ANALYZE pg_temp.clever_llm_spend");
                        s.execute("SET LOCAL plan_cache_mode = force_custom_plan");
                    }
                    var before = ledgerReads(c);
                    assertThatThrownBy(() -> JdbcLlmSpendStore.reserve(c, key, caller, model, 60000, priceVersion))
                            .isInstanceOf(LlmSpendStore.Exceeded.class);
                    var after = ledgerReads(c);
                    assertThat(after.spend() - before.spend())
                            .as("spend tuples read for %s charges", to)
                            .isBetween(1L, to == 512 ? 1024L : 4096L);
                    assertThat(after.usage() - before.usage())
                            .as("usage tuples read for %s charges", to)
                            .isBetween(1L, to == 512 ? 1024L : 8192L);
                }
                // An unposted terminal backlog may be arbitrarily large. A prepared batch UPDATE must
                // visit only its selected keys, even when the planner estimates a tiny time range.
                var window = LlmSpendStore.Period.DAY.window(JdbcLlmQuotaStore.now(c), "UTC");
                try (var policy = statement(
                        c,
                        """
                        INSERT INTO clever_llm_team_budget(team_id,version,currency,daily_limit,posted_version,
                             posted_currency,posted_start_ms,posted_end_ms,posted_amount)
                        VALUES (?,1,'USD',100000,1,'USD',?,?,0)
                        """,
                        model.teamId(),
                        window.startsAtMs(),
                        window.resetsAtMs())) {
                    policy.executeUpdate();
                }
                assertThat(JdbcLlmSpendStore.reserve(c, key, "uncapped", model, 60000, priceVersion))
                        .isEqualTo(JdbcLlmSpendStore.Reservation.SHARED);
                batches.clear();
                for (var mode : List.of("force_generic_plan", "force_custom_plan")) {
                    s.execute("SET LOCAL plan_cache_mode=" + mode);
                    var before = ledgerReads(c);
                    JdbcLlmSpendStore.reserve(
                            c,
                            new LlmUsageStore.Key(UUID.randomUUID().toString(), 1),
                            "uncapped",
                            model,
                            60000,
                            priceVersion);
                    var after = ledgerReads(c);
                    assertThat(after.spend() - before.spend())
                            .as("warm posting, %s", mode)
                            .isBetween(64L, 512L);
                }
                assertThat(batches).hasSize(2).containsOnly(batches.getFirst());
                var batchQuery = batches.getFirst();
                // After the backlog drains, finding no eligible terminal must also be bounded, even
                // before ANALYZE catches up with the updated markers.
                s.executeUpdate("UPDATE pg_temp.clever_llm_spend SET team_posted=TRUE WHERE quote_state='estimated'");
                try (var posted = statement(
                        c, "UPDATE clever_llm_team_budget SET posted_amount=8192 WHERE team_id=?", model.teamId())) {
                    posted.executeUpdate();
                }
                batches.clear();
                for (var mode : List.of("force_generic_plan", "force_custom_plan")) {
                    s.execute("SET LOCAL plan_cache_mode=" + mode);
                    var before = ledgerReads(c);
                    JdbcLlmSpendStore.reserve(
                            c,
                            new LlmUsageStore.Key(UUID.randomUUID().toString(), 1),
                            "uncapped",
                            model,
                            60000,
                            priceVersion);
                    var after = ledgerReads(c);
                    assertThat(after.spend() - before.spend())
                            .as("warm drained, %s", mode)
                            .isLessThanOrEqualTo(512);
                }
                assertThat(batches)
                        .as("no extra round trip to read an incomplete terminal batch")
                        .isEmpty();
                // Undo each scenario before the index-page check. These estimates are exactly one dollar each.
                for (int available : List.of(63, 64, 65)) {
                    var baseline = c.setSavepoint();
                    batches.clear();
                    try (var unpost = statement(
                                    c,
                                    """
                            UPDATE pg_temp.clever_llm_spend SET team_posted=FALSE
                            WHERE (request_id,attempt_no) IN (
                                SELECT request_id,attempt_no FROM pg_temp.clever_llm_spend
                                WHERE quote_state='estimated' ORDER BY request_id,attempt_no LIMIT ?)
                            """,
                                    available);
                            var subtotal = statement(
                                    c,
                                    "UPDATE clever_llm_team_budget SET posted_amount=? WHERE team_id=?",
                                    8192 - available,
                                    model.teamId())) {
                        assertThat(unpost.executeUpdate()).isEqualTo(available);
                        assertThat(subtotal.executeUpdate()).isOne();
                        JdbcLlmSpendStore.reserve(
                                c,
                                new LlmUsageStore.Key(UUID.randomUUID().toString(), 1),
                                "uncapped",
                                model,
                                60000,
                                priceVersion);
                        assertThat(batches).hasSize(available / 64);
                        try (var check = statement(
                                        c,
                                        """
                                SELECT posted_amount, (SELECT count(*) FROM pg_temp.clever_llm_spend
                                    WHERE quote_state='estimated' AND NOT team_posted)
                                FROM clever_llm_team_budget WHERE team_id=?
                                """,
                                        model.teamId());
                                var r = check.executeQuery()) {
                            assertThat(r.next()).isTrue();
                            assertThat(r.getInt(2)).isEqualTo(available % 64);
                            assertThat(r.getBigDecimal(1))
                                    .isEqualByComparingTo(BigDecimal.valueOf(8192 - available % 64));
                        }
                    } finally {
                        c.rollback(baseline);
                        c.releaseSavepoint(baseline);
                    }
                }
                checkPostedIndexPages(c, batchQuery, model.teamId(), window);
            } finally {
                c.rollback();
            }
        }
    }

    // Tuple counters miss index entries rejected by the btree before a heap fetch. Distinct times prevent
    // btree deduplication from compressing the posted history. Reload just the live rows to exclude old
    // unposted versions left behind by UPDATE in this transaction.
    private static void checkPostedIndexPages(Connection c, String sql, String team, LlmSpendStore.Window window)
            throws SQLException {
        try (var s = c.createStatement();
                var update = statement(
                        c,
                        """
                        UPDATE pg_temp.clever_llm_spend SET admitted_ms=?+request_id::bigint*2+attempt_no
                        WHERE team_posted
                        """,
                        window.startsAtMs())) {
            assertThat(update.executeUpdate()).isEqualTo(8192);
            s.execute("CREATE TEMP TABLE live_spend ON COMMIT DROP AS TABLE pg_temp.clever_llm_spend");
            s.execute("TRUNCATE pg_temp.clever_llm_spend");
            s.execute("INSERT INTO pg_temp.clever_llm_spend TABLE pg_temp.live_spend");
            s.execute("ANALYZE pg_temp.clever_llm_spend");
            // Prepare the real statement on the server so both planner settings apply inside EXPLAIN.
            String query = sql.replace("?", "%s").formatted("$1", "$2", "$3", "$4");
            String explain = "EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, FORMAT JSON) EXECUTE terminal_batch("
                    + s.enquoteLiteral(team) + ",'USD'," + window.startsAtMs() + "," + window.resetsAtMs() + ")";
            s.execute("PREPARE terminal_batch(varchar,varchar,bigint,bigint) AS " + query);
            try {
                assertTerminalPages(s, explain, 0);
                // Each of the first four requests has two attempts. A partial batch still has to seek
                // the end of the range, unlike a full one which stops when it reaches the limit.
                assertThat(
                                s.executeUpdate(
                                        "UPDATE pg_temp.clever_llm_spend SET team_posted=FALSE WHERE request_id IN ('1','2','3','4')"))
                        .isEqualTo(8);
                assertTerminalPages(s, explain, 8);
            } finally {
                s.execute("DEALLOCATE terminal_batch");
            }
        }
    }

    private static void assertTerminalPages(Statement s, String explain, int expected) throws SQLException {
        var json = JsonMapper.builderWithJackson2Defaults().build();
        for (var mode : List.of("force_generic_plan", "force_custom_plan")) {
            s.execute("SET LOCAL plan_cache_mode=" + mode);
            try (var rows = s.executeQuery(explain)) {
                assertThat(rows.next()).isTrue();
                var plan = json.readTree(rows.getString(1)).get(0).get("Plan");
                assertThat(plan.get("Actual Rows").asInt()).as(mode).isEqualTo(expected);
                int pages = plan.get("Local Hit Blocks").asInt()
                        + plan.get("Local Read Blocks").asInt();
                // A short btree descent plus at most eight heap fetches. Count cache hits as well as reads.
                assertThat(pages).as("terminal batch of %s, %s", expected, mode).isBetween(1, 16);
            }
        }
    }

    private record LedgerReads(long spend, long usage) {}

    private static LedgerReads ledgerReads(Connection c) throws SQLException {
        try (var s = c.createStatement();
                var rows = s.executeQuery(
                        """
                SELECT seq_tup_read + idx_tup_fetch FROM pg_stat_xact_user_tables
                WHERE relid IN ('pg_temp.clever_llm_spend'::regclass,'pg_temp.clever_llm_usage'::regclass)
                ORDER BY relname
                """)) {
            assertThat(rows.next()).isTrue();
            long spend = rows.getLong(1);
            assertThat(rows.next()).isTrue();
            return new LedgerReads(spend, rows.getLong(1));
        }
    }

    private static void assertAccountingLocks(DataSource db, String team, String caller) throws SQLException {
        // A policy writer cannot pass. Even another shared reader must wait on this caller's budget.
        assertLocked(db, "SELECT id FROM clever_team WHERE id=? FOR UPDATE NOWAIT", team);
        assertLocked(
                db,
                "SELECT team_id FROM clever_llm_scoped_budget WHERE team_id=? AND scope_kind='CALLER' AND target_key=? FOR SHARE NOWAIT",
                team,
                StableKeyHash.sha256(caller));
    }

    private static void assertLocked(DataSource db, String sql, String... values) throws SQLException {
        try (var c = db.getConnection();
                var s = statement(c, sql, (Object[]) values)) {
            String state = "H2".equals(c.getMetaData().getDatabaseProductName()) ? "HYT00" : "55P03";
            assertThatThrownBy(s::executeQuery)
                    .isInstanceOfSatisfying(
                            SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo(state));
        }
    }

    /** Probe row ownership on real migrated tables, including the non-blocking WARN alert path. */
    private static void checkBudgetRows(DataSource db) throws Exception {
        String team = new JdbcIdentityStore(db)
                .createTeam("budget-locks-" + UUID.randomUUID(), "", null, List.of())
                .id();
        var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        String owner = UUID.randomUUID().toString();
        String alice = caller(registry, team, owner);
        String bob = caller(registry, team, owner);
        var spend = new JdbcLlmUsageStore(db).spend();
        var usd = LlmSpendStore.Currency.USD;
        var warn = new LlmSpendStore.ScopedBudget(0, usd, BigDecimal.ONE, LlmSpendStore.Enforcement.WARN, List.of(50));
        spend.replaceScopedBudget(team, LlmSpendStore.Scope.CALLER, alice, warn);
        spend.replaceScopedBudget(team, LlmSpendStore.Scope.CALLER, bob, warn);
        spend.replaceScopedBudget(team, LlmSpendStore.Scope.PROVIDER, "provider", warn);
        spend.replaceScopedBudget(
                team,
                LlmSpendStore.Scope.MEMBER,
                team,
                new LlmSpendStore.ScopedBudget(0, usd, BigDecimal.ONE, LlmSpendStore.Enforcement.BLOCK, List.of()));
        spend.replaceBudget(team, new LlmSpendStore.Budget(0, usd, null));
        var conditional = spend.createConditionalBudget(
                        team,
                        new LlmQuotaPolicy.Match(alice, null, null),
                        new LlmSpendStore.ConditionalTerms(usd, null, LlmSpendStore.Period.DAY, "UTC"))
                .budget();
        String scoped =
                "SELECT team_id FROM clever_llm_scoped_budget WHERE team_id=? AND target_key=? FOR UPDATE NOWAIT";
        try (var c = db.getConnection()) {
            c.setAutoCommit(false);
            JdbcLlmSpendStore.lockBudgetRows(c, team, alice, "provider", true);
            for (String target : List.of(alice, "provider", team)) {
                assertLocked(db, scoped, team, StableKeyHash.sha256(target));
            }
            try (var peer = db.getConnection();
                    var s = statement(peer, scoped, team, StableKeyHash.sha256(bob));
                    var r = s.executeQuery();
                    var disabled = statement(
                            peer,
                            "SELECT team_id FROM clever_llm_team_budget WHERE team_id=? FOR UPDATE NOWAIT",
                            team);
                    var row = disabled.executeQuery()) {
                assertThat(r.next()).isTrue();
                assertThat(row.next())
                        .as("a disabled team budget is not a common lock")
                        .isTrue();
            }
            c.rollback();
            spend.replaceConditionalBudget(
                    team,
                    conditional.id(),
                    conditional.version(),
                    new LlmSpendStore.ConditionalTerms(usd, BigDecimal.ONE, LlmSpendStore.Period.DAY, "UTC"));
            JdbcLlmSpendStore.lockBudgetRows(c, team, bob, "other", true);
            assertLocked(db, "SELECT id FROM clever_llm_conditional_budget WHERE team_id=? FOR UPDATE NOWAIT", team);
            c.rollback();
            spend.replaceBudget(
                    team, new LlmSpendStore.Budget(1, usd, BigDecimal.ZERO, LlmSpendStore.Period.MONTH, "UTC"));
            JdbcLlmSpendStore.lockBudgetRows(c, team, alice, "provider", true);
            assertLocked(db, "SELECT team_id FROM clever_llm_team_budget WHERE team_id=? FOR UPDATE NOWAIT", team);
            c.rollback();
            JdbcLlmSpendStore.lockBudgetRows(c, team, alice, "provider", false);
            assertLocked(db, "SELECT team_id FROM clever_llm_team_budget WHERE team_id=? FOR UPDATE NOWAIT", team);
            c.rollback();
        }
    }

    private static String caller(JdbcLlmRegistry registry, String team, String owner) throws Exception {
        String jti = UUID.randomUUID().toString();
        long now = System.currentTimeMillis() / 1000;
        registry.issue(
                new icu.funkye.clever.auth.ApiTokenRecord(
                        jti,
                        owner,
                        "budget-caller-" + jti,
                        Set.of("llm.invoke"),
                        Set.of(team),
                        false,
                        now,
                        now + 7200,
                        null),
                Set.of());
        return jti;
    }

    private void external(StandardDatabaseDialect dialect, String name) throws Exception {
        String url = System.getenv("CLEVER_TEST_" + name + "_URL");
        assumeTrue(url != null && Boolean.parseBoolean(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")));
        run(
                dialect,
                url,
                System.getenv("CLEVER_TEST_" + name + "_USER"),
                System.getenv("CLEVER_TEST_" + name + "_PASSWORD"));
    }

    private static void checkPricedAttempts(DataSource db, boolean postgres) throws Exception {
        var team = new JdbcIdentityStore(db)
                .createTeam("metering-" + UUID.randomUUID(), "", null, List.of())
                .id();
        var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        String provider = UUID.randomUUID().toString();
        registry.createProvider(
                new LlmRegistry.Provider(
                        provider, team, "p-" + provider, "https://example.invalid/v1", "openai", true, false, 0),
                null);
        var model = new LlmRegistry.Model(UUID.randomUUID().toString(), team, "metered", provider, "wire", true, 0);
        registry.createModel(model);
        var usd = LlmSpendStore.Currency.USD;
        var rate = new BigDecimal("250000");
        var probes = new ArrayList<String>();
        var store = new JdbcLlmUsageStore(wrap(db, (sql, phase) -> {
            if (phase.equals("before")
                    && sql.contains("NOT EXISTS")
                    && (sql.stripLeading().startsWith("INSERT INTO clever_llm_usage ")
                            || sql.stripLeading().startsWith("UPDATE clever_llm_usage "))) probes.add(sql);
        }));
        var peer = new JdbcLlmUsageStore(db);
        var spend = peer.spend();
        var price = new LlmSpendStore.Price(usd, rate, null, rate, BigDecimal.ONE);
        spend.replacePricing(provider, "wire", 0, price);
        long now;
        try (var c = db.getConnection()) {
            now = JdbcLlmQuotaStore.now(c);
        }
        var counts = new LlmUsageStore.Counts(1, 0, null, 1);
        var first = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        var next = new LlmUsageStore.Key(first.requestId(), 2);
        assertThat(store.begin(first, "alice", model, false, now)).isTrue();
        assertThat(probes).hasSize(1);
        probes.clear();
        assertThat(store.finish(first, SUCCESS, counts, 1, null)).isTrue();
        assertThat(store.begin(next, "alice", model, false, now)).isTrue();
        assertThat(store.finish(next, SUCCESS, counts, 1, null)).isTrue();
        assertThat(probes)
                .as("known priced attempts avoid speculative unmetered writes")
                .hasSize(postgres ? 0 : 3);
        assertThat(peer.finish(next, SUCCESS, counts, 1, null)).isFalse();
        assertThat(store.begin(next, "alice", model, false, now)).isFalse();
        assertRows(db, "clever_llm_spend", "request_id", first.requestId(), 2);

        // A stale optimization hint cannot create a hold, bypass a budget or cache a rate.
        spend.replacePricing(provider, "wire", 1, null);
        var free = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        long submitted = now - 60_000;
        assertThat(store.begin(free, "alice", model, false, submitted)).isTrue();
        try (var c = db.getConnection();
                var s = c.prepareStatement("SELECT started_ms FROM clever_llm_usage WHERE request_id=?")) {
            s.setString(1, free.requestId());
            try (var row = s.executeQuery()) {
                assertThat(row.next()).isTrue();
                assertThat(row.getLong(1))
                        .as("preserve unmetered start after price removal")
                        .isEqualTo(submitted);
            }
        }
        assertThat(store.finish(free, SUCCESS, counts, 1, null)).isTrue();
        assertRows(db, "clever_llm_spend", "request_id", free.requestId(), 0);
        var period = LlmSpendStore.Period.MONTH;
        var zone = period.window(now, "UTC").resetsAtMs() - now < 3600000L ? "Asia/Shanghai" : "UTC";
        spend.replaceBudget(team, new LlmSpendStore.Budget(0, usd, BigDecimal.TEN, period, zone));
        var fresh = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThatThrownBy(() -> store.begin(fresh, "alice", model, false, now))
                .isInstanceOf(LlmSpendStore.PriceRequired.class);
        assertRows(db, "clever_llm_usage", "request_id", fresh.requestId(), 0);
        var updated = spend.pricing(provider, "wire");
        spend.replacePricing(provider, "wire", updated.version(), price);
        assertThat(store.begin(fresh, "alice", model, false, now)).isTrue();
        assertThat(spend.budget(team).totals().held()).isEqualByComparingTo("1");
        assertThat(peer.finish(fresh, SUCCESS, counts, 1, null)).isTrue();
        assertThat(store.finish(fresh, SUCCESS, counts, 1, null)).isFalse();
        assertThat(spend.budget(team).totals().held()).isZero();
        if (postgres) {
            checkTagAndSettlementFences(db, model, now);
            checkQuotaHandoff(db, registry, model, now);
        }
    }

    private static void checkTagAndSettlementFences(DataSource db, LlmRegistry.Model model, long now) throws Exception {
        var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        var team = model.teamId();
        var peer = new JdbcLlmUsageStore(db);
        var bound = new CountDownLatch(1);
        var publish = new CountDownLatch(1);
        var writer = new JdbcLlmUsageStore(wrap(db, (sql, phase) -> {
            if (phase.equals("after") && sql.startsWith("INSERT INTO clever_llm_budget_tags")) {
                bound.countDown();
                await(publish);
            }
        }));
        try (var pool = Executors.newFixedThreadPool(2)) {
            var binding = pool.submit(() -> writer.spend()
                    .replaceBudgetTags(
                            new LlmBudgetTags.Key(team, "team/" + team),
                            new LlmBudgetTags.Assignment(0, Map.of("group", "North"))));
            try {
                assertThat(bound.await(5, TimeUnit.SECONDS)).isTrue();
                var admitted = pool.submit(() -> peer.begin(key, "alice", model, false, now));
                awaitBudgetWait(db, "%clever_team%FOR SHARE%");
                publish.countDown();
                binding.get(5, TimeUnit.SECONDS);
                assertThat(admitted.get(5, TimeUnit.SECONDS)).isTrue();
            } finally {
                publish.countDown();
            }
            assertRows(db, "clever_llm_usage_caller_tag", "request_id", key.requestId(), 1);

            // A failed completion must roll back the quote, balance and usage together.
            var failing = new JdbcLlmUsageStore(wrap(db, (sql, phase) -> {
                if (phase.equals("after") && sql.stripLeading().startsWith("UPDATE clever_llm_spend SET quote_state="))
                    throw new IllegalStateException("interrupted settlement");
            }));
            var counts = new LlmUsageStore.Counts(1, 0, null, 1);
            assertThatThrownBy(() -> failing.finish(key, SUCCESS, counts, 1, null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("interrupted settlement");
            assertThat(peer.spend().budget(team).totals().held()).isEqualByComparingTo("1");

            var locked = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var winner = new JdbcLlmUsageStore(wrap(db, (sql, phase) -> {
                if (phase.equals("after") && sql.contains("FOR UPDATE OF u")) {
                    locked.countDown();
                    await(release);
                }
            }));
            var refund = pool.submit(() -> winner.finish(key, UPSTREAM_ERROR, null, 1, null, true));
            try {
                assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
                // Reading the pinned quote must not take the spend lock before quota reconciliation.
                try (var c = db.getConnection();
                        var s = statement(
                                c,
                                "SELECT quote_state FROM clever_llm_spend WHERE request_id=? FOR UPDATE NOWAIT",
                                key.requestId());
                        var row = s.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getString(1)).isEqualTo("pending");
                }
                var duplicate = pool.submit(() -> peer.finish(key, SUCCESS, counts, 1, null));
                awaitBudgetWait(db, "%clever_llm_usage%FOR UPDATE OF u%");
                release.countDown();
                assertThat(refund.get(5, TimeUnit.SECONDS)).isTrue();
                assertThat(duplicate.get(5, TimeUnit.SECONDS)).isFalse();
            } finally {
                release.countDown();
            }
        }
        // First, next and fresh each cost 0.25, including both charges before budget publication.
        assertBalances(db, team, 1, "0.75", "0");
    }

    private static void checkQuotaHandoff(DataSource db, JdbcLlmRegistry registry, LlmRegistry.Model model, long now)
            throws Exception {
        var team = model.teamId();
        var caller = caller(registry, team, UUID.randomUUID().toString());
        var quotas = new JdbcLlmQuotaStore(db);
        quotas.replace(team, LlmQuotaStore.Scope.CALLER, caller, 0, new LlmQuotaStore.Limits(null, null, 5L, null));
        quotas.replace(
                team, LlmQuotaStore.Scope.MODEL, model.id(), 0, new LlmQuotaStore.Limits(null, null, null, null));
        var reads = new ArrayList<String>();
        var usage = new JdbcLlmUsageStore(wrap(db, (sql, phase) -> {
            if (phase.equals("before") && sql.startsWith("SELECT") && sql.contains("clever_llm_quota")) reads.add(sql);
        }));
        var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThat(usage.beginAccounting(key, caller, model, false, now, 60000, false, null, null)
                        .admitted())
                .isTrue();
        assertThat(reads)
                .as("the empty-scope check must not add a fourth round trip for configured quotas")
                .hasSize(3)
                .allSatisfy(sql -> assertThat(sql).contains("FOR UPDATE"));
        assertThat(usage.finish(key, UPSTREAM_ERROR, null, 1, null, true)).isTrue();

        // The caller was enabled in the statement snapshot but disappears during its lock wait.
        // The newly enabled model must still be checked in a fresh statement, before taking the clock.
        var next = new LlmUsageStore.Key(key.requestId(), 2);
        try (var c = db.getConnection();
                var pool = Executors.newSingleThreadExecutor()) {
            JdbcLlmQuotaStore.transaction(c);
            try (var disable = statement(
                            c,
                            "UPDATE clever_llm_quota SET enabled=FALSE WHERE team_id=? AND scope_kind='CALLER'",
                            team);
                    var enable = statement(
                            c,
                            "UPDATE clever_llm_quota SET enabled=TRUE,tpm=10 WHERE team_id=? AND scope_kind='MODEL'",
                            team)) {
                assertThat(disable.executeUpdate()).isOne();
                assertThat(enable.executeUpdate()).isOne();
            }
            var admission =
                    pool.submit(() -> usage.beginAccounting(next, caller, model, false, now, 60000, false, null, null));
            long beforeCommit;
            try {
                awaitBudgetWait(db, "%clever_llm_quota%FOR UPDATE%");
                beforeCommit = JdbcLlmQuotaStore.now(c);
            } finally {
                c.commit();
            }
            assertThat(admission.get(5, TimeUnit.SECONDS).admitted()).isTrue();
            try (var s = statement(
                            c,
                            "SELECT started_ms,caller_lease_ms,model_lease_ms FROM clever_llm_usage WHERE request_id=? AND attempt_no=2",
                            next.requestId());
                    var r = s.executeQuery()) {
                assertThat(r.next()).isTrue();
                assertThat(r.getLong(1)).isGreaterThanOrEqualTo(beforeCommit);
                assertThat(r.getObject(2)).isNull();
                assertThat(r.getLong(3)).isEqualTo(r.getLong(1) + 60000);
            }
            c.rollback();
        }
        assertThat(usage.finish(next, UPSTREAM_ERROR, null, 1, null, true)).isTrue();
    }

    private void run(StandardDatabaseDialect dialect, String url, String user, String password) throws Exception {
        var cfg = new HikariConfig();
        cfg.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
        cfg.setJdbcUrl(url);
        cfg.setUsername(user);
        cfg.setPassword(password);
        try (var db = new HikariDataSource(cfg)) {
            new JdbcSchemaMigrator(db, dialect).migrate();
            checkPricedAttempts(db, dialect == StandardDatabaseDialect.POSTGRESQL);
            try (var peer = new HikariDataSource(cfg)) {
                checkWarmBalances(db, peer);
            }
            if (dialect != StandardDatabaseDialect.MYSQL) {
                checkBudgetRows(db);
                checkLockedTeamBudget(db, dialect == StandardDatabaseDialect.POSTGRESQL);
            }
            if (dialect == StandardDatabaseDialect.POSTGRESQL) {
                mixedMembersDuringAdminRemoval(db);
                policyDuringDeferredBatch(db, false);
                policyDuringDeferredBatch(db, true);
                PostgresLlmBudgetGuardScenario.verify(db);
                checkCallerBudgetAdmission(db);
                // Exercise both result sets and post-wait visibility when pgjdbc sends a
                // single simple-query message instead of its default extended protocol.
                var simple = new HikariConfig();
                simple.setJdbcUrl(url + (url.contains("?") ? "&" : "?") + "preferQueryMode=simple");
                simple.setUsername(user);
                simple.setPassword(password);
                simple.setMaximumPoolSize(3);
                try (var peer = new HikariDataSource(simple)) {
                    checkLockedTeamBudget(peer, true);
                }
            }
            registryWriteDuringDirectAdmission(db, true);
            registryWriteDuringDirectAdmission(db, false);
            checkScopeInitialization(db);
            checkPolicyScopeOwnership(db);
            checkPolicyMemberLocks(db, dialect);
            policyDuringDeferredQuote(db);
            policyDuringDeferredRate(db, false);
            policyDuringDeferredRate(db, true);
            quotaDuringDeferredQuote(db);
            concurrentScopeInitialization(db, false);
            concurrentScopeInitialization(db, true);
            policyWindowChangeRacingAnOldRateReservation(db);
            String team = new JdbcIdentityStore(db)
                    .createTeam("accounting-" + UUID.randomUUID(), "", null, List.of())
                    .id();
            String provider = UUID.randomUUID().toString(),
                    modelId = UUID.randomUUID().toString();
            var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
            registry.createProvider(
                    new LlmRegistry.Provider(
                            provider,
                            team,
                            "p-" + UUID.randomUUID(),
                            "https://example.invalid/v1",
                            "openai",
                            true,
                            false,
                            0),
                    null);
            var model = new LlmRegistry.Model(modelId, team, "chat-" + UUID.randomUUID(), provider, "vendor", true, 0);
            registry.createModel(model);
            var quota = new JdbcLlmQuotaStore(db);
            quota.replace(
                    team, LlmQuotaStore.Scope.MODEL, modelId, 0, new LlmQuotaStore.Limits(100L, 100L, 1000L, 10000L));
            var otherModel = new LlmRegistry.Model(
                    UUID.randomUUID().toString(), team, "chat-" + UUID.randomUUID(), provider, "vendor", true, 0);
            registry.createModel(otherModel);
            quota.replace(
                    team,
                    LlmQuotaStore.Scope.MODEL,
                    otherModel.id(),
                    0,
                    new LlmQuotaStore.Limits(100L, 100L, 1000L, 10000L));
            checkLockOrder(db, team, model, otherModel);
            checkFutureWindows(db, team, otherModel);
            String platformProvider = UUID.randomUUID().toString(),
                    platformModel = UUID.randomUUID().toString();
            registry.createProvider(
                    new LlmRegistry.Provider(
                            platformProvider,
                            LlmRegistry.PLATFORM,
                            "p-" + UUID.randomUUID(),
                            "https://example.invalid/v1",
                            "openai",
                            true,
                            false,
                            0),
                    null);
            registry.createModel(new LlmRegistry.Model(
                    platformModel,
                    LlmRegistry.PLATFORM,
                    "chat-" + UUID.randomUUID(),
                    platformProvider,
                    "vendor",
                    true,
                    0));
            quota.replace(
                    LlmRegistry.PLATFORM,
                    LlmQuotaStore.Scope.MODEL,
                    platformModel,
                    0,
                    new LlmQuotaStore.Limits(100L, 100L, 1000L, 10000L));
            checkWindowOrder(db, quota, LlmRegistry.PLATFORM, platformModel);
        }
    }

    private static void checkLockedTeamBudget(DataSource db, boolean postgres) throws Exception {
        var team = new JdbcIdentityStore(db)
                .createTeam("locked-budget-" + UUID.randomUUID(), "", null, List.of())
                .id();
        var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        var provider = UUID.randomUUID().toString();
        registry.createProvider(
                new LlmRegistry.Provider(
                        provider, team, "p-" + provider, "https://example.invalid/v1", "openai", true, false, 0),
                null);
        var model = new LlmRegistry.Model(UUID.randomUUID().toString(), team, "priced", provider, "wire", true, 0);
        registry.createModel(model);
        var usd = LlmSpendStore.Currency.USD;
        var rate = new BigDecimal("250000");
        var usage = new JdbcLlmUsageStore(db);
        var spend = usage.spend();
        spend.replacePricing(provider, "wire", 0, new LlmSpendStore.Price(usd, rate, null, rate, BigDecimal.ONE));
        long now;
        try (var c = db.getConnection()) {
            now = JdbcLlmQuotaStore.now(c);
        }
        var month = LlmSpendStore.Period.MONTH;
        var zone = month.window(now, "UTC").resetsAtMs() - now < 3600000L ? "Asia/Shanghai" : "UTC";
        spend.replaceBudget(team, new LlmSpendStore.Budget(0, usd, new BigDecimal("1.25"), month, zone));
        checkStaleSubtotals(db, postgres, model, month.window(now, zone), now);
        var reads = new ArrayList<String>();
        var accounting = new ArrayList<String>();
        var writes = new ArrayList<String>();
        var observed = new JdbcLlmUsageStore(wrap(
                db,
                (sql, phase) -> {
                    if (phase.equals("before") && sql.stripLeading().startsWith("UPDATE")) writes.add(sql);
                    if (phase.equals("before") && sql.stripLeading().startsWith("SELECT")) accounting.add(sql);
                    if (phase.equals("before")
                            && sql.stripLeading().startsWith("SELECT")
                            && (sql.contains("clever_llm_team_budget")
                                    || sql.contains("clever_llm_conditional_budget")
                                    || sql.contains("clever_llm_scoped_budget"))) reads.add(sql);
                },
                !postgres));
        var first = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThat(observed.begin(first, "alice", model, false, now)).isTrue();
        writes.clear();
        assertThat(observed.finish(first, SUCCESS, new LlmUsageStore.Counts(1, 0, null, 1), 1, null))
                .isTrue();
        assertBalances(db, team, 1, "0.25", "0");
        assertThat(writes.stream()
                        .flatMap(sql -> java.util.Arrays.stream(sql.split(";")))
                        .toList())
                .as("mark the quote, apply the guarded balance, then complete usage independently")
                .satisfiesExactly(
                        sql -> assertThat(sql).contains("UPDATE clever_llm_spend SET quote_state=", "balance_phase=0"),
                        sql -> assertThat(sql)
                                .contains("UPDATE clever_llm_budget_balance", "NOT EXISTS", "balance_phase=0"),
                        sql -> assertThat(sql).contains("UPDATE clever_llm_usage SET outcome=", "outcome='pending'"));
        assertThat(writes)
                .as("pgjdbc pairs the two settlement writes only for an unscoped team budget")
                .hasSize(postgres ? 2 : 3);
        assertThat(accounting)
                .as("read empty quota scopes and policies with the admission clock, skip empty tag bindings,"
                        + " and fetch the quote under the pending usage fence")
                .filteredOn(sql -> sql.contains("clever_llm_quota")
                        || sql.contains("clever_llm_rate_policy")
                        || sql.contains("clever_llm_budget_tags") && !sql.contains("clever_llm_team_budget")
                        || sql.contains("clever_llm_usage"))
                .satisfiesExactly(
                        sql -> assertThat(sql)
                                .contains("clever_llm_quota", "clever_llm_rate_policy", "clock_timestamp()"),
                        sql -> assertThat(sql).contains("clever_llm_usage", "clever_llm_spend", "FOR UPDATE"));
        assertThat(reads)
                .as("one policy read at each common lock when no scoped or conditional policies are active")
                .hasSize(2)
                .allSatisfy(sql -> assertThat(sql).contains("clever_llm_team_budget", "FOR UPDATE"));
        var fences = accounting.stream()
                .filter(sql -> sql.contains("FROM clever_team ") || sql.contains("FROM clever_llm_team_budget "))
                .toList();
        var statements = fences.stream()
                .flatMap(sql -> java.util.Arrays.stream(sql.split(";")))
                .toList();
        assertThat(statements)
                .as("each phase locks the team before a separate READ COMMITTED budget statement")
                .satisfiesExactly(
                        sql -> assertThat(sql).contains("FROM clever_team ", "FOR SHARE"),
                        sql -> assertThat(sql).contains("FROM clever_llm_team_budget ", "FOR UPDATE"),
                        sql -> assertThat(sql).contains("FROM clever_team ", "FOR SHARE"),
                        sql -> assertThat(sql).contains("FROM clever_llm_team_budget ", "FOR UPDATE"));
        assertThat(fences)
                .as("pgjdbc sends both locks in one JDBC execution per phase, other drivers keep separate calls")
                .hasSize(postgres ? 2 : 4);
        // A replay captured without a price still owns a pending usage row. It must not
        // acquire today's price or keep a partial duration from an interrupted upload.
        var unpriced = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        var upload = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.TRANSCRIPTION, 1, 60000, null);
        observed.recordDeferred(unpriced, "alice", model, false, now, 60000, false, upload, null, null);
        assertThat(observed.finishAudio(unpriced, UPSTREAM_ERROR, 120L, 1, null, false))
                .isTrue();
        assertThat(observed.finishAudio(unpriced, SUCCESS, 240L, 1, null, false))
                .isFalse();
        assertRows(db, "clever_llm_spend", "request_id", unpriced.requestId(), 0);
        assertThat(observed.settledUsage(List.of(unpriced))).singleElement().satisfies(row -> {
            assertThat(row.outcome()).isEqualTo("UPSTREAM_ERROR");
            assertThat(row.audioDurationMillis()).isNull();
        });
        if (!postgres) {
            spend.replaceBudgetTags(
                    new LlmBudgetTags.Key(team, "team/" + team),
                    new LlmBudgetTags.Assignment(0, Map.of("group", "North")));
            var projected = new LlmUsageStore.Key(first.requestId(), 2);
            assertThat(observed.beginAccounting(projected, "alice", model, false, now, 60000, false, null, null)
                            .admitted())
                    .isTrue();
            assertRows(db, "clever_llm_usage_caller_tag", "request_id", projected.requestId(), 1);
            assertThat(observed.finish(projected, UPSTREAM_ERROR, null, 1, null, true))
                    .isTrue();
            assertBalances(db, team, 1, "0.25", "0");
            assertThat(observed.finish(projected, SUCCESS, new LlmUsageStore.Counts(1, 0, null, 1), 1, null))
                    .isFalse();
            return;
        }

        // A peer posts the first charge while the next admission waits. Rebuild from the updated subtotal
        // and the unposted rows. A pre-lock snapshot of the team row would lose the posted quarter.
        var last = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        try (var pool = Executors.newSingleThreadExecutor();
                var c = db.getConnection()) {
            JdbcLlmQuotaStore.transaction(c);
            try (var post = statement(c, "UPDATE clever_llm_team_budget SET posted_amount=0.25 WHERE team_id=?", team);
                    var mark = statement(c, "UPDATE clever_llm_spend SET team_posted=TRUE WHERE team_id=?", team);
                    var evict = statement(c, "DELETE FROM clever_llm_budget_balance WHERE team_id=?", team)) {
                assertThat(post.executeUpdate()).isOne();
                assertThat(mark.executeUpdate()).isOne();
                assertThat(evict.executeUpdate()).isOne();
            }
            var pending = pool.submit(() -> observed.begin(last, "bob", model, false, now));
            awaitBudgetWait(db, "%clever_llm_team_budget%FOR UPDATE%");
            c.commit();
            assertThat(pending.get(5, TimeUnit.SECONDS)).isTrue();
        }
        assertBalances(db, team, 1, "0.25", "1");
        var denied = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThatThrownBy(() -> observed.begin(denied, "alice", model, false, now))
                .isInstanceOf(LlmSpendStore.Exceeded.class)
                .hasMessageContaining("team");
        assertThat(observed.finish(last, UPSTREAM_ERROR, null, 1, null, true)).isTrue();
        // The same team now has a blocking conditional policy. Its zero limit must roll back the team hold.
        var blocking = spend.createConditionalBudget(
                        team,
                        new LlmQuotaPolicy.Match(null, model.id(), null),
                        new LlmSpendStore.ConditionalTerms(usd, BigDecimal.ZERO, month, zone))
                .budget();
        assertThatThrownBy(() -> observed.begin(denied, "alice", model, false, now))
                .isInstanceOf(LlmSpendStore.Exceeded.class)
                .hasMessageContaining("conditional");
        assertRows(db, "clever_llm_usage", "request_id", denied.requestId(), 0);
        assertRows(db, "clever_llm_spend", "request_id", denied.requestId(), 0);
        assertBalances(db, team, 1, "0.25", "0");

        // Disabling just the conditional policy must restore the team-only path, even with disabled rows.
        var disabled = spend.replaceConditionalBudget(
                        team,
                        blocking.id(),
                        blocking.version(),
                        new LlmSpendStore.ConditionalTerms(usd, null, month, zone))
                .budget();
        spend.replaceScopedBudget(
                team,
                LlmSpendStore.Scope.PROVIDER,
                provider,
                new LlmSpendStore.ScopedBudget(0, usd, null, LlmSpendStore.Enforcement.BLOCK, List.of(), month, zone));
        reads.clear();
        assertThat(observed.begin(denied, "alice", model, false, now)).isTrue();
        assertThat(observed.finish(denied, UPSTREAM_ERROR, null, 1, null, true)).isTrue();
        assertThat(reads).hasSize(2);

        // Both policy families reappear. Charge the conditional balance and emit the warning exactly once.
        spend.replaceConditionalBudget(
                team,
                disabled.id(),
                disabled.version(),
                new LlmSpendStore.ConditionalTerms(usd, new BigDecimal("1.25"), month, zone));
        spend.replaceScopedBudget(
                team,
                LlmSpendStore.Scope.PROVIDER,
                provider,
                new LlmSpendStore.ScopedBudget(
                        1, usd, BigDecimal.ONE, LlmSpendStore.Enforcement.WARN, List.of(50), month, zone));
        assertThat(spend.alerts(team, 5)).isEmpty();
        var charged = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThat(observed.begin(charged, "bob", model, false, now)).isTrue();
        assertBalances(db, team, 2, "0.25", "1");
        writes.clear();
        assertThat(observed.finish(charged, SUCCESS, new LlmUsageStore.Counts(1, 0, null, 1), 1, null))
                .isTrue();
        assertThat(writes)
                .as("scoped alerts and conditional matches retain separate writes")
                .anySatisfy(sql -> assertThat(sql)
                        .contains("UPDATE clever_llm_spend SET quote_state=")
                        .doesNotContain(";"))
                .anySatisfy(sql -> assertThat(sql)
                        .contains("UPDATE clever_llm_budget_balance")
                        .doesNotContain(";"));
        assertThat(usage.finish(charged, UPSTREAM_ERROR, null, 1, null, true)).isFalse();
        assertBalances(db, team, 2, "0.50", "0");
        assertThat(spend.alerts(team, 5)).singleElement().satisfies(alert -> {
            assertThat(alert.subject()).isEqualTo(provider);
            assertThat(alert.charged()).isEqualByComparingTo("0.50");
        });
    }

    private static void checkStaleSubtotals(
            DataSource db, boolean postgres, LlmRegistry.Model model, LlmSpendStore.Window window, long now)
            throws Exception {
        var usage = new JdbcLlmUsageStore(db);
        var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThat(usage.beginCount(key, "alice", model, now, 60000)).isTrue();
        checkPairedSettlement(db, postgres, key, model);
        if (!postgres) {
            for (int available : List.of(0, 1)) {
                try (var raw = db.getConnection()) {
                    JdbcLlmQuotaStore.transaction(raw);
                    var broken = projectedBudgetOnH2(raw, available);
                    try {
                        assertThatThrownBy(() -> JdbcLlmSpendStore.reserve(broken, key, "alice", model, 60000, null))
                                .isInstanceOf(SQLException.class)
                                .hasMessageContaining("lock result");
                    } finally {
                        raw.rollback();
                    }
                }
            }
        }
        for (String stale : List.of("version", "currency", "start", "end")) {
            try (var raw = db.getConnection()) {
                JdbcLlmQuotaStore.transaction(raw);
                var c = postgres ? raw : projectedBudgetOnH2(raw, 2);
                try (var s = statement(
                        c,
                        """
                        UPDATE clever_llm_team_budget SET posted_version=?,posted_currency=?,posted_start_ms=?,
                            posted_end_ms=?,posted_amount=1.25 WHERE team_id=?
                        """,
                        stale.equals("version") ? 2 : 1,
                        stale.equals("currency") ? "EUR" : "USD",
                        window.startsAtMs() + (stale.equals("start") ? 1 : 0),
                        window.resetsAtMs() - (stale.equals("end") ? 1 : 0),
                        model.teamId())) {
                    assertThat(s.executeUpdate()).isOne();
                    assertThat(JdbcLlmSpendStore.reserve(c, key, "alice", model, 60000, null))
                            .as("a stale %s must invalidate the posted amount", stale)
                            .isEqualTo(JdbcLlmSpendStore.Reservation.SHARED);
                    JdbcLlmSpendStore.settle(c, key, new LlmUsageStore.Counts(1, 0, null, 1), null, false);
                    try (var balance = statement(
                                    c,
                                    "SELECT settled_amount,pending_amount FROM clever_llm_budget_balance WHERE team_id=?",
                                    model.teamId());
                            var row = balance.executeQuery()) {
                        assertThat(row.next()).isTrue();
                        assertThat(row.getBigDecimal(1)).isEqualByComparingTo("0.25");
                        assertThat(row.getBigDecimal(2)).isZero();
                    }
                } finally {
                    raw.rollback();
                }
            }
        }
        assertThat(usage.finish(key, UPSTREAM_ERROR, null, 1, null, true)).isTrue();
        assertRows(db, "clever_llm_spend", "request_id", key.requestId(), 0);
    }

    private static void checkPairedSettlement(
            DataSource db, boolean postgres, LlmUsageStore.Key key, LlmRegistry.Model model) throws SQLException {
        for (int results : postgres ? List.of(2) : List.of(0, 1, 2)) {
            try (var raw = db.getConnection()) {
                JdbcLlmQuotaStore.transaction(raw);
                var c = postgres ? raw : projectedBudgetOnH2(raw, 2, results);
                try {
                    JdbcLlmSpendStore.reserve(c, key, "alice", model, 60000, null);
                    if (results < 2) {
                        assertThatThrownBy(() -> JdbcLlmSpendStore.settle(c, key, null, null, true))
                                .isInstanceOf(SQLException.class)
                                .hasMessageContaining("update result");
                    } else {
                        // An old writer's marker must survive settlement. The guarded balance update
                        // then affects zero rows, so future admissions rebuild from the ledger.
                        try (var mark = statement(
                                c, "UPDATE clever_llm_spend SET balance_phase=0 WHERE request_id=?", key.requestId())) {
                            assertThat(mark.executeUpdate()).isOne();
                        }
                        JdbcLlmSpendStore.settle(c, key, null, null, true);
                        try (var check = statement(
                                        c,
                                        "SELECT s.quote_state,s.balance_phase,b.pending_amount FROM clever_llm_spend s"
                                                + " JOIN clever_llm_budget_balance b ON s.team_id=b.team_id WHERE s.request_id=?",
                                        key.requestId());
                                var row = check.executeQuery()) {
                            assertThat(row.next()).isTrue();
                            assertThat(row.getString(1)).isEqualTo("refunded");
                            assertThat(row.getInt(2)).isZero();
                            assertThat(row.getBigDecimal(3)).isEqualByComparingTo("1");
                        }
                    }
                } finally {
                    raw.rollback();
                }
            }
            assertRows(db, "clever_llm_spend", "request_id", key.requestId(), 0);
        }
    }

    // Exercise the PostgreSQL projection in the H2 JVM suite. Translate the fence syntax and clock.
    // The actual shared-lock and post-wait visibility checks run exclusively on PostgreSQL.
    private static Connection projectedBudgetOnH2(Connection c) throws SQLException {
        return projectedBudgetOnH2(c, -1);
    }

    private static Connection projectedBudgetOnH2(Connection c, int available) throws SQLException {
        return projectedBudgetOnH2(c, available, 2);
    }

    private static Connection projectedBudgetOnH2(Connection c, int available, int updates) throws SQLException {
        var metadata = c.getMetaData();
        var postgres = Proxy.newProxyInstance(
                DatabaseMetaData.class.getClassLoader(), new Class<?>[] {DatabaseMetaData.class}, (p, m, a) -> {
                    if (m.getName().equals("getDatabaseProductName")) return "PostgreSQL";
                    if (available >= 0 && m.getName().equals("getDriverName")) return "PostgreSQL JDBC Driver";
                    return invoke(metadata, m, a);
                });
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (p, m, a) -> {
                    if (m.getName().equals("getMetaData")) return postgres;
                    if (m.getName().equals("prepareStatement")) {
                        a[0] = ((String) a[0])
                                .replace("FOR SHARE", "FOR UPDATE")
                                .replace("FOR UPDATE OF u", "FOR UPDATE")
                                .replace("clock_timestamp()", "CURRENT_TIMESTAMP");
                        if (available >= 0 && ((String) a[0]).contains(";")) {
                            String sql = (String) a[0];
                            return h2StatementPair(c, sql, sql.startsWith("UPDATE") ? updates : available);
                        }
                    }
                    return invoke(c, m, a);
                });
    }

    // H2 exposes only the first result of a command list. Adapt just the two JDBC results
    // here, using real SQL and parameter binding. PostgreSQL tests cover one actual execution.
    private static PreparedStatement h2StatementPair(Connection c, String sql, int available) {
        var parts = sql.split(";");
        assertThat(parts).hasSize(2);
        var values = new ArrayList<Object>();
        int boundary = (int) parts[0].chars().filter(ch -> ch == '?').count();
        return (PreparedStatement) Proxy.newProxyInstance(
                PreparedStatement.class.getClassLoader(),
                new Class<?>[] {PreparedStatement.class},
                new java.lang.reflect.InvocationHandler() {
                    private PreparedStatement current;

                    @Override
                    public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args)
                            throws SQLException {
                        return switch (method.getName()) {
                            case "setObject" -> {
                                assertThat(args[0]).isEqualTo(values.size() + 1);
                                values.add(args[1]);
                                yield null;
                            }
                            case "execute", "getMoreResults" -> {
                                if (current != null) current.close();
                                int index = method.getName().equals("execute") ? 0 : 1;
                                if (index >= available) {
                                    current = null;
                                    yield false;
                                }
                                var bindings = index == 0
                                        ? values.subList(0, boundary)
                                        : values.subList(boundary, values.size());
                                current = statement(c, parts[index], bindings.toArray());
                                yield current.execute();
                            }
                            case "getResultSet" -> current.getResultSet();
                            case "getUpdateCount" -> current == null ? -1 : current.getUpdateCount();
                            case "close" -> {
                                if (current != null) current.close();
                                yield null;
                            }
                            default -> throw new AssertionError(method.getName());
                        };
                    }
                });
    }

    private static void checkReservation(
            DataSource db,
            LlmUsageStore.Key key,
            String caller,
            LlmRegistry.Model model,
            JdbcLlmSpendStore.Reservation expected)
            throws SQLException {
        try (var c = db.getConnection()) {
            JdbcLlmQuotaStore.transaction(c);
            try {
                assertThat(JdbcLlmSpendStore.reserve(c, key, caller, model, 60000, null))
                        .isEqualTo(expected);
                try (var s = statement(
                                c,
                                "SELECT 1 FROM clever_llm_spend WHERE request_id=? AND attempt_no=? AND quote_state='pending'",
                                key.requestId(),
                                key.attempt());
                        var rows = s.executeQuery()) {
                    assertThat(rows.next()).isEqualTo(expected != JdbcLlmSpendStore.Reservation.UNPRICED);
                }
            } finally {
                c.rollback();
            }
        }
    }

    private static void checkWarmBalances(DataSource db, DataSource peer) throws Exception {
        String team = new JdbcIdentityStore(db)
                .createTeam("balances-" + UUID.randomUUID(), "", null, List.of())
                .id();
        var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        String owner = UUID.randomUUID().toString(),
                provider = UUID.randomUUID().toString();
        String alice = caller(registry, team, owner);
        registry.createProvider(
                new LlmRegistry.Provider(
                        provider,
                        team,
                        "p-" + UUID.randomUUID(),
                        "https://example.invalid/v1",
                        "openai",
                        true,
                        false,
                        0),
                null);
        var stored = new LlmRegistry.Model(UUID.randomUUID().toString(), team, "sample", provider, "wire", true, 1);
        registry.createModel(stored);
        var model = new LlmRegistry.Model(
                stored.id(),
                team,
                stored.name(),
                provider,
                stored.providerModel(),
                true,
                1,
                stored.capability(),
                null,
                stored.anthropicPromptCache(),
                Map.of("tier", "internal"),
                null,
                Map.of(),
                owner);
        var usage = new JdbcLlmUsageStore(db);
        var spend = usage.spend();
        var usd = LlmSpendStore.Currency.USD;
        var rate = new BigDecimal("250000");
        long now;
        boolean postgres;
        try (var c = db.getConnection()) {
            now = JdbcLlmQuotaStore.now(c);
            postgres = "PostgreSQL".equals(c.getMetaData().getDatabaseProductName());
        }
        var probe = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThat(usage.beginCount(probe, alice, model, now, 60000)).isTrue();
        checkReservation(db, probe, alice, model, JdbcLlmSpendStore.Reservation.UNPRICED);
        var free = spend.replacePricing(
                provider,
                "wire",
                0,
                new LlmSpendStore.Price(usd, BigDecimal.ZERO, null, BigDecimal.ZERO, BigDecimal.ZERO));
        checkReservation(db, probe, alice, model, JdbcLlmSpendStore.Reservation.PRICED);
        var pricing = spend.replacePricing(
                provider, "wire", free.version(), new LlmSpendStore.Price(usd, rate, null, rate, BigDecimal.ONE));
        String zone =
                LlmSpendStore.Period.DAY.window(now, "UTC").resetsAtMs() - now < 3600000L ? "Asia/Shanghai" : "UTC";
        var counts = new LlmUsageStore.Counts(1, 0, null, 1);
        var prior = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        usage.recordDeferred(prior, alice, model, false, now, 60000, false, null, null, pricing);
        assertThat(usage.finish(prior, SUCCESS, counts, 1, null)).isTrue();
        var limit = new BigDecimal("1.50");
        var policy = new LlmSpendStore.ScopedBudget(
                0, usd, limit, LlmSpendStore.Enforcement.BLOCK, List.of(), LlmSpendStore.Period.DAY, zone);
        spend.replaceScopedBudget(team, LlmSpendStore.Scope.CALLER, alice, policy);
        spend.replaceScopedBudget(team, LlmSpendStore.Scope.PROVIDER, provider, policy);
        spend.replaceScopedBudget(team, LlmSpendStore.Scope.MEMBER, team, policy);
        checkReservation(db, probe, alice, model, JdbcLlmSpendStore.Reservation.PRICED);
        var conditional = spend.createConditionalBudget(
                        team,
                        new LlmSpendStore.ConditionalSelectors(
                                new LlmQuotaPolicy.Match(alice, null, null),
                                Map.of("tier", "internal"),
                                null,
                                Map.of(),
                                null),
                        new LlmSpendStore.ConditionalTerms(usd, limit, LlmSpendStore.Period.DAY, zone))
                .budget();
        checkReservation(
                db,
                probe,
                alice,
                model,
                postgres ? JdbcLlmSpendStore.Reservation.SHARED : JdbcLlmSpendStore.Reservation.PRICED);
        assertThat(usage.finish(probe, UPSTREAM_ERROR, null, 1, null, true)).isTrue();
        var first = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThat(usage.begin(first, alice, model, false, now)).isTrue();
        assertThat(usage.finish(first, SUCCESS, counts, 1, null)).isTrue();
        var sums = new ArrayList<String>();
        var reader = new JdbcLlmUsageStore(wrap(peer, (sql, phase) -> {
            if (phase.equals("before") && sql.contains("SUM(") && sql.contains("clever_llm_spend")) sums.add(sql);
        }));
        var last = new LlmUsageStore.Key(first.requestId(), 2);
        assertThat(reader.begin(last, alice, model, false, now)).isTrue();
        assertThat(sums)
                .as("a second gateway must not aggregate the ledger on warm admission")
                .isEmpty();
        var denied = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThatThrownBy(() -> reader.begin(denied, alice, model, false, now))
                .isInstanceOf(LlmSpendStore.Exceeded.class);
        assertThat(sums)
                .as("a rejected admission must also use the warm balance")
                .isEmpty();
        assertRows(db, "clever_llm_usage", "request_id", denied.requestId(), 0);
        assertThat(spend.conditionalBudget(team, conditional.id()).totals().charged())
                .isEqualByComparingTo(limit);
        assertThat(usage.finish(last, SUCCESS, counts, 1, null)).isTrue();
        assertThat(reader.finish(last, SUCCESS, counts, 1, null)).isFalse();
        assertThat(spend.scopedBudget(team, LlmSpendStore.Scope.CALLER, alice)
                        .totals()
                        .charged())
                .isEqualByComparingTo("0.75");
        assertThat(spend.scopedBudget(team, LlmSpendStore.Scope.PROVIDER, provider)
                        .totals()
                        .charged())
                .isEqualByComparingTo("0.75");
        assertThat(spend.scopedBudget(team, LlmSpendStore.Scope.MEMBER, team)
                        .totals()
                        .charged())
                .isEqualByComparingTo("0.75");
        assertThat(spend.conditionalBudget(team, conditional.id()).totals().charged())
                .isEqualByComparingTo("0.75");
        assertBalances(db, team, 4, "0.75", "0");

        // Replacing two policies and then failing a third must roll back *both* cold backfills.
        var revised = new LlmSpendStore.ScopedBudget(
                1,
                usd,
                new BigDecimal("1.75"),
                LlmSpendStore.Enforcement.BLOCK,
                List.of(),
                LlmSpendStore.Period.DAY,
                zone);
        spend.replaceScopedBudget(team, LlmSpendStore.Scope.CALLER, alice, revised);
        spend.replaceScopedBudget(team, LlmSpendStore.Scope.MEMBER, team, revised);
        assertThatThrownBy(() -> usage.begin(denied, alice, model, false, now))
                .isInstanceOf(LlmSpendStore.Exceeded.class)
                .hasMessageContaining("provider");
        assertBalances(db, team, 2, "0.75", "0");
        spend.replaceScopedBudget(team, LlmSpendStore.Scope.PROVIDER, provider, revised);
        assertThatThrownBy(() -> usage.begin(denied, alice, model, false, now))
                .isInstanceOf(LlmSpendStore.Exceeded.class)
                .hasMessageContaining("conditional");
        assertBalances(db, team, 1, "0.75", "0");
        spend.replaceConditionalBudget(
                team,
                conditional.id(),
                conditional.version(),
                new LlmSpendStore.ConditionalTerms(usd, revised.limit(), LlmSpendStore.Period.DAY, zone));
        var left = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        var right = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        var barrier = new CountDownLatch(1);
        var second = new JdbcLlmUsageStore(peer);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> compete(usage, alice, model, now, left, barrier));
            var b = pool.submit(() -> compete(second, alice, model, now, right, barrier));
            barrier.countDown();
            boolean winner = a.get(10, TimeUnit.SECONDS);
            assertThat(b.get(10, TimeUnit.SECONDS)).isNotEqualTo(winner);
            assertBalances(peer, team, 4, "0.75", "1");
            var held = winner ? left : right;
            assertRows(peer, "clever_llm_usage", "request_id", (winner ? right : left).requestId(), 0);
            try (var c = db.getConnection();
                    var s = statement(
                            c,
                            "UPDATE clever_llm_spend SET hold_until=admitted_ms WHERE request_id=?",
                            held.requestId())) {
                assertThat(s.executeUpdate()).isOne();
            }
            assertThat(spend.conditionalBudget(team, conditional.id()).totals().uncertain())
                    .isEqualByComparingTo("1");
            assertThatThrownBy(() -> reader.begin(denied, alice, model, false, now))
                    .isInstanceOf(LlmSpendStore.Exceeded.class);
            var gate = new CountDownLatch(1);
            var refund = pool.submit(() -> {
                gate.await();
                return usage.finish(held, UPSTREAM_ERROR, null, 1, null, true);
            });
            var duplicate = pool.submit(() -> {
                gate.await();
                return second.finish(held, UPSTREAM_ERROR, null, 1, null, true);
            });
            gate.countDown();
            assertThat(refund.get(10, TimeUnit.SECONDS)).isNotEqualTo(duplicate.get(10, TimeUnit.SECONDS));
            assertBalances(peer, team, 4, "0.75", "0");
        }
        // Account selected at ingress can be supplied separately from the model. Match the stored identity.
        String account = UUID.randomUUID().toString();
        var isolated = spend.createConditionalBudget(
                        team,
                        new LlmSpendStore.ConditionalSelectors(
                                new LlmQuotaPolicy.Match(null, null, null), Map.of(), account, Map.of(), null),
                        new LlmSpendStore.ConditionalTerms(usd, BigDecimal.ZERO, LlmSpendStore.Period.DAY, zone))
                .budget();
        assertThatThrownBy(() ->
                        reader.beginRoutedAdmission(denied, alice, model, false, now, 60000, false, null, account))
                .isInstanceOf(LlmSpendStore.Exceeded.class)
                .hasMessageContaining("conditional");
        assertBalances(peer, team, 4, "0.75", "0");
        spend.deleteConditionalBudget(team, isolated.id(), isolated.version());

        // A pre-migration journal writer can append a hold without participating in the balance protocol.
        // Its missing marker must bypass the warm balance, even on a different connection.
        var legacy = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        usage.recordDeferred(legacy, alice, model, false, now, 60000, false, null, null, null);
        try (var c = db.getConnection();
                var s = statement(
                        c,
                        """
                INSERT INTO clever_llm_spend (request_id,attempt_no,team_id,price_version,currency,input_rate,
                   cached_rate,output_rate,hold_amount,admitted_ms,hold_until,quote_state)
                SELECT ?,1,team_id,price_version,currency,input_rate,cached_rate,output_rate,hold_amount,
                   admitted_ms,hold_until,'pending' FROM clever_llm_spend WHERE request_id=? AND attempt_no=1
                """,
                        legacy.requestId(),
                        prior.requestId())) {
            assertThat(s.executeUpdate()).isOne();
        }
        sums.clear();
        assertThatThrownBy(() -> reader.begin(denied, alice, model, false, now))
                .isInstanceOf(LlmSpendStore.Exceeded.class);
        assertThat(sums).isNotEmpty();
        assertThat(reader.finish(legacy, UPSTREAM_ERROR, null, 1, null, true)).isTrue();
        assertThat(spend.scopedBudget(team, LlmSpendStore.Scope.CALLER, alice)
                        .totals()
                        .charged())
                .isEqualByComparingTo("0.75");
        // Saving an existing policy under the exclusive team lock resynchronizes legacy writer markers.
        var next = new LlmSpendStore.ScopedBudget(
                2, usd, revised.limit(), revised.enforcement(), List.of(), revised.period(), zone);
        spend.replaceScopedBudget(team, LlmSpendStore.Scope.CALLER, alice, next);
        assertBalances(peer, team, 0, "0", "0");
        assertThat(reader.begin(denied, alice, model, false, now)).isTrue();
        assertBalances(db, team, 4, "0.75", "1");
        assertThat(usage.finish(denied, UPSTREAM_ERROR, null, 1, null, true)).isTrue();
        assertBalances(peer, team, 4, "0.75", "0");

        // A successful warm request must not hold shared quota locks across an extra network round trip
        // just to check old-writer markers. Both phases can guard the balance change in SQL.
        var reads = new ArrayList<String>();
        var observed = new JdbcLlmUsageStore(wrap(peer, (sql, phase) -> {
            if (phase.equals("before")
                    && sql.stripLeading().startsWith("SELECT")
                    && sql.contains("clever_llm_spend")
                    && sql.contains("balance_phase")) reads.add(sql);
        }));
        var warmed = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThat(observed.begin(warmed, alice, model, false, now)).isTrue();
        assertThat(observed.finish(warmed, UPSTREAM_ERROR, null, 1, null, true)).isTrue();
        assertThat(reads)
                .as("standalone ledger reads on warm reservation and settlement")
                .isEmpty();
        assertBalances(db, team, 4, "0.75", "0");
        checkInterruptedRebuild(db, peer, model, alice, now, pricing);
        checkTagChanges(db, peer, model, alice, now);
        spend.replaceBudget(team, new LlmSpendStore.Budget(0, usd, revised.limit(), revised.period(), zone));
        // Unload a member and a conditional budget between admission and settlement. The other
        // projections must retain their holds, and the removed ones must stay cold after settlement.
        var changed = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThat(reader.begin(changed, alice, model, false, now)).isTrue();
        assertBalances(db, team, 5, "0.75", "1");
        var member = spend.replaceScopedBudget(
                        team,
                        LlmSpendStore.Scope.MEMBER,
                        team,
                        new LlmSpendStore.ScopedBudget(
                                2, usd, null, revised.enforcement(), List.of(), revised.period(), zone))
                .budget();
        assertBalances(db, team, 4, "0.75", "1");
        var inactive = spend.replaceConditionalBudget(
                        team,
                        conditional.id(),
                        2,
                        new LlmSpendStore.ConditionalTerms(usd, null, revised.period(), zone))
                .budget();
        assertBalances(db, team, 3, "0.75", "1");
        assertThat(usage.finish(changed, UPSTREAM_ERROR, null, 1, null, true)).isTrue();
        assertBalances(db, team, 3, "0.75", "0");
        spend.replaceScopedBudget(
                team,
                LlmSpendStore.Scope.MEMBER,
                team,
                new LlmSpendStore.ScopedBudget(
                        member.version(),
                        usd,
                        revised.limit(),
                        revised.enforcement(),
                        List.of(),
                        revised.period(),
                        zone));
        spend.replaceConditionalBudget(
                team,
                inactive.id(),
                inactive.version(),
                new LlmSpendStore.ConditionalTerms(usd, revised.limit(), revised.period(), zone));
        var warmTeam = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThat(reader.begin(warmTeam, alice, model, false, now)).isTrue();
        assertBalances(db, team, 5, "0.75", "1");
        sums.clear();
        var another = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThatThrownBy(() -> reader.begin(another, alice, model, false, now))
                .isInstanceOf(LlmSpendStore.Exceeded.class)
                .hasMessageContaining("team");
        assertThat(sums)
                .as("even pending holds should not trigger a full team aggregate")
                .isEmpty();
        assertThat(usage.finish(warmTeam, UPSTREAM_ERROR, null, 1, null, true)).isTrue();
        assertThat(reader.begin(another, alice, model, false, now)).isTrue();
        assertThat(sums)
                .as("a warm successful team reservation should only post a bounded batch")
                .isEmpty();
        assertThat(usage.finish(another, UPSTREAM_ERROR, null, 1, null, false)).isTrue();
        assertThat(spend.budget(team).totals().charged()).isEqualByComparingTo("1.75");
        assertBalances(peer, team, 5, "1.75", "0");
        // Even a stale, apparently empty projection cannot override an old writer's untracked charge.
        try (var c = db.getConnection();
                var untracked = statement(
                        c, "UPDATE clever_llm_spend SET balance_phase=0 WHERE request_id=?", another.requestId());
                var stale =
                        statement(c, "UPDATE clever_llm_budget_balance SET settled_amount=0 WHERE team_id=?", team)) {
            assertThat(untracked.executeUpdate()).isOne();
            assertThat(stale.executeUpdate()).isEqualTo(5);
        }
        sums.clear();
        var over = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThatThrownBy(() -> reader.begin(over, alice, model, false, now))
                .isInstanceOf(LlmSpendStore.Exceeded.class)
                .hasMessageContaining("team");
        assertThat(sums).isNotEmpty();
        assertRows(db, "clever_llm_usage", "request_id", over.requestId(), 0);
        assertRows(db, "clever_llm_spend", "request_id", over.requestId(), 0);
        var rebuilt =
                spend.replaceBudget(team, new LlmSpendStore.Budget(1, usd, revised.limit(), revised.period(), zone));
        assertThat(rebuilt.totals().charged()).isEqualByComparingTo("1.75");
        assertBalances(db, team, 0, "0", "0");
    }

    private static void checkInterruptedRebuild(
            DataSource db,
            DataSource peer,
            LlmRegistry.Model model,
            String caller,
            long now,
            LlmSpendStore.Pricing pricing)
            throws Exception {
        var team = model.teamId();
        var writer = new JdbcLlmUsageStore(db);
        var reader = new JdbcLlmUsageStore(peer);
        var old = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThat(writer.begin(old, caller, model, false, now)).isTrue();
        // A pre-migration settlement refunds a current writer's pending quote without touching its marker.
        try (var c = db.getConnection();
                var usage = statement(
                        c,
                        "UPDATE clever_llm_usage SET outcome='UPSTREAM_ERROR',usage_state='incomplete',duration_ns=1 WHERE request_id=?",
                        old.requestId());
                var spend = statement(
                        c,
                        "UPDATE clever_llm_spend SET quote_state='refunded' WHERE request_id=? AND balance_phase=1",
                        old.requestId())) {
            JdbcLlmQuotaStore.transaction(c);
            assertThat(usage.executeUpdate()).isOne();
            assertThat(spend.executeUpdate()).isOne();
            c.commit();
        }
        assertBalances(peer, team, 4, "0.75", "1");
        var followup = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThat(reader.begin(followup, caller, model, false, now)).isTrue();
        assertThat(reader.finish(followup, UPSTREAM_ERROR, null, 1, null, true)).isTrue();
        var policy = writer.spend().scopedBudget(team, LlmSpendStore.Scope.CALLER, caller);
        assertThat(policy.totals().charged()).isEqualByComparingTo("0.75");
        writer.spend().replaceScopedBudget(team, LlmSpendStore.Scope.CALLER, caller, policy.budget());
        assertBalances(peer, team, 0, "0", "0");

        var interrupted = new JdbcLlmUsageStore(wrap(db, (sql, phase) -> {
            if (phase.equals("after") && sql.stripLeading().startsWith("INSERT INTO clever_llm_budget_balance"))
                throw new IllegalStateException("rebuild interrupted");
        }));
        var retry = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThatThrownBy(() -> interrupted.begin(retry, caller, model, false, now))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("rebuild interrupted");
        assertBalances(peer, team, 0, "0", "0");
        assertRows(peer, "clever_llm_usage", "request_id", retry.requestId(), 0);
        assertRows(peer, "clever_llm_spend", "request_id", retry.requestId(), 0);
        assertThat(reader.begin(retry, caller, model, false, now)).isTrue();
        assertBalances(db, team, 4, "0.75", "1");
        assertThat(writer.finish(retry, UPSTREAM_ERROR, null, 1, null, true)).isTrue();

        // A delayed local-mode journal replay must invalidate all previously warm subjects.
        var local = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        writer.recordDeferred(local, caller, model, false, now, 60_000, false, null, null, pricing);
        assertBalances(peer, team, 0, "0", "0");
        var blocked = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        assertThatThrownBy(() -> reader.begin(blocked, caller, model, false, now))
                .isInstanceOf(LlmSpendStore.Exceeded.class);
        assertThat(writer.finish(local, UPSTREAM_ERROR, null, 1, null, true)).isTrue();
        assertThat(reader.begin(blocked, caller, model, false, now)).isTrue();
        assertThat(reader.finish(blocked, UPSTREAM_ERROR, null, 1, null, true)).isTrue();
        assertBalances(db, team, 4, "0.75", "0");
    }

    private static void checkTagChanges(
            DataSource db, DataSource peer, LlmRegistry.Model model, String caller, long now) throws Exception {
        String team = model.teamId();
        var writer = new JdbcLlmUsageStore(db);
        var reader = new JdbcLlmUsageStore(peer);
        var spend = writer.spend();
        var callerKey = new LlmBudgetTags.Key(team, "caller/" + caller);
        var targetKey = new LlmBudgetTags.Key(team, "target/" + model.id() + ":" + model.providerId());
        var callerTags = Map.of("group", "East");
        var targetTags = Map.of("service", "Fast");
        var rule = spend.createConditionalBudget(
                        team,
                        new LlmSpendStore.ConditionalSelectors(
                                new LlmQuotaPolicy.Match(null, null, null),
                                Map.of(),
                                null,
                                Map.of(),
                                null,
                                callerTags,
                                targetTags),
                        new LlmSpendStore.ConditionalTerms(
                                LlmSpendStore.Currency.USD, BigDecimal.ONE, LlmSpendStore.Period.MONTH, "Asia/Tokyo"))
                .budget();
        spend.replaceBudgetTags(callerKey, new LlmBudgetTags.Assignment(0, callerTags));
        spend.replaceBudgetTags(targetKey, new LlmBudgetTags.Assignment(0, targetTags));
        // Settle with the tags persisted on each attempt, in both directions across a case-only change.
        for (int i = 0; i < 3; i++) {
            var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            assertThat(reader.begin(key, caller, model, false, now)).isTrue();
            assertThat(spend.conditionalBudget(team, rule.id()).totals().held())
                    .isEqualByComparingTo(i == 1 ? "0" : "1");
            if (i == 0) {
                spend.replaceBudgetTags(callerKey, new LlmBudgetTags.Assignment(1, Map.of("group", "east")));
                spend.replaceBudgetTags(targetKey, new LlmBudgetTags.Assignment(1, Map.of("service", "fast")));
            } else if (i == 1) {
                spend.replaceBudgetTags(callerKey, new LlmBudgetTags.Assignment(2, callerTags));
                spend.replaceBudgetTags(targetKey, new LlmBudgetTags.Assignment(2, targetTags));
            }
            assertThat(writer.finish(key, UPSTREAM_ERROR, null, 1, null, true)).isTrue();
            assertThat(reader.spend()
                            .conditionalBudget(team, rule.id())
                            .totals()
                            .charged())
                    .isZero();
        }
        spend.deleteConditionalBudget(team, rule.id(), rule.version());
        assertBalances(peer, team, 4, "0.75", "0");
    }

    private static boolean compete(
            JdbcLlmUsageStore usage,
            String caller,
            LlmRegistry.Model model,
            long now,
            LlmUsageStore.Key key,
            CountDownLatch barrier)
            throws Exception {
        barrier.await();
        try {
            assertThat(usage.begin(key, caller, model, false, now)).isTrue();
            return true;
        } catch (LlmSpendStore.Exceeded denied) {
            return false;
        }
    }

    private static void assertBalances(DataSource db, String team, int count, String settled, String pending)
            throws SQLException {
        try (var c = db.getConnection();
                var s = statement(
                        c,
                        "SELECT settled_amount,pending_amount FROM clever_llm_budget_balance WHERE team_id=?",
                        team);
                var row = s.executeQuery()) {
            int seen = 0;
            while (row.next()) {
                assertThat(row.getBigDecimal(1)).isEqualByComparingTo(settled);
                assertThat(row.getBigDecimal(2)).isEqualByComparingTo(pending);
                seen++;
            }
            assertThat(seen).isEqualTo(count);
        }
    }

    private void checkScopeInitialization(DataSource db) throws Exception {
        var identities = new JdbcIdentityStore(db);
        String team = identities
                .createTeam("new-scope-" + UUID.randomUUID(), "", null, List.of())
                .id();
        var model = transientModel(team);
        var bothReady = new CountDownLatch(2);
        var proceed = new CountDownLatch(1);
        BiConsumer<String, String> hook = (sql, phase) -> {
            if (phase.equals("before") && sql.equals("SELECT id FROM clever_team WHERE id=? FOR UPDATE")) {
                bothReady.countDown();
                await(proceed);
            }
        };
        var store = new JdbcLlmUsageStore(wrap(db, hook));
        var first = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        var second = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> {
                recordWithoutQuota(store, first, model);
                return true;
            });
            var b = pool.submit(() -> {
                recordWithoutQuota(store, second, model);
                return true;
            });
            try {
                assertThat(bothReady.await(5, TimeUnit.SECONDS)).isTrue();
                proceed.countDown();
                assertThat(a.get(5, TimeUnit.SECONDS)).isTrue();
                assertThat(b.get(5, TimeUnit.SECONDS)).isTrue();
            } finally {
                proceed.countDown();
            }
        }
        assertRows(db, "clever_llm_scope", "id", team, 1);
        assertRows(db, "clever_llm_usage", "team_id", team, 2);
        for (boolean initialized : List.of(false, true)) {
            String deleted = identities
                    .createTeam("deleted-scope-" + UUID.randomUUID(), "", null, List.of())
                    .id();
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            BiConsumer<String, String> deletionHook = (sql, phase) -> {
                boolean point = initialized
                        ? phase.equals("after") && sql.startsWith("SELECT 1 FROM clever_llm_usage WHERE")
                        : phase.equals("before") && sql.equals("SELECT id FROM clever_team WHERE id=? FOR UPDATE");
                if (point) {
                    entered.countDown();
                    await(release);
                }
            };
            var deletedStore = new JdbcLlmUsageStore(wrap(db, deletionHook));
            var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            try (var pool = Executors.newSingleThreadExecutor()) {
                var pending = pool.submit(() -> {
                    recordWithoutQuota(deletedStore, key, transientModel(deleted));
                    return true;
                });
                try {
                    assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                    try (var c = db.getConnection();
                            var s = c.prepareStatement("DELETE FROM clever_team WHERE id=?")) {
                        s.setString(1, deleted);
                        assertThat(s.executeUpdate()).isOne();
                    }
                    release.countDown();
                    assertThatThrownBy(() -> pending.get(5, TimeUnit.SECONDS))
                            .isInstanceOf(java.util.concurrent.ExecutionException.class)
                            .satisfies(e -> assertThat(e.getCause())
                                    .isInstanceOf(
                                            initialized ? SQLException.class : java.util.NoSuchElementException.class));
                } finally {
                    release.countDown();
                }
            }
            assertRows(db, "clever_llm_scope", "id", deleted, 0);
            assertRows(db, "clever_llm_usage", "team_id", deleted, 0);
            assertRows(db, "clever_llm_spend", "team_id", deleted, 0);
        }
    }

    private static LlmRegistry.Model transientModel(String team) {
        return new LlmRegistry.Model(
                UUID.randomUUID().toString(), team, "chat", UUID.randomUUID().toString(), "vendor", true, 0);
    }

    private static void recordWithoutQuota(JdbcLlmUsageStore store, LlmUsageStore.Key key, LlmRegistry.Model model)
            throws SQLException {
        store.recordDeferred(
                key,
                "caller",
                model,
                false,
                System.currentTimeMillis(),
                60_000,
                false,
                null,
                null,
                null,
                List.of(),
                List.of());
    }

    private static void assertRows(DataSource db, String table, String column, String id, int expected)
            throws SQLException {
        try (var c = db.getConnection();
                var s = c.prepareStatement("SELECT COUNT(*) FROM " + table + " WHERE " + column + "=?")) {
            s.setString(1, id);
            try (var r = s.executeQuery()) {
                assertThat(r.next()).isTrue();
                assertThat(r.getInt(1)).isEqualTo(expected);
            }
        }
    }

    private void checkLockOrder(DataSource db, String team, LlmRegistry.Model model, LlmRegistry.Model otherModel)
            throws Exception {
        var plain = new JdbcLlmUsageStore(db);
        var price = new LlmSpendStore.Pricing(
                1,
                new LlmSpendStore.Price(
                        LlmSpendStore.Currency.USD,
                        BigDecimal.ONE,
                        BigDecimal.ONE,
                        BigDecimal.ONE,
                        BigDecimal.ONE,
                        null));
        var one = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        var two = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        var independent = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
        long now = System.currentTimeMillis();
        record(plain, one, model, now, price);
        var quotaLocked = new CountDownLatch(1);
        var finishContinue = new CountDownLatch(1);
        var recordWaiting = new CountDownLatch(1);
        var recordContinue = new CountDownLatch(1);
        BiConsumer<String, String> finishHook = (sql, phase) -> {
            if (phase.equals("after") && sql.startsWith("UPDATE clever_llm_quota SET minute_used=")) {
                quotaLocked.countDown();
                await(finishContinue);
            }
        };
        BiConsumer<String, String> recordHook = (sql, phase) -> {
            if (phase.equals("before")
                    && sql.startsWith("SELECT version,rpm,concurrency_limit")
                    && sql.endsWith("FOR UPDATE")) {
                recordWaiting.countDown();
                await(recordContinue);
            }
        };
        var finishing = new JdbcLlmUsageStore(wrap(db, finishHook));
        var recording = new JdbcLlmUsageStore(wrap(db, recordHook));
        var counts = new LlmUsageStore.Counts(8, 3, 2L, 11);
        try (var pool = Executors.newFixedThreadPool(3)) {
            var finish = pool.submit(() -> finishing.finish(one, SUCCESS, counts, 1, null));
            try {
                assertThat(quotaLocked.await(5, TimeUnit.SECONDS)).isTrue();
                var started = pool.submit(() -> {
                    record(recording, two, model, now, price);
                    return true;
                });
                assertThat(recordWaiting.await(5, TimeUnit.SECONDS)).isTrue();
                var other = pool.submit(() -> {
                    record(plain, independent, otherModel, now, price);
                    return true;
                });
                assertThat(other.get(5, TimeUnit.SECONDS)).isTrue();
                finishContinue.countDown();
                assertThat(finish.get(5, TimeUnit.SECONDS)).isTrue();
                recordContinue.countDown();
                assertThat(started.get(5, TimeUnit.SECONDS)).isTrue();
            } finally {
                finishContinue.countDown();
                recordContinue.countDown();
            }
        }
        assertThat(plain.finish(two, SUCCESS, counts, 1, null)).isTrue();
        assertThat(plain.finish(independent, SUCCESS, counts, 1, null)).isTrue();
        record(plain, two, model, now, price);
        assertThat(plain.finish(two, SUCCESS, counts, 1, null)).isFalse();
        try (var c = db.getConnection();
                var s = c.prepareStatement(
                        "SELECT COUNT(*), SUM(estimated_amount) FROM clever_llm_spend WHERE team_id=?")) {
            s.setString(1, team);
            try (var r = s.executeQuery()) {
                assertThat(r.next()).isTrue();
                assertThat(r.getLong(1)).isEqualTo(3);
                assertThat(r.getBigDecimal(2)).isEqualByComparingTo("0.000033");
            }
        }
        try (var c = db.getConnection();
                var s = c.prepareStatement(
                        "SELECT requests_used,minute_used FROM clever_llm_quota WHERE team_id=? AND scope_kind='MODEL' AND target_id=?")) {
            s.setString(1, team);
            s.setString(2, model.id());
            try (var r = s.executeQuery()) {
                assertThat(r.next()).isTrue();
                assertThat(r.getLong(1)).isEqualTo(2);
                assertThat(r.getBigDecimal(2)).isEqualByComparingTo("22");
            }
        }
    }

    @Test
    void futureQuotaWindows() throws SQLException {
        // One UTC day: the current minute slot is 1440 and the current day slot is 1.
        long now = 86_400_000;
        var limits = new LlmQuotaStore.Limits(100L, null, 1000L, 10000L);
        for (long[] slots : List.of(
                new long[] {1440, 1, 0},
                new long[] {1439, 1, 0},
                new long[] {1440, 0, 0},
                new long[] {1441, 1, 1},
                new long[] {1440, 2, 1})) {
            var window = new JdbcLlmQuotaStore.Window(limits, slots[0], slots[1], 1, BigDecimal.ONE, BigDecimal.ONE);
            if (slots[2] == 0)
                assertThat(JdbcLlmQuotaStore.refusal(
                                null, "team", LlmQuotaStore.Scope.MODEL, "m", window, now, true, true))
                        .as("minute %d day %d", slots[0], slots[1])
                        .isNull();
            else
                assertThatThrownBy(() -> JdbcLlmQuotaStore.refusal(
                                null, "team", LlmQuotaStore.Scope.MODEL, "m", window, now, true, true))
                        .as("minute %d day %d", slots[0], slots[1])
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("clock");
        }
    }

    /** A persisted quota row from a future window must fail closed instead of admitting or being reset. */
    private void checkFutureWindows(DataSource db, String team, LlmRegistry.Model otherModel) throws Exception {
        for (long[] slots : List.of(new long[] {99_999_999, 0}, new long[] {0, 99_999_999})) {
            try (var c = db.getConnection();
                    var seed = c.prepareStatement(
                            "UPDATE clever_llm_quota SET minute_slot=?,day_slot=?,requests_used=3,minute_used=5,day_used=7"
                                    + " WHERE team_id=? AND scope_kind='MODEL' AND target_id=?")) {
                seed.setLong(1, slots[0]);
                seed.setLong(2, slots[1]);
                seed.setString(3, team);
                seed.setString(4, otherModel.id());
                assertThat(seed.executeUpdate()).isOne();
            }
            var key = new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
            assertThatThrownBy(() -> new JdbcLlmUsageStore(db).begin(key, "caller", otherModel, false, 0))
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("clock");
            assertRows(db, "clever_llm_usage", "request_id", key.requestId(), 0);
            try (var c = db.getConnection();
                    var row = c.prepareStatement(
                            "SELECT minute_slot,day_slot,requests_used,minute_used,day_used FROM clever_llm_quota"
                                    + " WHERE team_id=? AND scope_kind='MODEL' AND target_id=?")) {
                row.setString(1, team);
                row.setString(2, otherModel.id());
                try (var r = row.executeQuery()) {
                    assertThat(r.next()).isTrue();
                    assertThat(r.getLong(1)).isEqualTo(slots[0]);
                    assertThat(r.getLong(2)).isEqualTo(slots[1]);
                    assertThat(r.getLong(3)).isEqualTo(3);
                    assertThat(r.getBigDecimal(4)).isEqualByComparingTo("5");
                    assertThat(r.getBigDecimal(5)).isEqualByComparingTo("7");
                }
            }
        }
    }

    private void checkWindowOrder(DataSource db, JdbcLlmQuotaStore quota, String team, String model) throws Exception {
        try (var c = db.getConnection();
                var s = c.prepareStatement(
                        "UPDATE clever_llm_quota SET minute_slot=0,day_slot=0,requests_used=0,minute_used=0,day_used=0 WHERE team_id=? AND scope_kind='MODEL' AND target_id=?")) {
            s.setString(1, team);
            s.setString(2, model);
            assertThat(s.executeUpdate()).isOne();
        }
        var rule = quota.createPolicy(
                team,
                new LlmQuotaPolicy.Definition(
                        "window-" + UUID.randomUUID(),
                        true,
                        new LlmQuotaPolicy.Match(null, model, null),
                        LlmQuotaPolicy.Group.TEAM,
                        LlmQuotaPolicy.Window.MINUTE,
                        100,
                        List.of()));
        // The old transaction is paused before row locking, after its old clock value was captured.
        var oldWaiting = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        BiConsumer<String, String> hook = (sql, phase) -> {
            if (phase.equals("before")
                    && sql.startsWith("SELECT version,rpm,concurrency_limit")
                    && sql.endsWith("FOR UPDATE")) {
                oldWaiting.countDown();
                await(release);
            }
        };
        try (var pool = Executors.newSingleThreadExecutor()) {
            var old = pool.submit(() -> {
                try (var c = wrap(db, hook).getConnection()) {
                    c.setAutoCommit(false);
                    JdbcLlmQuotaStore.reserveDeferred(c, team, LlmQuotaStore.Scope.MODEL, model, 60_000, 60_000, true);
                    JdbcLlmQuotaPolicies.reserveDeferred(
                            c,
                            new JdbcLlmQuotaSnapshot.DeferredRate(
                                    rule.id(), rule.version(), team, LlmQuotaPolicy.Window.MINUTE, 1),
                            60_000);
                    c.commit();
                }
                return true;
            });
            try {
                assertThat(oldWaiting.await(5, TimeUnit.SECONDS)).isTrue();
                try (var c = db.getConnection()) {
                    c.setAutoCommit(false);
                    // A newer transaction has already advanced both windows.
                    JdbcLlmQuotaStore.reserveDeferred(
                            c, team, LlmQuotaStore.Scope.MODEL, model, 86_520_000, 86_520_000, true);
                    JdbcLlmQuotaPolicies.reserveDeferred(
                            c,
                            new JdbcLlmQuotaSnapshot.DeferredRate(
                                    rule.id(), rule.version(), team, LlmQuotaPolicy.Window.MINUTE, 1442),
                            86_520_000);
                    c.commit();
                }
                release.countDown();
                assertThat(old.get(5, TimeUnit.SECONDS)).isTrue();
            } finally {
                release.countDown();
            }
        }
        try (var c = db.getConnection();
                var s = c.prepareStatement(
                        "SELECT minute_slot,requests_used,minute_used,day_slot,day_used FROM clever_llm_quota WHERE team_id=? AND scope_kind='MODEL' AND target_id=?")) {
            s.setString(1, team);
            s.setString(2, model);
            try (var r = s.executeQuery()) {
                assertThat(r.next()).isTrue();
                assertThat(r.getLong(1)).isEqualTo(1442);
                assertThat(r.getLong(2)).isOne();
                assertThat(r.getBigDecimal(3)).isEqualByComparingTo("1");
                assertThat(r.getLong(4)).isOne();
                assertThat(r.getBigDecimal(5)).isEqualByComparingTo("1");
            }
        }
        try (var c = db.getConnection();
                var s = c.prepareStatement(
                        "SELECT window_slot,requests_used FROM clever_llm_rate_counter WHERE policy_id=? AND bucket_id=?")) {
            s.setString(1, rule.id());
            s.setString(2, team);
            try (var r = s.executeQuery()) {
                assertThat(r.next()).isTrue();
                assertThat(r.getLong(1)).isEqualTo(1442);
                assertThat(r.getLong(2)).isOne();
            }
        }
    }

    private static void record(
            JdbcLlmUsageStore store,
            LlmUsageStore.Key key,
            LlmRegistry.Model model,
            long now,
            LlmSpendStore.Pricing price)
            throws SQLException {
        store.recordDeferred(
                key,
                "caller",
                model,
                false,
                now,
                60_000,
                false,
                null,
                null,
                price,
                List.of(LlmQuotaStore.Scope.MODEL),
                List.of());
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(8, TimeUnit.SECONDS)) throw new AssertionError("test gate timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static BiConsumer<String, String> once(BiConsumer<String, String> action) {
        return action;
    }

    private static DataSource wrap(DataSource delegate, BiConsumer<String, String> hook) {
        return wrap(delegate, hook, false);
    }

    private static DataSource wrap(DataSource delegate, BiConsumer<String, String> hook, boolean projectPostgres) {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class}, (p, m, a) -> {
                    Object value = invoke(delegate, m, a);
                    if (!(value instanceof Connection c) || !m.getName().equals("getConnection")) return value;
                    var connection = projectPostgres ? projectedBudgetOnH2(c) : c;
                    return Proxy.newProxyInstance(
                            Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, (cp, cm, ca) -> {
                                Object result = invoke(connection, cm, ca);
                                if (!(result instanceof PreparedStatement s)
                                        || !cm.getName().equals("prepareStatement")) return result;
                                String sql = (String) ca[0];
                                return Proxy.newProxyInstance(
                                        PreparedStatement.class.getClassLoader(),
                                        new Class<?>[] {PreparedStatement.class},
                                        (sp, sm, sa) -> {
                                            boolean execute = sm.getName().equals("execute")
                                                    || sm.getName().equals("executeUpdate")
                                                    || sm.getName().equals("executeQuery");
                                            if (execute) hook.accept(sql, "before");
                                            Object output = invoke(s, sm, sa);
                                            if (execute) hook.accept(sql, "after");
                                            return output;
                                        });
                            });
                });
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}

package icu.funkye.clever.llm;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.MemberSeed;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static icu.funkye.clever.llm.LlmQuotaPolicy.Group.CALLER;
import static icu.funkye.clever.llm.LlmQuotaPolicy.Group.TEAM;
import static icu.funkye.clever.llm.LlmQuotaPolicy.Window.DAY;
import static icu.funkye.clever.llm.LlmQuotaPolicy.Window.HOUR;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LlmConditionalQuotaContractTest {
    @Test
    void h2() throws Exception {
        exercise(StandardDatabaseDialect.H2, "jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
    }

    @Test
    void postgres() throws Exception {
        external(StandardDatabaseDialect.POSTGRESQL, "POSTGRES");
    }

    @Test
    void mysql() throws Exception {
        external(StandardDatabaseDialect.MYSQL, "MYSQL");
    }

    private static void external(StandardDatabaseDialect dialect, String name) throws Exception {
        String prefix = "CLEVER_TEST_" + name + "_";
        String url = System.getenv(prefix + "URL");
        assumeTrue(url != null && !url.isBlank());
        exercise(dialect, url, System.getenv(prefix + "USER"), System.getenv(prefix + "PASSWORD"));
    }

    private static void exercise(StandardDatabaseDialect dialect, String url, String user, String password)
            throws Exception {
        var config = new HikariConfig();
        config.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(3);
        try (var primary = new HikariDataSource(config);
                var secondary = new HikariDataSource(config);
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            new JdbcSchemaMigrator(primary, dialect).migrate();
            verifyDatabaseMemberLimit(primary, secondary);
            var identities = new JdbcIdentityStore(primary);
            String team =
                    identities.createTeam("rates-" + id(), "", null, List.of()).id();
            String outside =
                    identities.createTeam("rates-" + id(), "", null, List.of()).id();
            var registry = new JdbcLlmRegistry(primary, SecretCipher.fromBase64(Optional.empty()));
            var model = model(registry, team);
            var other = model(registry, outside);
            var a = new JdbcLlmUsageStore(primary);
            var b = new JdbcLlmUsageStore(secondary);
            var policies = new JdbcLlmQuotaStore(primary);
            var replica = new JdbcLlmQuotaStore(secondary);
            String alice = caller(primary, team);
            String bob = caller(primary, team);
            String unaffiliated = caller(primary, outside);
            var teamMatch = new LlmQuotaPolicy.Match(null, null, null);
            var aliceMatch = new LlmQuotaPolicy.Match(alice, model.id(), null);

            verifyMemberSelectors(identities, team, outside, policies, replica);

            verifyNestedPolicies(primary, policies, replica, identities, registry);

            var combined = new LlmQuotaPolicy.Group(List.of("provider", "caller", "model"));
            var dimensions = policies.createPolicy(team, definition(teamMatch, combined, DAY, 1));
            var aliceBucket = dimensions.definition().bucket(alice, model, Instant.EPOCH);
            assertThat(aliceBucket).hasSize(64);
            assertThat(a.begin(key(), alice, model, false, 0)).isTrue();
            var reordered = new LlmQuotaPolicy.Group(List.of("model", "api_key", "provider"));
            replica.replacePolicy(team, dimensions.id(), 0, definition(teamMatch, reordered, DAY, 1));
            assertThatThrownBy(() -> b.begin(key(), alice, model, false, 0))
                    .isInstanceOfSatisfying(LlmQuotaStore.Exceeded.class, error -> assertThat(error.targetOnly())
                            .isTrue());
            assertThat(b.begin(key(), bob, model, false, 0)).isTrue();
            assertThat(uses(primary, dimensions.id(), aliceBucket)).isOne();
            assertThat(uses(primary, dimensions.id(), dimensions.definition().bucket(bob, model, Instant.EPOCH)))
                    .isOne();
            assertThatThrownBy(() -> replica.policy(outside, dimensions.id()))
                    .isInstanceOf(NoSuchElementException.class);
            policies.replacePolicy(team, dimensions.id(), 1, definition(teamMatch, TEAM, DAY, 1));
            assertThat(uses(primary, dimensions.id(), aliceBucket)).isZero();
            policies.deletePolicy(team, dimensions.id(), 2);

            // Existing unmetered admission remains available with no policies.
            var baseline = key();
            assertThat(a.begin(baseline, alice, model, false, 0)).isTrue();
            assertThat(a.finish(baseline, SUCCESS, null, 1, null)).isTrue();
            assertThatThrownBy(() -> policies.createPolicy(outside, definition(aliceMatch, CALLER, DAY, 1)))
                    .isInstanceOf(NoSuchElementException.class);
            var shared = policies.createPolicy(team, definition(teamMatch, TEAM, DAY, 1));
            var perCaller = replica.createPolicy(team, definition(teamMatch, CALLER, DAY, 2));
            assertThat(replica.policies(outside)).isEmpty();
            assertThatThrownBy(() -> replica.policy(outside, shared.id())).isInstanceOf(NoSuchElementException.class);
            assertThat(replica.policy(team, shared.id())).isEqualTo(shared);

            var first = key();
            var second = key();
            var simultaneous = new CountDownLatch(1);
            var useA = workers.submit(() -> {
                simultaneous.await();
                return admit(a, first, alice, model);
            });
            var useB = workers.submit(() -> {
                simultaneous.await();
                return admit(b, second, bob, model);
            });
            simultaneous.countDown();
            boolean firstWon = useA.get(10, TimeUnit.SECONDS);
            assertThat(useB.get(10, TimeUnit.SECONDS)).isNotEqualTo(firstWon);
            var winner = firstWon ? first : second;
            var admitted = firstWon ? alice : bob;
            var denied = firstWon ? bob : alice;
            assertThat(a.aggregate(team, null, model.id()).attempts())
                    .isEqualTo(4); // two grouped attempts, baseline and winner
            assertThat(uses(primary, shared.id(), team)).isEqualTo(1);
            assertThat(uses(primary, perCaller.id(), admitted)).isEqualTo(1);
            assertThat(uses(primary, perCaller.id(), denied)).isZero();
            assertThat(a.begin(winner, admitted, model, false, 0)).isFalse();
            assertThat(b.finish(winner, SUCCESS, new LlmUsageStore.Counts(2, 1, null, 3), 1, null))
                    .isTrue();
            assertThat(a.finish(winner, SUCCESS, new LlmUsageStore.Counts(2, 1, null, 3), 1, null))
                    .isFalse();
            assertThat(uses(primary, shared.id(), team)).isEqualTo(1);
            assertThat(b.begin(key(), unaffiliated, other, false, 0)).isTrue();

            var raised = replica.replacePolicy(team, shared.id(), 0, definition(teamMatch, TEAM, DAY, 2));
            assertThat(raised.version()).isEqualTo(1);
            assertThatThrownBy(() -> policies.replacePolicy(team, shared.id(), 0, definition(teamMatch, TEAM, HOUR, 3)))
                    .isInstanceOf(LlmRegistry.Conflict.class);
            assertThat(uses(primary, shared.id(), team)).isEqualTo(1);
            var secondAttempt = new LlmUsageStore.Key(winner.requestId(), 2);
            assertThat(b.begin(secondAttempt, admitted, model, false, 0)).isTrue();
            assertThatThrownBy(() -> a.begin(key(), denied, model, false, 0))
                    .isInstanceOfSatisfying(LlmQuotaStore.Exceeded.class, error -> {
                        assertThat(error.retryAfter()).isBetween(1L, 86400L);
                        assertThat(error.targetOnly()).isFalse();
                    });
            assertThat(uses(primary, shared.id(), team)).isEqualTo(2);
            assertThat(uses(primary, perCaller.id(), denied)).isZero();

            // Preserve exact counters during scheduled suspension and resume in the same window.
            var suspended =
                    new LlmQuotaPolicy.Suspension(ZoneId.of("UTC"), Set.of(DayOfWeek.values()), Set.of(), 0, 1440);
            var bypass = new LlmQuotaPolicy.Definition("test", true, teamMatch, TEAM, DAY, 2, List.of(suspended));
            policies.replacePolicy(team, shared.id(), 1, bypass);
            assertThat(b.begin(key(), denied, model, false, 0)).isTrue();
            assertThat(uses(primary, shared.id(), team)).isEqualTo(2);
            policies.replacePolicy(team, shared.id(), 2, definition(teamMatch, TEAM, DAY, 2));
            assertThatThrownBy(() -> b.begin(key(), denied, model, false, 0))
                    .isInstanceOf(LlmQuotaStore.Exceeded.class);

            // A stored slot ahead of the database clock fails closed: nothing is admitted and no counter changes.
            try (var c = primary.getConnection();
                    var statement = c.prepareStatement(
                            "UPDATE clever_llm_rate_counter SET window_slot=window_slot+10 WHERE policy_id=?")) {
                statement.setString(1, shared.id());
                assertThat(statement.executeUpdate()).isEqualTo(1);
            }
            long attemptsBeforeFuture = a.aggregate(team, null, model.id()).attempts();
            // An already committed attempt remains a duplicate even when the clock has regressed.
            assertThat(b.begin(winner, admitted, model, false, 0)).isFalse();
            var futureAttempt = new LlmUsageStore.Key(winner.requestId(), 3);
            assertThatThrownBy(() -> b.begin(futureAttempt, denied, model, false, 0))
                    .isInstanceOf(java.sql.SQLException.class)
                    .hasMessageContaining("clock");
            assertThat(uses(primary, shared.id(), team)).isEqualTo(2);
            assertThat(a.aggregate(team, null, model.id()).attempts()).isEqualTo(attemptsBeforeFuture);
            try (var c = primary.getConnection();
                    var statement = c.prepareStatement(
                            "UPDATE clever_llm_rate_counter SET window_slot=window_slot-10 WHERE policy_id=?")) {
                statement.setString(1, shared.id());
                assertThat(statement.executeUpdate()).isEqualTo(1);
            }

            // A stale window is reset by the next transaction using the authoritative database clock.
            try (var c = primary.getConnection();
                    var statement = c.prepareStatement(
                            "UPDATE clever_llm_rate_counter SET window_slot=window_slot-1 WHERE policy_id=?")) {
                statement.setString(1, shared.id());
                assertThat(statement.executeUpdate()).isEqualTo(1);
            }
            assertThat(b.begin(futureAttempt, denied, model, false, 0)).isTrue();
            assertThat(uses(primary, shared.id(), team)).isEqualTo(1);

            policies.replacePolicy(team, shared.id(), 3, definition(teamMatch, CALLER, HOUR, 1));
            assertThat(uses(primary, shared.id(), team)).isZero();
            assertThatThrownBy(() -> replica.deletePolicy(team, shared.id(), 3))
                    .isInstanceOf(LlmRegistry.Conflict.class);
            replica.deletePolicy(team, shared.id(), 4);
            assertThat(replica.policies(team)).containsExactly(perCaller);

            String charlie = caller(primary, team);
            policies.replace(
                    team, LlmQuotaStore.Scope.CALLER, charlie, 0, new LlmQuotaStore.Limits(null, null, null, 1L));
            var layered = key();
            assertThat(a.begin(layered, charlie, model, false, 0)).isTrue();
            assertThat(b.finish(layered, SUCCESS, new LlmUsageStore.Counts(3, 2, null, 5), 1, null))
                    .isTrue();
            assertThatThrownBy(() -> b.begin(key(), charlie, model, false, 0))
                    .isInstanceOf(LlmQuotaStore.Exceeded.class);
            assertThat(uses(primary, perCaller.id(), charlie)).isEqualTo(1);

            var removable = new LlmRegistry.Model(id(), team, "removable", model.providerId(), "native", true, 0);
            registry.createModel(removable);
            var savedMatch = new LlmQuotaPolicy.Match(alice, removable.id(), model.providerId());
            var saved = policies.createPolicy(team, definition(savedMatch, TEAM, DAY, 1));
            registry.deleteModel(team, removable.id(), removable.version());
            assertThatThrownBy(() -> policies.createPolicy(team, definition(savedMatch, TEAM, DAY, 1)))
                    .isInstanceOf(NoSuchElementException.class);

            var disabled = new LlmQuotaPolicy.Definition("retired", false, savedMatch, TEAM, DAY, 1, List.of());
            var updated = replica.replacePolicy(team, saved.id(), saved.version(), disabled);
            assertThat(updated).isEqualTo(new LlmQuotaPolicy(saved.id(), 1, disabled));
            for (var invalid : List.of(
                    new LlmQuotaPolicy.Match(alice, id(), model.providerId()),
                    new LlmQuotaPolicy.Match(alice, other.id(), model.providerId()),
                    new LlmQuotaPolicy.Match(unaffiliated, removable.id(), model.providerId()),
                    new LlmQuotaPolicy.Match(alice, removable.id(), other.providerId()))) {
                assertThatThrownBy(() -> policies.replacePolicy(team, saved.id(), 1, definition(invalid, TEAM, DAY, 1)))
                        .isInstanceOf(NoSuchElementException.class);
                assertThat(replica.policy(team, saved.id())).isEqualTo(updated);
            }

            var changedCaller = new LlmQuotaPolicy.Match(bob, removable.id(), model.providerId());
            var retained = replica.replacePolicy(team, saved.id(), 1, definition(changedCaller, TEAM, DAY, 1));
            assertThat(retained.definition().match()).isEqualTo(changedCaller);

            String mixedCaseCaller = caller(primary, team, "Ab" + id().substring(2));
            var exact = new LlmQuotaPolicy.Match(mixedCaseCaller, model.id(), model.providerId());
            var exactPolicy = policies.createPolicy(team, definition(exact, TEAM, DAY, 1));
            assertThat(a.begin(key(), mixedCaseCaller, model, false, 0)).isTrue();
            assertThatThrownBy(() -> b.begin(key(), mixedCaseCaller, model, false, 0))
                    .isInstanceOf(LlmQuotaStore.Exceeded.class);
            for (var wrongCase : List.of(
                    new LlmQuotaPolicy.Match(mixedCaseCaller.toLowerCase(Locale.ROOT), model.id(), model.providerId()),
                    new LlmQuotaPolicy.Match(mixedCaseCaller, model.id().toUpperCase(Locale.ROOT), model.providerId()),
                    new LlmQuotaPolicy.Match(
                            mixedCaseCaller, model.id(), model.providerId().toUpperCase(Locale.ROOT)))) {
                var invalid = definition(wrongCase, TEAM, DAY, 1);
                assertThatThrownBy(() -> policies.createPolicy(team, invalid))
                        .isInstanceOf(NoSuchElementException.class);
                assertThatThrownBy(() -> replica.replacePolicy(team, exactPolicy.id(), exactPolicy.version(), invalid))
                        .isInstanceOf(NoSuchElementException.class);
                assertThat(replica.policy(team, exactPolicy.id())).isEqualTo(exactPolicy);
            }
        }
    }

    private static void verifyNestedPolicies(
            DataSource primary,
            JdbcLlmQuotaStore policies,
            JdbcLlmQuotaStore replica,
            JdbcIdentityStore identities,
            JdbcLlmRegistry registry)
            throws Exception {
        var a = new JdbcLlmUsageStore(primary);
        String team =
                identities.createTeam("nested-" + id(), "", null, List.of()).id();
        String outside =
                identities.createTeam("nested-" + id(), "", null, List.of()).id();
        var model = model(registry, team);
        var other = model(registry, outside);
        String alice = caller(primary, team);
        String bob = caller(primary, team);
        String unaffiliated = caller(primary, outside);
        String conditional =
                """
            {"name":"nested","window":"day","window_type":"%s","max_requests":1,
             "conditions":[{"dimension":"api_key","operator":"in","value":["%s","%s"]},
                {"logic":"or","children":[{"dimension":"team","operator":"==","value":"%s"},
                                        {"dimension":"model","operator":"==","value":"%s"}]}]}""";
        for (var foreign : List.of(
                conditional.formatted("fixed", alice, unaffiliated, team, model.id()),
                conditional.formatted("fixed", alice, bob, outside, model.id()),
                conditional.formatted("fixed", alice, bob, team, other.id()))) {
            assertThatThrownBy(() -> policies.createPolicy(team, LlmQuotaPolicy.fromJson(foreign)))
                    .isInstanceOf(NoSuchElementException.class);
        }
        var fixed = LlmQuotaPolicy.fromJson(conditional.formatted("fixed", alice, bob, team, model.id()));
        var sliding = LlmQuotaPolicy.fromJson(conditional.formatted("sliding", alice, bob, team, model.id()));
        var nested = policies.createPolicy(team, fixed);
        assertThat(replica.policy(team, nested.id())).isEqualTo(nested);
        assertThat(a.begin(key(), alice, model, false, 0)).isTrue();
        assertThat(uses(primary, nested.id(), team)).isOne();
        assertThatThrownBy(() -> replica.replacePolicy(team, nested.id(), 1, sliding))
                .isInstanceOf(LlmRegistry.Conflict.class);
        assertThat(uses(primary, nested.id(), team)).isOne();
        var updatedMode = replica.replacePolicy(team, nested.id(), 0, sliding);
        assertThat(policies.policy(team, nested.id())).isEqualTo(updatedMode);
        assertThat(uses(primary, nested.id(), team)).isZero();
        // The direct JDBC-only adapter has no per-instance store. It cannot silently apply a fixed counter.
        assertThatThrownBy(() -> a.begin(key(), alice, model, false, 0)).isInstanceOf(java.sql.SQLException.class);
        assertThat(uses(primary, nested.id(), team)).isZero();
        var composite = LlmQuotaPolicy.fromJson(
                """
            {"name":"nested","limits":{"tpm":5,"concurrency":2,"window_type":"sliding"},
             "conditions":[{"dimension":"api_key","operator":"==","value":"%s"}]}"""
                        .formatted(alice));
        var combined = replica.replacePolicy(team, nested.id(), 1, composite);
        assertThat(policies.policy(team, nested.id())).isEqualTo(combined);
        assertThatThrownBy(() -> a.begin(key(), alice, model, false, 0)).isInstanceOf(java.sql.SQLException.class);
        assertThat(a.begin(key(), bob, model, false, 0)).isTrue();
        assertThat(uses(primary, nested.id(), team)).isZero();
        policies.replacePolicy(team, nested.id(), 2, fixed);
        assertThat(a.begin(key(), alice, model, false, 0)).isTrue();
        assertThat(uses(primary, nested.id(), team)).isOne();
        replica.replacePolicy(team, nested.id(), 3, composite);
        assertThat(uses(primary, nested.id(), team)).isZero();
        policies.deletePolicy(team, nested.id(), 4);

        var key = new LlmBudgetTags.Key(team, "team/" + team);
        a.spend().replaceBudgetTags(key, new LlmBudgetTags.Assignment(0, Map.of("region", "verified")));
        var byTag = LlmQuotaPolicy.fromJson(
                """
            {"name":"region","window":"day","max_requests":1,"group_by":"caller_tag:region",
             "conditions":[{"dimension":"tag:region","operator":"==","value":"verified"}]}
            """);
        var saved = policies.createPolicy(team, byTag);
        assertThat(a.begin(key(), alice, model, false, 0)).isTrue();
        assertThatThrownBy(() -> a.begin(key(), bob, model, false, 0)).isInstanceOf(LlmQuotaStore.Exceeded.class);
        policies.deletePolicy(team, saved.id(), 0);
    }

    private static void verifyMemberSelectors(
            JdbcIdentityStore identities,
            String team,
            String outside,
            JdbcLlmQuotaStore policies,
            JdbcLlmQuotaStore replica)
            throws Exception {
        identities.ensureBuiltInRoles();
        var member = identities.createUser("member-" + id(), null, null, "hash", false, List.of());
        identities.addTeamMembers(team, List.of(new MemberSeed(member.id(), "developer")));
        var memberCondition = LlmQuotaPolicy.fromJson(
                """
            {"name":"owner","conditions":[{"dimension":"member","operator":"==","value":"%s"}],
             "window":"day","max_requests":1}
            """
                        .formatted(member.id()));
        assertThatThrownBy(() -> policies.createPolicy(outside, memberCondition))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> policies.createPolicy(LlmRegistry.PLATFORM, memberCondition))
                .isInstanceOf(NoSuchElementException.class);
        var memberPolicy = policies.createPolicy(team, memberCondition);
        assertThat(replica.policy(team, memberPolicy.id())).isEqualTo(memberPolicy);
        policies.deletePolicy(team, memberPolicy.id(), 0);
        var ownerRule = LlmQuotaPolicy.fromJson(
                """
                {"name":"owner","window":"day","max_requests":1,"match":{"member_id":"%s"}}
                """
                        .formatted(member.id()));
        assertThatThrownBy(() -> policies.createPolicy(outside, ownerRule)).isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> policies.createPolicy(LlmRegistry.PLATFORM, ownerRule))
                .isInstanceOf(NoSuchElementException.class);
        var scoped = policies.createPolicy(team, ownerRule);
        assertThat(replica.policy(team, scoped.id())).isEqualTo(scoped);
        assertThat(identities.removeTeamMember(team, member.id())).isTrue();
        assertThatThrownBy(() -> policies.createPolicy(team, ownerRule)).isInstanceOf(NoSuchElementException.class);
        // Unrelated edits may retain an inert member, but cannot restore it once removed.
        replica.replacePolicy(team, scoped.id(), 0, ownerRule);
        var cleared = policies.replacePolicy(
                team, scoped.id(), 1, definition(new LlmQuotaPolicy.Match(null, null, null), TEAM, DAY, 1));
        assertThatThrownBy(() -> replica.replacePolicy(team, scoped.id(), 2, ownerRule))
                .isInstanceOf(NoSuchElementException.class);
        assertThat(policies.policy(team, scoped.id())).isEqualTo(cleared);
        policies.deletePolicy(team, scoped.id(), 2);
    }

    private static void verifyDatabaseMemberLimit(DataSource primary, DataSource secondary) throws Exception {
        var identities = new JdbcIdentityStore(primary);
        identities.ensureBuiltInRoles();
        var owner = identities.createUser("owner-" + id(), null, null, "hash", false, List.of());
        var peer = identities.createUser("peer-" + id(), null, null, "hash", false, List.of());
        var team = identities
                .createTeam("shared-" + id(), "", owner.id(), List.of(new MemberSeed(peer.id(), "developer")))
                .id();
        var quotas = new JdbcLlmQuotaStore(primary);
        var member = quotas.createPolicy(
                team,
                LlmQuotaPolicy.fromJson(
                        """
                {"name":"owner","window":"day","max_requests":1,"match":{"member_id":"%s"}}
                """
                                .formatted(owner.id())));
        // Even after a JDBC denial the same replica must still have this entire local allowance.
        var combined = quotas.createPolicy(
                team,
                LlmQuotaPolicy.fromJson(
                        """
                {"name":"combined","limits":{"rpd":1,"tpd":1,"concurrency":1},"match":{"member_id":"%s"}}
                """
                                .formatted(owner.id())));
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var registry = new JdbcLlmRegistry(primary, cipher);
        var provider = new LlmRegistry.Provider(id(), team, "up", "http://127.0.0.1:1234/v1", "openai", true, true, 0);
        registry.createProvider(provider, "fixture");
        var model = new LlmRegistry.Model(id(), team, "chat", provider.id(), "wire", true, 0);
        registry.createModel(model);
        var ownerToken = id();
        var peerToken = id();
        var ownerModel = grantedModel(registry, model, ownerToken, owner.id());
        var peerModel = grantedModel(registry, model, peerToken, peer.id());
        var limits = new LlmQuotaStore.Limits(null, null, null, 6L);
        quotas.replace(team, LlmQuotaStore.Scope.MODEL, model.id(), 0, limits);
        var window = new JdbcLlmQuotaSnapshot.Window(1, limits, 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO);
        var snapshot = new JdbcLlmQuotaSnapshot(
                Map.of(new JdbcLlmQuotaSnapshot.Key(team, LlmQuotaStore.Scope.MODEL, model.id()), window),
                Map.of(team, new JdbcLlmQuotaStore(secondary).policies(team)),
                Map.of());
        var route = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 60000, null).withQuotas(snapshot);
        var writer = new JdbcLlmUsageStore(primary);
        var reader = new JdbcLlmUsageStore(secondary);
        var counts = new LlmUsageStore.Counts(2, 1, null, 3);
        try (var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled());
                var prices = new LlmPriceSnapshot(writer);
                var a = LlmAsyncUsageStore.database(writer, queue, prices);
                var b = LlmAsyncUsageStore.database(reader, queue, prices)) {
            long now = System.currentTimeMillis();
            var first = key();
            assertThat(a.beginRoutedAdmission(first, ownerToken, ownerModel, false, now, 60000, false, route, null)
                            .admitted())
                    .isTrue();
            assertThat(reader.aggregate(team, ownerToken, model.id()).pending()).isOne();
            assertThat(a.finish(first, SUCCESS, counts, 10, null)).isTrue();
            assertThat(b.finish(first, SUCCESS, counts, 10, null)).isFalse();
            assertThatThrownBy(() -> a.beginRoutedAdmission(
                            key(), ownerToken, ownerModel, false, now, 60000, false, route, null))
                    .isInstanceOfSatisfying(LlmQuotaStore.Exceeded.class, e -> {
                        assertThat(e.refusal()).isNull();
                        assertThat(e.targetOnly()).isFalse();
                    });
            var next = key();
            assertThat(a.beginRoutedAdmission(next, peerToken, peerModel, false, now, 60000, false, route, null)
                            .admitted())
                    .isTrue();
            assertThat(a.finish(next, SUCCESS, counts, 10, null)).isTrue();

            // A fresh node has a local member slot, but both members exhausted the shared token ledger.
            var retry = key();
            assertThatThrownBy(() -> b.beginRoutedAdmission(
                            retry, ownerToken, ownerModel, false, now, 60000, false, route, null))
                    .isInstanceOfSatisfying(
                            LlmQuotaStore.Exceeded.class,
                            e -> assertThat(e.refusal().dimension()).isEqualTo(LlmQuotaStore.Dimension.DAILY_TOKENS));
            var settled = reader.aggregate(team, null, model.id());
            assertThat(settled.attempts()).isEqualTo(2);
            assertThat(settled.pending()).isZero();
            assertThat(settled.succeeded()).isEqualTo(2);
            assertThat(settled.total()).isEqualByComparingTo("6");
            // A single free token permits one reservation only if both refusals left balances unchanged.
            quotas.replace(
                    team, LlmQuotaStore.Scope.MODEL, model.id(), 1, new LlmQuotaStore.Limits(null, null, null, 7L));
            assertThat(b.beginRoutedAdmission(retry, ownerToken, ownerModel, false, now, 60000, false, route, null)
                            .admitted())
                    .isTrue();
            assertThat(b.finish(retry, SUCCESS, new LlmUsageStore.Counts(1, 0, null, 1), 10, null))
                    .isTrue();
            assertThat(writer.aggregate(team, ownerToken, model.id()).total()).isEqualByComparingTo("4");
            assertThat(writer.aggregate(team, peerToken, model.id()).total()).isEqualByComparingTo("3");
            assertThat(uses(primary, member.id(), team)).isZero();
            assertThat(uses(primary, combined.id(), team)).isZero();
            assertThat(queue.queued()).isZero();
        }
    }

    private static LlmRegistry.Model grantedModel(
            JdbcLlmRegistry registry, LlmRegistry.Model model, String token, String owner) throws Exception {
        String team = model.teamId();
        registry.issue(
                new ApiTokenRecord(
                        token, owner, token, Set.of("llm.invoke"), Set.of(team), false, 1, Long.MAX_VALUE, null),
                Set.of(model.id()));
        var route = registry.resolveGranted(token, team, model.name());
        var selected = registry.dispatchGranted(
                token,
                route,
                null,
                owner,
                new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                () -> {},
                (picked, adapter, uri, secret) -> picked);
        assertThat(selected.selectedMemberId()).isEqualTo(owner);
        return selected;
    }

    private static long uses(DataSource db, String policy, String bucket) throws Exception {
        try (var c = db.getConnection();
                var statement = c.prepareStatement(
                        "SELECT requests_used FROM clever_llm_rate_counter WHERE policy_id=? AND bucket_id=?")) {
            statement.setString(1, policy);
            statement.setString(2, bucket);
            try (var rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0;
            }
        }
    }

    private static boolean admit(JdbcLlmUsageStore usage, LlmUsageStore.Key key, String caller, LlmRegistry.Model model)
            throws Exception {
        try {
            return usage.begin(key, caller, model, false, 0);
        } catch (LlmQuotaStore.Exceeded expected) {
            return false;
        }
    }

    private static LlmQuotaPolicy.Definition definition(
            LlmQuotaPolicy.Match match, LlmQuotaPolicy.Group group, LlmQuotaPolicy.Window window, long limit) {
        return new LlmQuotaPolicy.Definition("test", true, match, group, window, limit, List.of());
    }

    private static String caller(DataSource db, String team) throws Exception {
        return caller(db, team, id());
    }

    private static String caller(DataSource db, String team, String id) throws Exception {
        new JdbcApiTokenStore(db)
                .create(new ApiTokenRecord(
                        id, "quota-test", id, Set.of("llm.invoke"), Set.of(team), false, 1, Long.MAX_VALUE, null));
        return id;
    }

    private static LlmRegistry.Model model(JdbcLlmRegistry registry, String team) throws Exception {
        var provider = new LlmRegistry.Provider(id(), team, "up", "https://example.org", "openai", true, false, 0);
        registry.createProvider(provider, null);
        var model = new LlmRegistry.Model(id(), team, "chat", provider.id(), "native", true, 0);
        registry.createModel(model);
        return model;
    }

    private static LlmUsageStore.Key key() {
        return new LlmUsageStore.Key(id(), 1);
    }

    private static String id() {
        // Ensure resource selectors have a case variant on any run.
        return "a" + UUID.randomUUID().toString().substring(1);
    }
}

package icu.funkye.clever.llm;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.MemberSeed;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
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
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(3);
        try (var primary = new HikariDataSource(config);
                var secondary = new HikariDataSource(config);
                var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            new JdbcSchemaMigrator(primary, dialect).migrate();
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

            // A stale window is reset by the next transaction using the authoritative database clock.
            try (var c = primary.getConnection();
                    var statement = c.prepareStatement(
                            "UPDATE clever_llm_rate_counter SET window_slot=window_slot-1 WHERE policy_id=?")) {
                statement.setString(1, shared.id());
                assertThat(statement.executeUpdate()).isEqualTo(1);
            }
            assertThat(b.begin(key(), denied, model, false, 0)).isTrue();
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

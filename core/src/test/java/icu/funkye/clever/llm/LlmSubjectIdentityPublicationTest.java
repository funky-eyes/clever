package icu.funkye.clever.llm;

import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.MemberSeed;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.SessionTokenStore;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader.Snapshot;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.plugins.PluginRuntimeStore;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Issue #436. Each publication decides, per subject, whether the subject keeps its identity. Only a change confined
 * to other subjects' own user records lets a subject keep it. Any other change starts a new identity for every
 * subject, so a subject that lost and regained authority is never treated as uninterrupted.
 */
class LlmSubjectIdentityPublicationTest {
    /** A write performed between two publications. */
    @FunctionalInterface
    private interface Change {
        void apply(Fixture f) throws Exception;
    }

    record Case(String name, Change change) {}

    @Test
    void anotherSubjectsUserRecordLeavesTheCallersIdentityIntact() throws Exception {
        try (var f = new Fixture()) {
            var before = f.publish();
            f.switchRole(f.other, "viewer", "developer");
            assertThat(f.publish().carriesSubjectIdentity(before.subjectIdentity(f.owner)))
                    .isTrue();
        }
    }

    @Test
    void theCallersOwnUserRecordStartsANewIdentityForTheCallerOnly() throws Exception {
        try (var f = new Fixture()) {
            var before = f.publish();
            f.switchRole(f.owner, "viewer", "developer");
            var after = f.publish();
            assertThat(after.carriesSubjectIdentity(before.subjectIdentity(f.owner)))
                    .isFalse();
            assertThat(after.carriesSubjectIdentity(before.subjectIdentity(f.other)))
                    .isTrue();
        }
    }

    @Test
    void aNewSubjectDoesNotDisturbExistingIdentities() throws Exception {
        try (var f = new Fixture()) {
            var before = f.publish();
            f.identities.createUser("newcomer", null, null, "hash", false, List.of());
            assertThat(f.publish().carriesSubjectIdentity(before.subjectIdentity(f.owner)))
                    .isTrue();
        }
    }

    @Test
    void aChangeOutsideUserRecordsStartsANewIdentityForEverySubject() throws Exception {
        // Each of these can alter what any subject may do, so no subject keeps its identity.
        var usd = LlmSpendStore.Currency.USD;
        var price = new LlmSpendStore.Price(usd, BigDecimal.TEN, null, BigDecimal.TEN, BigDecimal.TEN, null);
        List<Case> cases = List.of(
                new Case("token", f -> f.issueToken("second")),
                new Case("existing session revoked", f -> f.revokeSession()),
                new Case(
                        "plugin runtime",
                        f -> f.stores().require(PluginRuntimeStore.class).setGloballyEnabled(true, "test")),
                new Case("price", f -> f.usage.spend().replacePricing("provider", "upstream", 1, price)),
                new Case(
                        "team budget",
                        f -> f.usage.spend().replaceBudget(f.team, new LlmSpendStore.Budget(0, usd, BigDecimal.TEN))),
                new Case("quota", f -> f.stores()
                        .require(LlmQuotaStore.class)
                        .replace(
                                f.team,
                                LlmQuotaStore.Scope.CALLER,
                                "caller",
                                0,
                                new LlmQuotaStore.Limits(null, 1L, null, null))),
                new Case(
                        "routing",
                        f -> f.registry.replaceFallbacks(
                                f.team,
                                "model",
                                new LlmRegistry.Fallbacks(
                                        0,
                                        List.of(),
                                        LlmRegistry.RoutingStrategy.FAILOVER,
                                        1,
                                        LlmRetryPolicy.DEFAULT,
                                        new LlmHealthPolicy(1, 10_000)))));
        for (var item : cases) {
            try (var f = new Fixture()) {
                var before = f.publish();
                item.change().apply(f);
                var after = f.publish();
                assertThat(after.carriesSubjectIdentity(before.subjectIdentity(f.owner)))
                        .as("%s must start a new identity for the caller", item.name())
                        .isFalse();
                assertThat(after.carriesSubjectIdentity(before.subjectIdentity(f.other)))
                        .as("%s must start a new identity for every subject", item.name())
                        .isFalse();
            }
        }
    }

    @Test
    void aRevertedChangeOfTheCallerNeverRestoresItsEarlierIdentity() throws Exception {
        try (var f = new Fixture()) {
            var original = f.publish();
            f.switchRole(f.owner, "viewer", "developer");
            var changed = f.publish();
            f.switchRole(f.owner, "developer", "viewer");
            var reverted = f.publish();
            // The user records now equal the original ones, but authority changed twice in between.
            assertThat(reverted.carriesSubjectIdentity(original.subjectIdentity(f.owner)))
                    .isFalse();
            assertThat(reverted.carriesSubjectIdentity(changed.subjectIdentity(f.owner)))
                    .isFalse();
        }
    }

    @Test
    void aRevertedChangeOfAnotherSubjectNeverDisturbsTheCaller() throws Exception {
        try (var f = new Fixture()) {
            var original = f.publish();
            f.switchRole(f.other, "viewer", "developer");
            f.publish();
            f.switchRole(f.other, "developer", "viewer");
            assertThat(f.publish().carriesSubjectIdentity(original.subjectIdentity(f.owner)))
                    .isTrue();
        }
    }

    @Test
    void anUnrelatedChangeAfterALaterOneNeverBringsTheEarlierIdentityBack() throws Exception {
        try (var f = new Fixture()) {
            var original = f.publish();
            f.switchRole(f.other, "viewer", "developer");
            var kept = f.publish();
            f.issueToken("second");
            var replaced = f.publish();
            f.switchRole(f.other, "developer", "viewer");
            assertThat(kept.carriesSubjectIdentity(original.subjectIdentity(f.owner)))
                    .isTrue();
            assertThat(replaced.carriesSubjectIdentity(original.subjectIdentity(f.owner)))
                    .isFalse();
            assertThat(f.publish().carriesSubjectIdentity(replaced.subjectIdentity(f.owner)))
                    .isTrue();
        }
    }

    @Test
    void aSubjectThatIsNotAnEnabledUserOfTheSnapshotGetsNoIdentity() throws Exception {
        // An exemption may only be given to a subject the snapshot can vouch for.
        try (var f = new Fixture()) {
            var published = f.publish();
            assertThat(published.subjectIdentity(null)).isNull();
            assertThat(published.subjectIdentity("no-such-subject")).isNull();

            f.stores().require(SessionTokenStore.class);
            try (var c = f.open();
                    var statement = c.prepareStatement("UPDATE clever_user SET enabled=FALSE WHERE id=?")) {
                statement.setString(1, f.owner);
                assertThat(statement.executeUpdate()).isOne();
            }
            var disabled = f.publish();
            assertThat(disabled.subjectIdentity(f.owner))
                    .as("a disabled subject must not be exempted from any later change")
                    .isNull();
            assertThat(disabled.subjectIdentity(f.other)).isNotNull();
        }
    }

    @Test
    void aDeletedAndRecreatedSubjectNeverKeepsItsEarlierIdentity() throws Exception {
        // Removing and re-adding a user with the same id is a change of that subject, not a return to before.
        try (var f = new Fixture()) {
            var original = f.publish();
            // Deleting a user who owns sessions or tokens also changes credential state, which starts a new
            // identity for everyone. This user owns neither, so only its own record changes.
            f.deleteUser(f.plain);
            var deleted = f.publish();
            assertThat(deleted.carriesSubjectIdentity(original.subjectIdentity(f.owner)))
                    .isTrue();
            f.recreateUser(f.plain);
            var recreated = f.publish();
            assertThat(recreated.carriesSubjectIdentity(original.subjectIdentity(f.plain)))
                    .isFalse();
            assertThat(deleted.subjectIdentity(f.plain)).isNull();
            assertThat(recreated.carriesSubjectIdentity(original.subjectIdentity(f.owner)))
                    .isTrue();
        }
    }

    @Test
    void aChangeConfinedToOtherSubjectsStopsAtADeletedSubjectEntry() throws Exception {
        // A removed user must not stay in the table as a stale exemption that a later subject could inherit.
        try (var f = new Fixture()) {
            // Every change of this subject gives it a new identity of its own.
            var earlier = new java.util.ArrayList<Snapshot.SubjectIdentity>();
            for (int i = 0; i < 3; i++) {
                f.switchRole(f.plain, i % 2 == 0 ? "viewer" : "developer", i % 2 == 0 ? "developer" : "viewer");
                var published = f.publish();
                for (var identity : earlier)
                    assertThat(published.carriesSubjectIdentity(identity)).isFalse();
                earlier.add(published.subjectIdentity(f.plain));
            }
            var beforeDelete = f.publish();
            f.deleteUser(f.plain);
            var afterDelete = f.publish();
            // The removed subject keeps nothing: no identity it ever had can still be used, however many
            // changes it accumulated, and the other subject is unaffected.
            for (var identity : earlier)
                assertThat(afterDelete.carriesSubjectIdentity(identity)).isFalse();
            assertThat(afterDelete.subjectIdentity(f.plain)).isNull();
            assertThat(afterDelete.carriesSubjectIdentity(beforeDelete.subjectIdentity(f.owner)))
                    .isTrue();
            f.recreateUser(f.plain);
            var recreated = f.publish();
            // Returning starts a new identity: none of the earlier ones is restored.
            for (var identity : earlier)
                assertThat(recreated.carriesSubjectIdentity(identity)).isFalse();
            assertThat(recreated.carriesSubjectIdentity(recreated.subjectIdentity(f.plain)))
                    .isTrue();
            assertThat(recreated.carriesSubjectIdentity(beforeDelete.subjectIdentity(f.owner)))
                    .isTrue();
        }
    }

    @Test
    void aCandidateWithoutAPredecessorStillGivesEverySubjectAnIdentity() {
        var candidate = new Snapshot(null, null, java.util.Map.of(), null, null, null);
        Snapshot.preparePublication(null, candidate);
        // Without an authentication snapshot no subject can be vouched for.
        assertThat(candidate.subjectIdentity("any-subject")).isNull();
    }

    /**
     * Two store instances over one H2 database. A third user creates the team, so that the caller and the other
     * member are both ordinary members whose roles may be switched.
     */
    private static final class Fixture implements AutoCloseable {
        private final String url;
        private final JdbcStorageBackend replicaA;
        private final JdbcStorageBackend replicaB;
        private final IdentityStore identities;
        private final LlmRegistry registry;
        private final JdbcLlmUsageStore usage;
        private final String team;
        private final String owner;
        private final String other;
        private final String plain;
        private final String session;
        private final long now = Instant.now().getEpochSecond();
        private Snapshot previous;

        Fixture() throws Exception {
            url = "jdbc:h2:mem:subject-identity-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
            var config = LlmSnapshotCallerTest.config(url);
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            replicaA = new JdbcStorageBackend(config, cipher);
            try {
                replicaB = new JdbcStorageBackend(config, cipher);
            } catch (Exception | Error failure) {
                try (replicaA) {
                    throw failure;
                }
            }
            identities = stores().require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            String creator = identities
                    .createUser("creator", null, null, "hash", false, List.of())
                    .id();
            owner = identities
                    .createUser("owner", null, null, "hash", false, List.of())
                    .id();
            other = identities
                    .createUser("other", null, null, "hash", false, List.of())
                    .id();
            plain = identities
                    .createUser("plain", null, null, "hash", false, List.of())
                    .id();
            team = identities
                    .createTeam(
                            "team",
                            "",
                            creator,
                            List.of(
                                    new MemberSeed(owner, "viewer"),
                                    new MemberSeed(other, "viewer"),
                                    new MemberSeed(plain, "viewer")))
                    .id();
            registry = stores().require(LlmRegistry.class);
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "provider", team, "provider", "http://127.0.0.1:1/v1", "openai", true, true, 0),
                    "secret");
            registry.createModel(new LlmRegistry.Model("model", team, "chat", "provider", "upstream", true, 0));
            usage = (JdbcLlmUsageStore) stores().require(LlmUsageStore.class);
            usage.spend()
                    .replacePricing(
                            "provider",
                            "upstream",
                            0,
                            new LlmSpendStore.Price(
                                    LlmSpendStore.Currency.USD,
                                    BigDecimal.ONE,
                                    null,
                                    BigDecimal.ONE,
                                    BigDecimal.ONE,
                                    null));
            issueToken("caller");
            // Joining the team advanced the user version, so it is read right before the session is issued.
            long version = identities.findUserById(other).orElseThrow().version();
            session = new SessionTokenService(stores().require(SessionTokenStore.class))
                    .issue(
                            new LocalJwtService(Optional.of("test-only-llm-subject-identity-signing-key")),
                            other,
                            null,
                            version,
                            now,
                            now + 3600)
                    .record()
                    .jti();
        }

        private icu.funkye.clever.persistence.StoreRegistry stores() {
            return replicaA.stores();
        }

        /** Loads the next snapshot and publishes it the way the gateway does, with the previous one as context. */
        Snapshot publish() throws Exception {
            var next = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(replicaB.stores())
                    .load();
            Snapshot.preparePublication(previous, next);
            previous = next;
            return next;
        }

        void switchRole(String user, String from, String to) throws Exception {
            identities.replaceTeamMemberRole(team, user, from, to);
        }

        void issueToken(String id) throws Exception {
            stores().require(LlmCallerStore.class)
                    .issue(
                            new ApiTokenRecord(
                                    id, owner, id, Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null),
                            Set.of("model"));
        }

        /** A separate connection to the same in-memory database, for writes no store API exposes. */
        java.sql.Connection open() throws Exception {
            return java.sql.DriverManager.getConnection(url, "sa", "");
        }

        void deleteUser(String user) throws Exception {
            try (var c = open();
                    var statement = c.prepareStatement("DELETE FROM clever_user WHERE id=?")) {
                statement.setString(1, user);
                assertThat(statement.executeUpdate()).isOne();
            }
        }

        /** Re-creates a user with the very same id, which no ordinary API allows. */
        void recreateUser(String user) throws Exception {
            try (var c = open();
                    var statement = c.prepareStatement(
                            "INSERT INTO clever_user (id,username,display_name,enabled,is_admin,created_at,updated_at,version) VALUES (?,?,?,TRUE,FALSE,0,0,0)")) {
                statement.setString(1, user);
                statement.setString(2, "recreated-" + user);
                statement.setString(3, "recreated-" + user);
                assertThat(statement.executeUpdate()).isOne();
            }
        }

        void revokeSession() throws Exception {
            stores().require(SessionTokenStore.class).revoke(session, other, now + 1);
        }

        @Override
        public void close() throws Exception {
            try (replicaB) {
                replicaA.close();
            }
        }
    }
}

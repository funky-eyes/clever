package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.MemberSeed;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader.Snapshot;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Issue #436. The per-subject identity table must not keep an entry for a subject that was deleted or disabled:
 * a later change to that subject would otherwise reuse the entry, and a deleted subject's id would accumulate.
 * This class sits in the loader's package so it can read the real number of entries without reflection.
 */
class JdbcLlmSubjectIdentityTableTest {
    private static final String OWNER = "owner";
    private static final String OTHER = "other";

    @Test
    void deletingADisabledOrRemovedSubjectReallyRemovesItsEntry() throws Exception {
        try (var f = new Fixture()) {
            // Give the subject an entry of its own, as any change to its record does.
            f.switchRole(f.other, "viewer", "developer");
            assertThat(f.publish().entries()).isOne();

            f.deleteUser(f.other);
            var deleted = f.publish();
            assertThat(deleted.entries())
                    .as("a deleted subject leaves no entry")
                    .isZero();
            assertThat(deleted.subjectIdentity(f.other)).isNull();
        }
    }

    @Test
    void disablingASubjectReallyRemovesItsEntry() throws Exception {
        try (var f = new Fixture()) {
            f.switchRole(f.other, "viewer", "developer");
            f.publish();
            f.disableUser(f.other);
            var disabled = f.publish();
            assertThat(disabled.entries())
                    .as("a disabled subject leaves no entry")
                    .isZero();
            assertThat(disabled.subjectIdentity(f.other)).isNull();
        }
    }

    @Test
    void aSubjectThatReturnsAfterDeletionStartsANewIdentityAndKeepsOneEntry() throws Exception {
        try (var f = new Fixture()) {
            f.switchRole(f.other, "viewer", "developer");
            var before = f.publish();
            var earlier = before.subjectIdentity(f.other);

            f.deleteUser(f.other);
            assertThat(f.publish().entries()).isZero();

            f.recreateUser(f.other);
            var recreated = f.publish();
            assertThat(recreated.entries())
                    .as("the returned subject holds exactly one entry")
                    .isOne();
            assertThat(recreated.carriesSubjectIdentity(earlier)).isFalse();
            assertThat(recreated.carriesSubjectIdentity(recreated.subjectIdentity(f.other)))
                    .isTrue();
        }
    }

    @Test
    void unchangedRecordsReuseThePredecessorTableWithoutGrowingIt() throws Exception {
        try (var f = new Fixture()) {
            f.switchRole(f.other, "viewer", "developer");
            var first = f.publish();
            var second = f.publish();
            assertThat(second.entries()).isOne();
            assertThat(second.sameTable(first))
                    .as("nothing is copied when nothing changed")
                    .isTrue();
        }
    }

    /** One H2 database, one loader; writes go through the stores or plain SQL for what no store exposes. */
    private static final class Fixture implements AutoCloseable {
        private final JdbcStorageBackend backend;
        private final String url;
        private final String owner;
        private final String other;
        private final String team;
        private Snapshot previous;

        Fixture() throws Exception {
            url = "jdbc:h2:mem:subject-table-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
            backend = new JdbcStorageBackend(
                    config(url),
                    SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32]))));
            var identities = backend.stores().require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            String creator = identities
                    .createUser("creator", null, null, "hash", false, List.of())
                    .id();
            owner = identities
                    .createUser(OWNER, null, null, "hash", false, List.of())
                    .id();
            other = identities
                    .createUser(OTHER, null, null, "hash", false, List.of())
                    .id();
            team = identities
                    .createTeam(
                            "team",
                            "",
                            creator,
                            List.of(new MemberSeed(owner, "viewer"), new MemberSeed(other, "viewer")))
                    .id();
            var registry = backend.stores().require(LlmRegistry.class);
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "provider", team, "provider", "http://127.0.0.1:1/v1", "openai", true, true, 0),
                    "secret");
            registry.createModel(new LlmRegistry.Model("model", team, "chat", "provider", "upstream", true, 0));
            // A first publication, so that later writes are changes against a published predecessor.
            publish();
        }

        Snapshot publish() throws Exception {
            var next = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(backend.stores())
                    .load();
            Snapshot.preparePublication(previous, next);
            previous = next;
            return next;
        }

        void switchRole(String user, String from, String to) throws Exception {
            backend.stores().require(IdentityStore.class).replaceTeamMemberRole(team, user, from, to);
        }

        void deleteUser(String user) throws Exception {
            sql("DELETE FROM clever_user WHERE id=?", user);
        }

        void disableUser(String user) throws Exception {
            sql("UPDATE clever_user SET enabled=FALSE WHERE id=?", user);
        }

        /** Re-creates a user with the very same id and as enabled, which no ordinary API allows. */
        void recreateUser(String user) throws Exception {
            try (var c = open();
                    var s = c.prepareStatement(
                            "INSERT INTO clever_user (id,username,display_name,enabled,is_admin,created_at,updated_at,version) VALUES (?,?,?,TRUE,FALSE,0,0,0)")) {
                s.setString(1, user);
                s.setString(2, "recreated-" + user);
                s.setString(3, "recreated-" + user);
                assertThat(s.executeUpdate()).isOne();
            }
        }

        private void sql(String statement, String user) throws Exception {
            try (var c = open();
                    var s = c.prepareStatement(statement)) {
                s.setString(1, user);
                assertThat(s.executeUpdate()).isOne();
            }
        }

        private static CleverConfig config(String url) throws Exception {
            CleverConfig defaults = CleverConfig.fromSystem();
            var components = CleverConfig.class.getRecordComponents();
            Class<?>[] types = new Class<?>[components.length];
            Object[] values = new Object[components.length];
            for (int i = 0; i < components.length; i++) {
                types[i] = components[i].getType();
                values[i] = switch (components[i].getName()) {
                    case "databaseUrl" -> url;
                    case "databaseDialect" -> "h2";
                    case "databaseUser" -> "sa";
                    case "databasePassword" -> "";
                    default -> components[i].getAccessor().invoke(defaults);
                };
            }
            return CleverConfig.class.getDeclaredConstructor(types).newInstance(values);
        }

        private java.sql.Connection open() throws Exception {
            return java.sql.DriverManager.getConnection(url, "sa", "");
        }

        @Override
        public void close() throws Exception {
            backend.close();
        }
    }
}

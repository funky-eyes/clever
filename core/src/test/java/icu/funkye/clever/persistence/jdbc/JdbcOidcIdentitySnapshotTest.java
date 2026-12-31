package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.PendingExternalMemberSeed;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class JdbcOidcIdentitySnapshotTest {
    private static final String ISSUER = "https://login.example.com/oidc";

    @Test
    void h2() throws Exception {
        exercise(
                "jdbc:h2:mem:oidc_identity_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
                "sa",
                "",
                StandardDatabaseDialect.H2);
    }

    @Test
    void postgres() throws Exception {
        external("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    void mysql() throws Exception {
        external("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    private static void external(String engine, StandardDatabaseDialect dialect) throws Exception {
        assumeTrue("true".equals(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")));
        String url = System.getenv("CLEVER_TEST_" + engine + "_URL");
        assumeTrue(url != null && !url.isBlank());
        exercise(
                url,
                System.getenv("CLEVER_TEST_" + engine + "_USER"),
                System.getenv("CLEVER_TEST_" + engine + "_PASSWORD"),
                dialect);
    }

    private static void exercise(String url, String username, String password, StandardDatabaseDialect dialect)
            throws Exception {
        var config = new HikariConfig();
        config.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
        config.setJdbcUrl(url);
        config.setUsername(username);
        config.setPassword(password);
        try (var ds = new HikariDataSource(config)) {
            new JdbcSchemaMigrator(ds, dialect).migrate();
            var store = new JdbcIdentityStore(ds);
            store.ensureBuiltInRoles();
            String subject = "subject-" + UUID.randomUUID();
            var user = store.findOrCreateOidcUser(ISSUER, subject, "person", null, false, "Person", true);
            var team = store.createTeam("OIDC-" + UUID.randomUUID(), null, null, List.of());
            store.addTeamMembers(team.id(), List.of(new icu.funkye.clever.auth.MemberSeed(user.id(), "developer")));
            var authLoader = new JdbcAuthenticationSnapshotLoader(ds, () -> 101, true);
            var authBefore = authLoader.load();
            assertThat(new JdbcAuthenticationSnapshotLoader(ds).load().oidcCandidates())
                    .isNull();
            JdbcOidcIdentitySnapshot before;
            try (Connection connection = ds.getConnection()) {
                before = JdbcOidcIdentitySnapshot.load(connection);
            }
            assertThat(before.resolve(ISSUER, subject, null, false))
                    .isEqualTo(
                            new JdbcOidcIdentitySnapshot.Resolution(JdbcOidcIdentitySnapshot.State.MAPPED, user.id()));
            assertThat(authBefore
                            .oidcCandidates()
                            .resolve(ISSUER, subject, null, false)
                            .userId())
                    .isEqualTo(user.id());
            var expectedPrincipal = store.resolveOidcPrincipal(user.id());
            var snapshotPrincipal = authBefore.authenticateOidcCandidate(ISSUER, subject, null, false);
            assertThat(snapshotPrincipal.subject()).isEqualTo(expectedPrincipal.subject());
            assertThat(snapshotPrincipal.credentialType()).isEqualTo(expectedPrincipal.credentialType());
            assertThat(snapshotPrincipal.adminBypass()).isEqualTo(expectedPrincipal.adminBypass());
            assertThat(snapshotPrincipal.teams()).isEqualTo(expectedPrincipal.teams());
            assertThat(snapshotPrincipal.permissions()).isEqualTo(expectedPrincipal.permissions());
            assertThat(snapshotPrincipal.teamPermissions()).isEqualTo(expectedPrincipal.teamPermissions());
            assertThat(snapshotPrincipal.userIdentity().id()).isEqualTo(user.id());
            assertThat(authBefore.sameData(authLoader.load())).isTrue();
            assertThat(before.resolve(ISSUER, subject.toUpperCase(java.util.Locale.ROOT), null, false)
                            .state())
                    .isEqualTo(JdbcOidcIdentitySnapshot.State.NEEDS_PROVISIONING);
            assertThat(before.resolve(ISSUER + "/different", subject, null, false)
                            .state())
                    .isEqualTo(JdbcOidcIdentitySnapshot.State.NEEDS_PROVISIONING);
            assertThatThrownBy(() -> before.resolve(ISSUER, " ", null, false))
                    .isInstanceOf(AuthenticationException.class);

            icu.funkye.clever.auth.PendingExternalTeamMemberRecord subjectInvite;
            try (Connection coherent = ds.getConnection()) {
                coherent.setAutoCommit(false);
                var priorGeneration = authLoader.load(coherent);
                subjectInvite = store.addPendingExternalTeamMember(
                        team.id(), new PendingExternalMemberSeed(ISSUER, subject, null, "developer"));
                var committed = authLoader.load(coherent);
                assertThat(priorGeneration
                                .oidcCandidates()
                                .resolve(ISSUER, subject, null, false)
                                .state())
                        .isEqualTo(JdbcOidcIdentitySnapshot.State.MAPPED);
                assertThat(committed
                                .oidcCandidates()
                                .resolve(ISSUER, subject, null, false)
                                .state())
                        .isEqualTo(JdbcOidcIdentitySnapshot.State.PENDING_INVITATION);
                assertThatThrownBy(() -> committed.authenticateOidcCandidate(ISSUER, subject, null, false))
                        .isInstanceOf(AuthenticationException.class);
                coherent.commit();
            }
            var subjectView = authLoader.load();
            assertThat(authBefore.sameData(subjectView)).isFalse();
            assertThat(subjectView
                            .oidcCandidates()
                            .resolve(ISSUER, subject, null, false)
                            .state())
                    .isEqualTo(JdbcOidcIdentitySnapshot.State.PENDING_INVITATION);
            assertThatThrownBy(() -> subjectView.authenticateOidcCandidate(ISSUER, subject, null, false))
                    .isInstanceOf(AuthenticationException.class);
            assertThat(store.removePendingExternalTeamMember(team.id(), subjectInvite.id()))
                    .isTrue();
            assertThat(authBefore.sameData(authLoader.load())).isTrue();

            var pending = store.addPendingExternalTeamMember(
                    team.id(), new PendingExternalMemberSeed(ISSUER, null, "person@example.com", "viewer"));
            JdbcOidcIdentitySnapshot after;
            try (Connection connection = ds.getConnection()) {
                after = JdbcOidcIdentitySnapshot.load(connection);
            }
            assertThat(after.sameData(before)).isFalse();
            assertThat(authBefore.sameData(authLoader.load())).isFalse();
            assertThat(after.resolve(ISSUER, subject, " PERSON@example.com ", true)
                            .state())
                    .isEqualTo(JdbcOidcIdentitySnapshot.State.PENDING_INVITATION);
            assertThat(after.resolve(ISSUER, subject, "person@example.com", false)
                            .state())
                    .isEqualTo(JdbcOidcIdentitySnapshot.State.MAPPED);
            assertThat(before.resolve(ISSUER, subject, "person@example.com", true)
                            .state())
                    .isEqualTo(JdbcOidcIdentitySnapshot.State.MAPPED);
            assertThat(store.listPendingExternalTeamMembers(team.id())).containsExactly(pending);

            try (Connection connection = ds.getConnection();
                    var update = connection.prepareStatement(
                            "UPDATE clever_pending_external_team_member SET role_name='team_admin' WHERE id=?")) {
                update.setString(1, pending.id());
                assertThat(update.executeUpdate()).isEqualTo(1);
            }
            JdbcOidcIdentitySnapshot privileged;
            try (Connection connection = ds.getConnection()) {
                privileged = JdbcOidcIdentitySnapshot.load(connection);
            }
            assertThat(privileged.sameData(after)).isFalse();
            assertThat(privileged
                            .resolve(ISSUER, subject, "person@example.com", true)
                            .state())
                    .isEqualTo(JdbcOidcIdentitySnapshot.State.PENDING_INVITATION);
            assertThatThrownBy(() -> store.findOrCreateOidcUser(
                            ISSUER, subject, "person", "person@example.com", true, "Person", true))
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessageContaining("Privileged pending OIDC membership");

            assertThat(store.removePendingExternalTeamMember(team.id(), pending.id()))
                    .isTrue();
            try (Connection connection = ds.getConnection();
                    var update = connection.prepareStatement("UPDATE clever_user SET enabled=? WHERE id=?")) {
                update.setBoolean(1, false);
                update.setString(2, user.id());
                assertThat(update.executeUpdate()).isEqualTo(1);
            }
            var disabled = authLoader.load();
            assertThatThrownBy(() -> disabled.authenticateOidcCandidate(ISSUER, subject, null, false))
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessageContaining("User unavailable");

            try (Connection connection = ds.getConnection()) {
                String originalHash;
                try (var query = connection.prepareStatement(
                        "SELECT identity_hash FROM clever_external_identity WHERE user_id=?")) {
                    query.setString(1, user.id());
                    try (var rows = query.executeQuery()) {
                        assertThat(rows.next()).isTrue();
                        originalHash = rows.getString(1);
                        assertThat(rows.next()).isFalse();
                    }
                }
                try {
                    try (var update = connection.prepareStatement(
                            "UPDATE clever_external_identity SET identity_hash=UPPER(identity_hash) WHERE user_id=?")) {
                        update.setString(1, user.id());
                        assertThat(update.executeUpdate()).isEqualTo(1);
                    }
                    try (Connection reader = ds.getConnection()) {
                        assertThatThrownBy(() -> JdbcOidcIdentitySnapshot.load(reader))
                                .hasMessageContaining("Invalid OIDC snapshot hash");
                    }
                } finally {
                    try (var restore = connection.prepareStatement(
                            "UPDATE clever_external_identity SET identity_hash=? WHERE user_id=?")) {
                        restore.setString(1, originalHash);
                        restore.setString(2, user.id());
                        assertThat(restore.executeUpdate()).isEqualTo(1);
                    }
                }
                assertThat(JdbcOidcIdentitySnapshot.load(connection)).isNotNull();
            }
        }
    }
}

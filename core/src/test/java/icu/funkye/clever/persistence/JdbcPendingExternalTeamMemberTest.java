package icu.funkye.clever.persistence;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.PendingExternalMemberSeed;
import icu.funkye.clever.auth.PendingExternalTeamMemberRecord;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.TeamMemberRecord;
import icu.funkye.clever.auth.TeamRecord;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcPendingExternalTeamMemberTest {
    private static final String ISSUER = "https://login.example.com/oidc";

    @Test
    void repeatedIdentityInitializationDoesNotProduceConstraintErrors() throws Exception {
        JdbcIdentityStore store = store("repeat_identity_initialization");
        store.ensureBootstrapAdmin("admin", null, "hash");
        Logger logger = (Logger) org.slf4j.LoggerFactory.getLogger("icu.funkye.clever.caught-exceptions");
        ListAppender<ILoggingEvent> events = new ListAppender<>();
        events.start();
        logger.addAppender(events);
        try {
            store.ensureBuiltInRoles();
            store.ensureBootstrapAdmin("admin", null, "hash");
            assertThat(events.list).isEmpty();
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }

    @Test
    void pendingSubjectAuthorizesFirstLoginWhenGlobalJitIsDisabled() throws Exception {
        JdbcIdentityStore store = store("pending_subject");
        TeamRecord team = store.createTeam("Finance", null, null, List.of());
        PendingExternalTeamMemberRecord pending = store.addPendingExternalTeamMember(
                team.id(), new PendingExternalMemberSeed(ISSUER, "employee-123", null, "developer"));

        assertThat(pending.matchType()).isEqualTo("subject");
        assertThat(store.listPendingExternalTeamMembers(team.id())).containsExactly(pending);

        UserRecord user =
                store.findOrCreateOidcUser(ISSUER, "employee-123", "alice", "alice@example.com", true, "Alice", false);

        assertThat(store.listPendingExternalTeamMembers(team.id())).isEmpty();
        assertThat(store.listTeamMembers(team.id()))
                .extracting(TeamMemberRecord::userId, TeamMemberRecord::role)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(user.id(), "developer"));
        Principal principal = store.resolveOidcPrincipal(user.id());
        assertThat(principal.teams()).containsExactly(team.id());
        assertThat(principal.hasPermission("tools.execute", team.id())).isTrue();
    }

    @Test
    void verifiedEmailRuleRemainsPendingUntilIdpMarksEmailVerified() throws Exception {
        JdbcIdentityStore store = store("pending_verified_email");
        TeamRecord team = store.createTeam("Risk", null, null, List.of());
        PendingExternalTeamMemberRecord pending = store.addPendingExternalTeamMember(
                team.id(), new PendingExternalMemberSeed(ISSUER, null, "person@example.com", "viewer"));

        assertThatThrownBy(() -> store.findOrCreateOidcUser(
                        ISSUER, "subject-a", "person", "person@example.com", false, "Person", false))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("not provisioned");
        assertThat(store.listPendingExternalTeamMembers(team.id())).containsExactly(pending);

        UserRecord user =
                store.findOrCreateOidcUser(ISSUER, "subject-a", "person", "PERSON@example.com", true, "Person", false);

        assertThat(store.listPendingExternalTeamMembers(team.id())).isEmpty();
        assertThat(store.listTeamMembers(team.id()))
                .extracting(TeamMemberRecord::userId)
                .containsExactly(user.id());
    }

    @Test
    void verifiedEmailRuleNeverAutoLinksAnUnrelatedLocalUser() throws Exception {
        JdbcIdentityStore store = store("pending_email_collision");
        UserRecord local = store.createUser("local-user", "shared@example.com", "Local User", "hash", false, List.of());
        TeamRecord team = store.createTeam("Operations", null, null, List.of());
        store.addPendingExternalTeamMember(
                team.id(), new PendingExternalMemberSeed(ISSUER, null, "shared@example.com", "viewer"));

        UserRecord oidc = store.findOrCreateOidcUser(
                ISSUER, "external-subject", "external-user", "shared@example.com", true, "External User", false);

        assertThat(oidc.id()).isNotEqualTo(local.id());
        assertThat(oidc.email()).isNull();
        assertThat(store.listTeamMembers(team.id()))
                .extracting(TeamMemberRecord::userId)
                .containsExactly(oidc.id());
    }

    @Test
    void existingOidcMappingConsumesPendingAssignmentAddedLater() throws Exception {
        JdbcIdentityStore store = store("pending_existing_mapping");
        UserRecord user = store.findOrCreateOidcUser(
                ISSUER, "existing-sub", "existing", "existing@example.com", true, "Existing", true);
        TeamRecord team = store.createTeam("Treasury", null, null, List.of());
        store.addPendingExternalTeamMember(
                team.id(), new PendingExternalMemberSeed(ISSUER, "existing-sub", null, "developer"));

        UserRecord again = store.findOrCreateOidcUser(
                ISSUER, "existing-sub", "ignored", "ignored@example.com", false, "Ignored", false);

        assertThat(again.id()).isEqualTo(user.id());
        assertThat(store.listPendingExternalTeamMembers(team.id())).isEmpty();
        assertThat(store.listTeamMembers(team.id()))
                .extracting(TeamMemberRecord::userId, TeamMemberRecord::role)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(user.id(), "developer"));
    }

    @Test
    void legacyPrivilegedOidcPendingRuleFailsClosedBeforeProvisioningOrMembershipMutation() throws Exception {
        JdbcIdentityStore store = store("pending_privileged_legacy");
        TeamRecord team = store.createTeam("Security", null, null, List.of());
        PendingExternalTeamMemberRecord legacy = store.addPendingExternalTeamMember(
                team.id(), new PendingExternalMemberSeed(ISSUER, "legacy-sub", null, "team_admin"));

        // Old persisted privileges are visible for operator cleanup, but no unattended IdP login may grant them.
        assertThatThrownBy(() -> store.findOrCreateOidcUser(
                        ISSUER, "legacy-sub", "legacy", "legacy@example.com", true, "Legacy", false))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("Privileged pending OIDC membership");
        assertThatThrownBy(() -> store.findOrCreateOidcUser(
                        ISSUER, "legacy-sub", "legacy", "legacy@example.com", true, "Legacy", true))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("Privileged pending OIDC membership");
        assertThat(store.listUsers()).isEmpty();
        assertThat(store.listTeamMembers(team.id())).isEmpty();
        assertThat(store.listPendingExternalTeamMembers(team.id())).containsExactly(legacy);

        // The same protection applies even if this identity is already mapped to a valid local user.
        UserRecord user = store.findOrCreateOidcUser(
                ISSUER, "legacy-existing", "prior", "prior@example.com", true, "Prior", true);
        PendingExternalTeamMemberRecord later = store.addPendingExternalTeamMember(
                team.id(), new PendingExternalMemberSeed(ISSUER, "legacy-existing", null, "team_admin"));
        assertThatThrownBy(() -> store.findOrCreateOidcUser(
                        ISSUER, "legacy-existing", "prior", "prior@example.com", true, "Prior", false))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("Privileged pending OIDC membership");
        assertThat(store.findUserById(user.id())).isPresent();
        assertThat(store.listTeamMembers(team.id())).isEmpty();
        assertThat(store.listPendingExternalTeamMembers(team.id())).containsExactlyInAnyOrder(legacy, later);

        // Once the stale rule is revoked, the mapped identity can authenticate again.
        assertThat(store.removePendingExternalTeamMember(team.id(), later.id())).isTrue();
        assertThat(store.findOrCreateOidcUser(
                                ISSUER, "legacy-existing", "prior", "prior@example.com", true, "Prior", false)
                        .id())
                .isEqualTo(user.id());
    }

    @Test
    void missingPendingRuleStillFailsClosedWhenJitIsDisabled() throws Exception {
        JdbcIdentityStore store = store("pending_missing");

        assertThatThrownBy(() -> store.findOrCreateOidcUser(
                        ISSUER, "unknown", "unknown", "unknown@example.com", true, "Unknown", false))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("not provisioned");
        assertThat(store.listUsers()).isEmpty();
    }

    @Test
    void teamMemberRemovalRemainsSafeWhenA2AAndGrpcModulesAreNotInstalled() throws Exception {
        JdbcIdentityStore store = store("membership_without_optional_modules");
        UserRecord user =
                store.createUser("core-only-user", "core-only@example.com", "Core Only", "hash", false, List.of());
        TeamRecord team = store.createTeam("Core Only Team", null, user.id(), List.of());

        assertThat(store.listTeamMembers(team.id()))
                .extracting(TeamMemberRecord::userId)
                .contains(user.id());

        assertThat(store.removeTeamMember(team.id(), user.id())).isTrue();
        assertThat(store.listTeamMembers(team.id())).isEmpty();
    }

    @Test
    void concurrentRevocationWinsBeforeOidcAuthorizationCanConsumePendingRule() throws Exception {
        Fixture fixture = fixture("pending_revoke_race");
        JdbcIdentityStore store = fixture.store();
        TeamRecord team = store.createTeam("Revocation", null, null, List.of());
        PendingExternalTeamMemberRecord pending = store.addPendingExternalTeamMember(
                team.id(), new PendingExternalMemberSeed(ISSUER, "revoked-subject", null, "developer"));

        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch loginStarted = new CountDownLatch(1);
        try (Connection admin = fixture.dataSource().getConnection()) {
            admin.setAutoCommit(false);
            try (PreparedStatement lock = admin.prepareStatement(
                    "SELECT id FROM clever_pending_external_team_member WHERE id=? FOR UPDATE")) {
                lock.setString(1, pending.id());
                assertThat(lock.executeQuery().next()).isTrue();
            }

            Future<UserRecord> login = executor.submit(() -> {
                loginStarted.countDown();
                return store.findOrCreateOidcUser(
                        ISSUER, "revoked-subject", "revoked", "revoked@example.com", true, "Revoked", false);
            });
            assertThat(loginStarted.await(2, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> login.get(200, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);

            try (PreparedStatement revoke =
                    admin.prepareStatement("DELETE FROM clever_pending_external_team_member WHERE id=?")) {
                revoke.setString(1, pending.id());
                assertThat(revoke.executeUpdate()).isEqualTo(1);
            }
            admin.commit();

            assertThatThrownBy(() -> login.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(AuthenticationException.class)
                    .hasRootCauseMessage("OIDC identity is not provisioned");
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }

        assertThat(store.listPendingExternalTeamMembers(team.id())).isEmpty();
        assertThat(store.listTeamMembers(team.id())).isEmpty();
        assertThat(store.listUsers()).isEmpty();
    }

    private static JdbcIdentityStore store(String name) throws Exception {
        return fixture(name).store();
    }

    private static Fixture fixture(String name) throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:" + name + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL, List.of(new IdentityPendingMemberJdbcModule()))
                .migrate();
        JdbcIdentityStore store = new JdbcIdentityStore(ds);
        store.ensureBuiltInRoles();
        return new Fixture(ds, store);
    }

    private record Fixture(DataSource dataSource, JdbcIdentityStore store) {}

    private record DriverManagerDataSource(String url) implements DataSource {
        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, "sa", "");
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }

        @Override
        public PrintWriter getLogWriter() {
            return DriverManager.getLogWriter();
        }

        @Override
        public void setLogWriter(PrintWriter out) {
            DriverManager.setLogWriter(out);
        }

        @Override
        public void setLoginTimeout(int seconds) {
            DriverManager.setLoginTimeout(seconds);
        }

        @Override
        public int getLoginTimeout() {
            return DriverManager.getLoginTimeout();
        }

        @Override
        public java.util.logging.Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("not a wrapper");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}

package icu.funkye.clever.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.PendingExternalMemberSeed;
import icu.funkye.clever.auth.PendingExternalTeamMemberRecord;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.TeamMemberRecord;
import icu.funkye.clever.auth.TeamRecord;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.List;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class JdbcPendingExternalTeamMemberTest {
    private static final String ISSUER = "https://login.example.com/oidc";

    @Test
    void pendingSubjectAuthorizesFirstLoginWhenGlobalJitIsDisabled() throws Exception {
        JdbcIdentityStore store = store("pending_subject");
        TeamRecord team = store.createTeam("Finance", null, null, List.of());
        PendingExternalTeamMemberRecord pending = store.addPendingExternalTeamMember(team.id(),
                new PendingExternalMemberSeed(ISSUER, "employee-123", null, "developer"));

        assertThat(pending.matchType()).isEqualTo("subject");
        assertThat(store.listPendingExternalTeamMembers(team.id())).containsExactly(pending);

        UserRecord user = store.findOrCreateOidcUser(
                ISSUER, "employee-123", "alice", "alice@example.com", true, "Alice", false);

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
        PendingExternalTeamMemberRecord pending = store.addPendingExternalTeamMember(team.id(),
                new PendingExternalMemberSeed(ISSUER, null, "person@example.com", "viewer"));

        assertThatThrownBy(() -> store.findOrCreateOidcUser(
                ISSUER, "subject-a", "person", "person@example.com", false, "Person", false))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("not provisioned");
        assertThat(store.listPendingExternalTeamMembers(team.id())).containsExactly(pending);

        UserRecord user = store.findOrCreateOidcUser(
                ISSUER, "subject-a", "person", "PERSON@example.com", true, "Person", false);

        assertThat(store.listPendingExternalTeamMembers(team.id())).isEmpty();
        assertThat(store.listTeamMembers(team.id())).extracting(TeamMemberRecord::userId).containsExactly(user.id());
    }

    @Test
    void verifiedEmailRuleNeverAutoLinksAnUnrelatedLocalUser() throws Exception {
        JdbcIdentityStore store = store("pending_email_collision");
        UserRecord local = store.createUser("local-user", "shared@example.com", "Local User", "hash", false, List.of());
        TeamRecord team = store.createTeam("Operations", null, null, List.of());
        store.addPendingExternalTeamMember(team.id(),
                new PendingExternalMemberSeed(ISSUER, null, "shared@example.com", "viewer"));

        UserRecord oidc = store.findOrCreateOidcUser(
                ISSUER, "external-subject", "external-user", "shared@example.com", true, "External User", false);

        assertThat(oidc.id()).isNotEqualTo(local.id());
        assertThat(oidc.email()).isNull();
        assertThat(store.listTeamMembers(team.id())).extracting(TeamMemberRecord::userId).containsExactly(oidc.id());
    }

    @Test
    void existingOidcMappingConsumesPendingAssignmentAddedLater() throws Exception {
        JdbcIdentityStore store = store("pending_existing_mapping");
        UserRecord user = store.findOrCreateOidcUser(
                ISSUER, "existing-sub", "existing", "existing@example.com", true, "Existing", true);
        TeamRecord team = store.createTeam("Treasury", null, null, List.of());
        store.addPendingExternalTeamMember(team.id(),
                new PendingExternalMemberSeed(ISSUER, "existing-sub", null, "team_admin"));

        UserRecord again = store.findOrCreateOidcUser(
                ISSUER, "existing-sub", "ignored", "ignored@example.com", false, "Ignored", false);

        assertThat(again.id()).isEqualTo(user.id());
        assertThat(store.listPendingExternalTeamMembers(team.id())).isEmpty();
        assertThat(store.listTeamMembers(team.id()))
                .extracting(TeamMemberRecord::userId, TeamMemberRecord::role)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(user.id(), "team_admin"));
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

    private static JdbcIdentityStore store(String name) throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:" + name + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL,
                List.of(new IdentityPendingMemberJdbcModule())).migrate();
        JdbcIdentityStore store = new JdbcIdentityStore(ds);
        store.ensureBuiltInRoles();
        return store;
    }

    private record DriverManagerDataSource(String url) implements DataSource {
        @Override public Connection getConnection() throws SQLException { return DriverManager.getConnection(url, "sa", ""); }
        @Override public Connection getConnection(String username, String password) throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }
        @Override public PrintWriter getLogWriter() { return DriverManager.getLogWriter(); }
        @Override public void setLogWriter(PrintWriter out) { DriverManager.setLogWriter(out); }
        @Override public void setLoginTimeout(int seconds) { DriverManager.setLoginTimeout(seconds); }
        @Override public int getLoginTimeout() { return DriverManager.getLoginTimeout(); }
        @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { throw new SQLFeatureNotSupportedException(); }
        @Override public <T> T unwrap(Class<T> iface) throws SQLException { throw new SQLException("not a wrapper"); }
        @Override public boolean isWrapperFor(Class<?> iface) { return false; }
    }
}

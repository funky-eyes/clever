package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.LocalJwtService.TokenClaims;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.RoleCatalog;
import icu.funkye.clever.auth.SessionTokenRecord;
import icu.funkye.clever.auth.WorkloadKind;
import icu.funkye.clever.auth.WorkloadRecord;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcAuthenticationSnapshotLoaderTest {
    @Test
    void sessionAdditionsPreservePolicyOnlyWhenExistingRecordsAndAuthorityAreUnchanged() throws Exception {
        var ds = policyDatabase();
        var users = new JdbcIdentityStore(ds);
        var owner = users.createUser("owner", null, null, "hash", false, List.of());
        var sessions = new JdbcSessionTokenStore(ds);
        var loader = new JdbcAuthenticationSnapshotLoader(ds, () -> 101);
        assertThat(sessions.createForUserVersion(
                        new SessionTokenRecord("one", owner.id(), 100, 1000, 0), owner.version()))
                .isTrue();
        var original = loader.load();
        assertThat(original.sameDataExceptAddedSessions(null)).isFalse();

        assertThat(sessions.createForUserVersion(
                        new SessionTokenRecord("two", owner.id(), 100, 1000, 0), owner.version()))
                .isTrue();
        var added = loader.load();
        assertThat(original.sameData(added)).isFalse();
        assertThat(original.sameDataExceptAddedSessions(added)).isTrue();
        assertThat(added.sameDataExceptAddedSessions(original)).isFalse();

        assertThat(sessions.revoke("one", owner.id(), 101)).isTrue();
        assertThat(sessions.createForUserVersion(
                        new SessionTokenRecord("three", owner.id(), 100, 1000, 0), owner.version()))
                .isTrue();
        var replaced = loader.load();
        assertThat(added.sameDataExceptAddedSessions(replaced)).isFalse();

        // When session membership is identical, the other authority inputs still fence the old policy.
        new JdbcApiTokenStore(ds)
                .create(new ApiTokenRecord(
                        "api", owner.id(), "token", Set.of("tools.read"), Set.of(), false, 100, 1000, null));
        var apiAdded = loader.load();
        assertThat(replaced.sameDataExceptAddedSessions(apiAdded)).isFalse();
        try (var c = ds.getConnection();
                var s = c.prepareStatement("UPDATE clever_user SET enabled=FALSE WHERE id=?")) {
            s.setString(1, owner.id());
            assertThat(s.executeUpdate()).isOne();
        }
        assertThat(apiAdded.sameDataExceptAddedSessions(loader.load())).isFalse();
    }

    @Test
    void sessionComparisonAlsoFencesOidcAndWorkloadAuthority() throws Exception {
        var ds = policyDatabase();
        var owner = new JdbcIdentityStore(ds).createUser("owner", null, null, "hash", false, List.of());
        var loader = new JdbcAuthenticationSnapshotLoader(ds, () -> 101);
        var oidcLoader = new JdbcAuthenticationSnapshotLoader(ds, () -> 101, true);
        var withoutOidc = loader.load();
        var withOidc = oidcLoader.load();
        assertThat(withoutOidc.sameDataExceptAddedSessions(withOidc)).isFalse();
        assertThat(withOidc.sameDataExceptAddedSessions(withoutOidc)).isFalse();
        assertThat(withOidc.sameDataExceptAddedSessions(oidcLoader.load())).isTrue();

        try (var c = ds.getConnection();
                var s = c.prepareStatement(
                        "INSERT INTO clever_external_identity (identity_hash,issuer,subject,user_id,created_at) VALUES (?,?,?,?,?)")) {
            String issuer = "https://issuer.example";
            String subject = "external-owner";
            s.setString(1, StableKeyHash.composite(issuer, subject));
            s.setString(2, issuer);
            s.setString(3, subject);
            s.setString(4, owner.id());
            s.setLong(5, 100);
            assertThat(s.executeUpdate()).isOne();
        }
        assertThat(withOidc.sameDataExceptAddedSessions(oidcLoader.load())).isFalse();

        try (var c = ds.getConnection()) {
            var withWorkloads = withoutOidc.withWorkloads(JdbcWorkloadAuthenticationSnapshot.load(c, 101));
            assertThat(withoutOidc.sameDataExceptAddedSessions(withWorkloads)).isFalse();
            assertThat(withWorkloads.sameDataExceptAddedSessions(withoutOidc)).isFalse();
            assertThat(withWorkloads.sameDataExceptAddedSessions(
                            withoutOidc.withWorkloads(JdbcWorkloadAuthenticationSnapshot.load(c, 101))))
                    .isTrue();

            new JdbcWorkloadStore(ds)
                    .create(new WorkloadRecord(
                            "agent",
                            WorkloadKind.AGENT,
                            "Worker",
                            Set.of("tools.read"),
                            Set.of(),
                            true,
                            owner.id(),
                            100,
                            100,
                            0));
            assertThat(withWorkloads.sameDataExceptAddedSessions(
                            withoutOidc.withWorkloads(JdbcWorkloadAuthenticationSnapshot.load(c, 101))))
                    .isFalse();
        }
    }

    @Test
    void userRecordComparisonStillFencesOidcAndWorkloadAuthority() throws Exception {
        // Issue #436: the comparison that lets a subject keep its identity across OTHER subjects' user-record
        // changes must still treat any change to tokens, sessions, workload or OIDC state as a change.
        var ds = policyDatabase();
        var owner = new JdbcIdentityStore(ds).createUser("owner", null, null, "hash", false, List.of());
        var loader = new JdbcAuthenticationSnapshotLoader(ds, () -> 101);
        var oidcLoader = new JdbcAuthenticationSnapshotLoader(ds, () -> 101, true);
        var withoutOidc = loader.load();
        var withOidc = oidcLoader.load();
        assertThat(withoutOidc.sameDataExceptUsers(withOidc)).isFalse();
        assertThat(withOidc.sameDataExceptUsers(withoutOidc)).isFalse();
        assertThat(withOidc.sameDataExceptUsers(oidcLoader.load())).isTrue();

        try (var c = ds.getConnection();
                var s = c.prepareStatement(
                        "INSERT INTO clever_external_identity (identity_hash,issuer,subject,user_id,created_at) VALUES (?,?,?,?,?)")) {
            String issuer = "https://issuer.example";
            String subject = "external-owner";
            s.setString(1, StableKeyHash.composite(issuer, subject));
            s.setString(2, issuer);
            s.setString(3, subject);
            s.setString(4, owner.id());
            s.setLong(5, 100);
            assertThat(s.executeUpdate()).isOne();
        }
        assertThat(withOidc.sameDataExceptUsers(oidcLoader.load()))
                .as("a new OIDC mapping")
                .isFalse();

        try (var c = ds.getConnection()) {
            var withWorkloads = withoutOidc.withWorkloads(JdbcWorkloadAuthenticationSnapshot.load(c, 101));
            assertThat(withoutOidc.sameDataExceptUsers(withWorkloads)).isFalse();
            assertThat(withWorkloads.sameDataExceptUsers(withoutOidc)).isFalse();
            assertThat(withWorkloads.sameDataExceptUsers(
                            withoutOidc.withWorkloads(JdbcWorkloadAuthenticationSnapshot.load(c, 101))))
                    .isTrue();

            new JdbcWorkloadStore(ds)
                    .create(new WorkloadRecord(
                            "agent",
                            WorkloadKind.AGENT,
                            "Worker",
                            Set.of("tools.read"),
                            Set.of(),
                            true,
                            owner.id(),
                            100,
                            100,
                            0));
            assertThat(withWorkloads.sameDataExceptUsers(
                            withoutOidc.withWorkloads(JdbcWorkloadAuthenticationSnapshot.load(c, 101))))
                    .as("a new workload")
                    .isFalse();
        }

        // Its own purpose: a change confined to user records is not a change of anything else.
        var identities = new JdbcIdentityStore(ds);
        assertThat(loader.load().sameDataExceptUsers(loader.load()))
                .as("no change between two loads")
                .isTrue();
        var before = loader.load();
        var newcomer = identities.createUser("newcomer", null, null, "hash", false, List.of());
        assertThat(before.sameDataExceptUsers(loader.load()))
                .as("only a user record changed")
                .isTrue();
        assertThat(before.changedUsers(loader.load())).containsExactly(newcomer.id());
    }

    @Test
    void duplicateTokenScopesAreDecodedOncePerGenerationAndChangesAreReread() throws Exception {
        var db = policyDatabase();
        var user = new JdbcIdentityStore(db).createUser("share", null, null, "hash", false, List.of());
        var team = new JdbcIdentityStore(db)
                .createTeam("shared-team", "", user.id(), List.of())
                .id();
        var tokens = new JdbcApiTokenStore(db);
        for (String id : List.of("alpha", "beta"))
            tokens.create(
                    new ApiTokenRecord(id, user.id(), id, Set.of("tools.read"), Set.of(team), false, 100, 1000, null));
        var loader = new JdbcAuthenticationSnapshotLoader(db, () -> 101);
        var first = loader.load();
        var a = new TokenClaims(user.id(), "alpha", "api", Set.of("tools.read"), Set.of(team), true, false, 100, 1000);
        var b = new TokenClaims(user.id(), "beta", "api", Set.of("tools.read"), Set.of(team), true, false, 100, 1000);
        var one = first.apiToken(a, 101, false);
        var two = first.apiToken(b, 101, false);
        assertThat(one.permissions()).isSameAs(two.permissions());
        assertThat(one.teams()).isSameAs(two.teams());
        assertThatThrownBy(() -> one.teams().add("more")).isInstanceOf(UnsupportedOperationException.class);
        try (var c = db.getConnection();
                var st = c.createStatement()) {
            st.executeUpdate("UPDATE clever_api_token SET teams_json='[]' WHERE jti='beta'");
            var changed = loader.load();
            assertThat(first.sameData(changed)).isFalse();
            assertThat(first.apiToken(b, 101, false).teams()).containsExactly(team);
            assertThat(changed.apiToken(a, 101, false).teams()).containsExactly(team);
            st.executeUpdate("UPDATE clever_api_token SET permissions_json='[1]' WHERE jti='beta'");
            assertThatThrownBy(loader::load).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void repeatedAssignmentsDoNotMultiplyRolePermissionsOnTheWire() throws Exception {
        var db = policyDatabase();
        var ids = new JdbcIdentityStore(db);
        var user = ids.createUser("shared-role", null, null, "hash", false, List.of());
        try (var c = db.getConnection();
                var sql = c.createStatement()) {
            for (int i = 0; i < 20; i++) {
                sql.executeUpdate(
                        "INSERT INTO clever_user_role(id,user_id,role_name,scope_type,scope_id,granted_at) VALUES('team"
                                + i + "','" + user.id() + "','team_admin','TEAM','team" + i + "',1)");
            }
            long assignments;
            try (var count = sql.executeQuery("SELECT count(*) FROM clever_user_role")) {
                count.next();
                assignments = count.getLong(1);
            }
            sql.execute("SET QUERY_STATISTICS TRUE");
            var loader = new JdbcAuthenticationSnapshotLoader(db, () -> 101);
            var before = loader.load();
            try (var q = sql.executeQuery(
                    "SELECT MAX(max_row_count) FROM information_schema.query_statistics WHERE LOWER(sql_statement) LIKE 'select%clever_user_role %'")) {
                assertThat(q.next()).isTrue();
                assertThat(q.getLong(1))
                        .as("one assignment per row, independent of the role size")
                        .isEqualTo(assignments);
            }
            assertThat(sql.executeUpdate("DELETE FROM clever_role_permission WHERE role_name='team_admin'"))
                    .isPositive();
            assertThat(before.sameUsers(loader.load())).isFalse();
        }
    }

    private static JdbcDataSource policyDatabase() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:policy_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        new JdbcIdentityStore(ds).ensureBuiltInRoles();
        return ds;
    }

    @Test
    void bootstrapApiTokenRequiresItsTrustAnchorInTheSnapshot() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:bootstrap_anchor_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        var token = new ApiTokenRecord(
                "bootstrap-jti", "bootstrap", "bootstrap", Set.of("tools.read"), null, true, 100, 1000, null);
        new JdbcApiTokenStore(ds).create(token);
        var claims =
                new TokenClaims("bootstrap", "bootstrap-jti", "api", Set.of("tools.read"), null, true, true, 100, 1000);
        var snapshot = new JdbcAuthenticationSnapshotLoader(ds, () -> 101).load();
        assertThat(snapshot.authenticate(claims, 101, true).subject()).isEqualTo("bootstrap");
        assertThatThrownBy(() -> snapshot.authenticate(claims, 101, false)).isInstanceOf(AuthenticationException.class);
    }

    @Test
    void snapshotPrincipalMatchesJdbcAcrossTeamNarrowingAndAdministrators() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:principal_compare_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        var identities = new JdbcIdentityStore(ds);
        identities.ensureBuiltInRoles();
        var user = identities.createUser("principal-user", null, null, "hash", false, List.of());
        var admin = identities.createUser("principal-admin", null, null, "hash", true, List.of());
        try (var c = ds.getConnection();
                var s = c.createStatement()) {
            s.executeUpdate(
                    "INSERT INTO clever_team(id,name,created_at,updated_at,version) VALUES('t1','team1',1,1,1),('t2','team2',1,1,1)");
            s.executeUpdate("INSERT INTO clever_team_member(team_id,user_id,created_at) VALUES('t1','" + user.id()
                    + "',1),('t2','" + user.id() + "',1)");
        }
        identities.assignRole(user.id(), "developer", RoleCatalog.Scope.TEAM, "t1");
        identities.assignRole(user.id(), "viewer", RoleCatalog.Scope.TEAM, "t2");
        identities.assignRole(user.id(), "platform_viewer", RoleCatalog.Scope.GLOBAL, null);
        var sessions = new JdbcSessionTokenStore(ds);
        assertThat(sessions.createForUserVersion(
                        new SessionTokenRecord("u-session", user.id(), 100, 1000, 0), user.version()))
                .isTrue();
        assertThat(sessions.createForUserVersion(
                        new SessionTokenRecord("a-session", admin.id(), 100, 1000, 0), admin.version()))
                .isTrue();
        var snapshot = new JdbcAuthenticationSnapshotLoader(ds, () -> 101).load();
        var full = new TokenClaims(user.id(), "u-session", "session", Set.of(), null, false, false, 100, 1000);
        var first = snapshot.authenticate(full, 101, false);
        assertThat(snapshot.authenticate(full, 102, false))
                .as("immutable, full-scope principal within one generation")
                .isSameAs(first);
        assertThat(snapshot.authenticate(
                                new TokenClaims(
                                        user.id(),
                                        "u-session",
                                        "session",
                                        Set.of(),
                                        Set.of("t1"),
                                        true,
                                        false,
                                        100,
                                        1000),
                                102,
                                false)
                        .teams())
                .containsExactly("t1");
        assertThatThrownBy(() -> snapshot.authenticate(full, 1000, false)).isInstanceOf(AuthenticationException.class);
        var fresh = new JdbcAuthenticationSnapshotLoader(ds, () -> 101).load();
        assertThat(fresh.authenticate(full, 103, false)).isEqualTo(first).isNotSameAs(first);
        for (var item : List.of(
                new Narrowing(null, false),
                new Narrowing(null, true),
                new Narrowing(Set.of(), true),
                new Narrowing(Set.of("t1"), true),
                new Narrowing(Set.of("t2", "not-a-member"), true),
                new Narrowing(Set.of("not-a-member"), true),
                new Narrowing(Set.of("not-a-member"), false))) {
            var claims = new TokenClaims(
                    user.id(), "u-session", "session", Set.of(), item.teams(), item.requested(), false, 100, 1000);
            assertSameAuthorization(
                    identities.resolveSessionPrincipal(user.id(), item.teams(), item.requested()),
                    snapshot.authenticate(claims, 101, false));
            var adminClaims = new TokenClaims(
                    admin.id(), "a-session", "session", Set.of(), item.teams(), item.requested(), false, 100, 1000);
            assertSameAuthorization(
                    identities.resolveSessionPrincipal(admin.id(), item.teams(), item.requested()),
                    snapshot.authenticate(adminClaims, 101, false));
        }
        assertThat(identities.resolveOidcPrincipal(user.id()).credentialType())
                .isEqualTo(icu.funkye.clever.auth.CredentialType.OIDC);
    }

    private static void assertSameAuthorization(Principal expected, Principal actual) {
        assertThat(actual.subject()).isEqualTo(expected.subject());
        assertThat(actual.credentialType()).isEqualTo(expected.credentialType());
        assertThat(actual.adminBypass()).isEqualTo(expected.adminBypass());
        assertThat(actual.teams()).isEqualTo(expected.teams());
        assertThat(actual.permissions()).isEqualTo(expected.permissions());
        assertThat(actual.teamPermissions()).isEqualTo(expected.teamPermissions());
        assertThat(actual.userIdentity().id()).isEqualTo(expected.subject());
        assertThat(expected.userIdentity()).isNull();
    }

    private record Narrowing(Set<String> teams, boolean requested) {}

    @Test
    void snapshotsReflectRevocationDisableAndScopedRoleChangesWithoutMutatingOlderViews() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:auth_snap_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        var identities = new JdbcIdentityStore(ds);
        identities.ensureBuiltInRoles();
        var user = identities.createUser("snapshot-user", null, null, "hash", false, List.of());
        try (var c = ds.getConnection();
                var s = c.createStatement()) {
            s.executeUpdate(
                    "INSERT INTO clever_team(id,name,created_at,updated_at,version) VALUES('t1','team1',1,1,1),('t2','team2',1,1,1)");
            s.executeUpdate("INSERT INTO clever_team_member(team_id,user_id,created_at) VALUES('t1','" + user.id()
                    + "',1),('t2','" + user.id() + "',1)");
            s.executeUpdate(
                    "INSERT INTO clever_user_role(id,user_id,role_name,scope_type,scope_id,granted_at) VALUES('r1','"
                            + user.id() + "','developer','TEAM','t1',1),('r2','" + user.id()
                            + "','viewer','TEAM','t2',1)");
        }
        var sessions = new JdbcSessionTokenStore(ds);
        assertThat(sessions.createForUserVersion(new SessionTokenRecord("s1", user.id(), 100, 1000, 0), user.version()))
                .isTrue();
        var apiStore = new JdbcApiTokenStore(ds);
        apiStore.create(new ApiTokenRecord(
                "a1", user.id(), "token", Set.of("tools.create"), Set.of("t1"), false, 100, 1000, null));
        var session = new TokenClaims(user.id(), "s1", "session", Set.of(), null, false, false, 100, 1000);
        var api = new TokenClaims(user.id(), "a1", "api", Set.of("tools.create"), Set.of("t1"), true, false, 100, 1000);
        var loader = new JdbcAuthenticationSnapshotLoader(ds, () -> 101);
        var first = loader.load();
        var wrongSession = new TokenClaims("wrong-user", "s1", "session", Set.of(), null, false, false, 100, 1000);
        assertThatThrownBy(() -> first.authenticate(wrongSession, 101, false))
                .isInstanceOf(AuthenticationException.class)
                .hasMessage("Session claims do not match the authoritative catalog");
        assertThat(first.authenticate(session, 101, false).hasPermission("tools.create", "t1"))
                .isTrue();
        assertThat(first.authenticate(session, 101, false).hasPermission("tools.create", "t2"))
                .isFalse();
        assertThat(first.authenticate(api, 101, false).teams()).containsExactly("t1");
        assertThat(first.apiToken(api, 101, false))
                .isEqualTo(apiStore.find("a1").orElseThrow());
        assertThat(first.inferenceCaller("a1", "t1", 101, false))
                .isEqualTo(apiStore.find("a1").orElseThrow());
        assertThatThrownBy(() -> first.inferenceCaller("missing", "t1", 101, false))
                .isInstanceOf(AuthenticationException.class);
        assertThatThrownBy(() -> first.inferenceCaller("a1", "t2", 101, false))
                .isInstanceOf(AuthenticationException.class);
        assertThatThrownBy(() -> first.apiToken(session, 101, false)).isInstanceOf(AuthenticationException.class);
        var forged =
                new TokenClaims(user.id(), "a1", "api", Set.of("tools.create"), Set.of("t2"), true, false, 100, 1000);
        assertThatThrownBy(() -> first.authenticate(forged, 101, false)).isInstanceOf(AuthenticationException.class);
        try (var c = ds.getConnection();
                var s = c.createStatement()) {
            s.executeUpdate("UPDATE clever_user_role SET role_name='viewer' WHERE id='r1'");
        }
        var demoted = loader.load();
        assertThat(first.sameDataExceptAddedSessions(demoted)).isFalse();
        assertThatThrownBy(() -> demoted.authenticate(api, 101, false)).isInstanceOf(AuthenticationException.class);
        assertThat(demoted.authenticate(session, 101, false).hasPermission("tools.create", "t1"))
                .isFalse();
        assertThat(first.authenticate(api, 101, false).teams()).containsExactly("t1");
        try (var c = ds.getConnection();
                var s = c.createStatement()) {
            s.executeUpdate("UPDATE clever_user_role SET role_name='developer' WHERE id='r1'");
            s.executeUpdate("DELETE FROM clever_team_member WHERE team_id='t1' AND user_id='" + user.id() + "'");
        }
        var removed = loader.load();
        assertThatThrownBy(() -> removed.authenticate(api, 101, false)).isInstanceOf(AuthenticationException.class);
        try (var c = ds.getConnection();
                var s = c.createStatement()) {
            s.executeUpdate("UPDATE clever_user SET enabled=FALSE WHERE id='" + user.id() + "'");
        }
        var disabled = loader.load();
        assertThatThrownBy(() -> disabled.authenticate(session, 101, false))
                .isInstanceOf(AuthenticationException.class);
        try (var c = ds.getConnection();
                var s = c.createStatement()) {
            s.executeUpdate("UPDATE clever_user SET enabled=TRUE WHERE id='" + user.id() + "'");
            s.executeUpdate(
                    "INSERT INTO clever_team_member(team_id,user_id,created_at) VALUES('t1','" + user.id() + "',1)");
        }
        var restored = loader.load();
        assertThat(restored.authenticate(session, 101, false).authenticated()).isTrue();
        assertThat(restored.authenticate(api, 101, false).authenticated()).isTrue();
        assertThat(sessions.revoke("s1", user.id(), 102)).isTrue();
        assertThat(apiStore.revoke("a1", user.id(), false, 102)).isTrue();
        var revoked = loader.load();
        assertThatThrownBy(() -> revoked.authenticate(session, 103, false)).isInstanceOf(AuthenticationException.class);
        assertThatThrownBy(() -> revoked.authenticate(api, 103, false)).isInstanceOf(AuthenticationException.class);
        assertThatThrownBy(() -> revoked.apiToken(api, 103, false)).isInstanceOf(AuthenticationException.class);
        assertThatThrownBy(() -> revoked.inferenceCaller("a1", "t1", 103, false))
                .isInstanceOf(AuthenticationException.class);
        assertThatThrownBy(() -> first.authenticate(session, 1000, false)).isInstanceOf(AuthenticationException.class);
        assertThat(sessions.createForUserVersion(new SessionTokenRecord("s2", user.id(), 100, 1000, 0), user.version()))
                .isTrue();
        apiStore.create(new ApiTokenRecord(
                "a2", user.id(), "token2", Set.of("tools.create"), Set.of("t1"), false, 100, 1000, null));
        var session2 = new TokenClaims(user.id(), "s2", "session", Set.of(), null, false, false, 100, 1000);
        var api2 =
                new TokenClaims(user.id(), "a2", "api", Set.of("tools.create"), Set.of("t1"), true, false, 100, 1000);
        var beforeExpiry = new JdbcAuthenticationSnapshotLoader(ds, () -> 999).load();
        assertThat(beforeExpiry.authenticate(session2, 999, false).authenticated())
                .isTrue();
        assertThat(beforeExpiry.authenticate(api2, 999, false).authenticated()).isTrue();
        var afterExpiry = new JdbcAuthenticationSnapshotLoader(ds, () -> 1000).load();
        assertThatThrownBy(() -> afterExpiry.authenticate(session2, 999, false))
                .isInstanceOf(AuthenticationException.class);
        assertThatThrownBy(() -> afterExpiry.authenticate(api2, 999, false))
                .isInstanceOf(AuthenticationException.class);
    }
}

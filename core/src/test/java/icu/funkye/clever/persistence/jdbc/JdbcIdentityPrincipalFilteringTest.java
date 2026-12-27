package icu.funkye.clever.persistence.jdbc;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.AuthenticationStoreUnavailableException;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.RoleCatalog;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.routing.GatewayRequest;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class JdbcIdentityPrincipalFilteringTest {
    private final List<JdbcDataSource> h2Databases = new ArrayList<>();

    @AfterEach
    void shutdownH2Databases() throws Exception {
        Exception firstFailure = null;
        for (JdbcDataSource ds : h2Databases) {
            try (var connection = ds.getConnection();
                    var statement = connection.createStatement()) {
                statement.execute("SHUTDOWN");
            } catch (Exception e) {
                if (firstFailure == null) firstFailure = e;
                else firstFailure.addSuppressed(e);
            }
        }
        if (firstFailure != null) throw firstFailure;
    }

    @Test
    void scopedAndGlobalGrantsFollowEffectiveMembershipAndRevocation() throws Exception {
        var f = fixture(false);
        var user = f.store.createUser("user", null, null, "hash", false, List.of());
        var admin = f.store.createUser("admin", null, null, "hash", true, List.of());
        addTeam(f, user.id(), "team-a");
        addTeam(f, user.id(), "team-b");
        try (var connection = f.ds.getConnection();
                var member = connection.prepareStatement(
                        "INSERT INTO clever_team_member(team_id,user_id,created_at) VALUES('team-a',?,1)")) {
            member.setString(1, admin.id());
            member.executeUpdate();
        }
        f.store.assignRole(admin.id(), "developer", RoleCatalog.Scope.TEAM, "team-a");
        f.store.assignRole(user.id(), "developer", RoleCatalog.Scope.TEAM, "team-a");
        f.store.assignRole(user.id(), "viewer", RoleCatalog.Scope.TEAM, "team-b");
        f.store.assignRole(user.id(), "platform_viewer", RoleCatalog.Scope.GLOBAL, null);
        f.store.assignRole(admin.id(), "platform_viewer", RoleCatalog.Scope.GLOBAL, null);

        var all = f.store.resolveSessionPrincipal(user.id(), null, false);
        assertThat(all.teamPermissions()).containsOnlyKeys("team-a", "team-b");
        assertThat(all.hasPermission("tools.create", "team-a")).isTrue();
        assertThat(all.hasPermission("tools.create", "team-b")).isFalse();
        assertThat(all.permissions()).isNotEmpty();
        assertThat(f.store.resolveSessionPrincipal(user.id(), Set.of(), true)).isEqualTo(all);
        assertThat(f.store
                        .resolveSessionPrincipal(user.id(), Set.of("team-a"), true)
                        .teamPermissions())
                .containsOnlyKeys("team-a");
        var noTeams = f.store.resolveSessionPrincipal(user.id(), Set.of("other"), true);
        assertThat(noTeams.teamPermissions()).isEmpty();
        assertThat(noTeams.permissions()).isEqualTo(all.permissions());
        var administrator = f.store.resolveSessionPrincipal(admin.id(), null, false);
        assertThat(administrator.teams()).isNull();
        assertThat(administrator.teamPermissions()).isEmpty();
        assertThat(administrator.permissions()).containsAll(all.permissions()).contains("*");
        assertThat(f.store.resolveOidcPrincipal(user.id()).teamPermissions()).isEqualTo(all.teamPermissions());

        try (var connection = f.ds.getConnection();
                var ps = connection.prepareStatement(
                        "DELETE FROM clever_user_role WHERE user_id=? AND role_name='developer'")) {
            ps.setString(1, user.id());
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
        assertThat(f.store.resolveSessionPrincipal(user.id(), null, false).hasPermission("tools.create", "team-a"))
                .isFalse();
        assertThat(f.store.removeTeamMember("team-b", user.id())).isTrue();
        assertThat(f.store.resolveSessionPrincipal(user.id(), null, false).teamPermissions())
                .isEmpty();
        try (var connection = f.ds.getConnection();
                var ps = connection.prepareStatement("UPDATE clever_user SET enabled=FALSE WHERE id=?")) {
            ps.setString(1, user.id());
            ps.executeUpdate();
        }
        assertThatThrownBy(() -> f.store.resolveSessionPrincipal(user.id(), null, false))
                .isInstanceOf(AuthenticationException.class);
    }

    @Test
    void caseInsensitiveDatabaseComparisonCannotExpandJavaAuthorization() throws Exception {
        var f = fixture(true);
        var user = f.store.createUser("user", null, null, "hash", false, List.of());
        addTeam(f, user.id(), "team-a");
        var baseline = f.store.resolveSessionPrincipal(user.id(), Set.of("team-a"), true);
        insertRole(f, user.id(), "developer", "TEAM", "TEAM-A");
        insertRole(f, user.id(), "viewer", "global", "");
        var principal = f.store.resolveSessionPrincipal(user.id(), Set.of("team-a"), true);
        assertThat(principal.permissions()).isEqualTo(baseline.permissions());
        assertThat(principal.teamPermissions()).isEmpty();
        assertThat(f.store
                        .resolveSessionPrincipal(user.id(), Set.of("other"), true)
                        .permissions())
                .isEqualTo(baseline.permissions());
    }

    @Test
    void manyMembershipsUseBoundedFallbackAndStillFilterExactly() throws Exception {
        var f = fixture(false);
        var user = f.store.createUser("user", null, null, "hash", false, List.of());
        for (int i = 0; i < 65; i++) addTeam(f, user.id(), "team-" + i);
        f.store.assignRole(user.id(), "developer", RoleCatalog.Scope.TEAM, "team-64");
        insertRole(f, user.id(), "viewer", "TEAM", "not-a-member");
        var principal = f.store.resolveSessionPrincipal(user.id(), null, false);
        assertThat(principal.teams()).hasSize(65);
        assertThat(principal.teamPermissions()).containsOnlyKeys("team-64");
        assertThat(principal.hasPermission("tools.create", "team-64")).isTrue();
    }

    @Test
    void narrowedPrincipalReadsFreshMembershipAndGrantsInOneBoundedStatement() throws Exception {
        var f = fixture(false);
        var user = f.store.createUser("one-read", null, null, "hash", false, List.of());
        var requested = Set.of("one", "two", "three", "four");
        for (var team : requested) {
            addTeam(f, user.id(), team);
            f.store.assignRole(user.id(), "developer", RoleCatalog.Scope.TEAM, team);
        }
        addTeam(f, user.id(), "excluded");
        f.store.assignRole(user.id(), "team_admin", RoleCatalog.Scope.TEAM, "excluded");
        var full = f.store.resolveSessionPrincipal(user.id(), null, false);
        assertThat(f.store.resolveSessionPrincipal(user.id(), requested, false)).isEqualTo(full);
        assertThat(f.store.resolveSessionPrincipal(user.id(), null, true)).isEqualTo(full);
        try (var connection = f.ds.getConnection();
                var query = connection.createStatement()) {
            query.execute("SET QUERY_STATISTICS TRUE");
            var scoped = f.store.resolveSessionPrincipal(user.id(), requested, true);
            assertThat(scoped.teams()).isEqualTo(requested);
            assertThat(scoped.permissions()).isEqualTo(full.permissions());
            assertThat(scoped.teamPermissions().keySet()).isEqualTo(requested);
            assertThat(scoped.hasPermission("teams.delete", "excluded")).isFalse();
            int permissions = scoped.permissions().size();
            for (var team : requested) {
                assertThat(scoped.teamPermissions().get(team))
                        .isEqualTo(full.teamPermissions().get(team));
                permissions += scoped.teamPermissions().get(team).size();
            }
            int rowLimit = 1 + requested.size() + permissions;
            assertBoundedPrincipalReads(query, 1, rowLimit);
            var single = f.store.resolveSessionPrincipal(user.id(), Set.of("one"), true);
            assertThat(single.teamPermissions()).containsOnlyKeys("one");
            rowLimit += 2
                    + single.permissions().size()
                    + single.teamPermissions().get("one").size();
            assertBoundedPrincipalReads(query, 2, rowLimit);
        }
        assertThat(f.store.removeTeamMember("one", user.id())).isTrue();
        insertRole(f, user.id(), "developer", "TEAM", "one");
        var changed = f.store.resolveSessionPrincipal(user.id(), requested, true);
        assertThat(changed.teams()).doesNotContain("one");
        assertThat(changed.teamPermissions()).doesNotContainKey("one");
        assertThat(changed.hasPermission("tools.create", "two")).isTrue();
    }

    private static void assertBoundedPrincipalReads(Statement query, int checks, long rowLimit) throws SQLException {
        // The database belongs to this fixture. Exclude the observer query from cumulative counts.
        try (var rows = query.executeQuery(
                """
                SELECT SUM(EXECUTION_COUNT),SUM(CUMULATIVE_ROW_COUNT) FROM INFORMATION_SCHEMA.QUERY_STATISTICS
                WHERE UPPER(SQL_STATEMENT) LIKE '%CLEVER_%'
                  AND UPPER(SQL_STATEMENT) NOT LIKE '%QUERY_STATISTICS%'
                """)) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getLong(1))
                    .as("statements for narrowed principal checks")
                    .isEqualTo(checks);
            assertThat(rows.getLong(2))
                    .as("memberships and grants must not multiply")
                    .isBetween((long) checks, rowLimit);
        }
    }

    @Test
    void narrowedAdministratorReadsOnlyGlobalGrantsEvenWhenItCreatedEveryTeam() throws Exception {
        var f = fixture(false);
        var admin = f.store.createUser("creator", null, null, "hash", true, List.of());
        var teams = new LinkedHashSet<String>();
        for (int i = 0; i < 64; i++) {
            String team = "created-" + i;
            teams.add(team);
            addTeam(f, admin.id(), team);
            f.store.assignRole(admin.id(), "team_admin", RoleCatalog.Scope.TEAM, team);
        }
        var full = f.store.resolveSessionPrincipal(admin.id(), null, false);
        assertThat(full.permissions()).containsExactly("*");
        assertThat(full.teams()).isNull();
        assertThat(full.teamPermissions()).isEmpty();
        try (var connection = f.ds.getConnection();
                var query = connection.createStatement()) {
            query.execute("SET QUERY_STATISTICS TRUE");
            assertThat(f.store.resolveSessionPrincipal(admin.id(), Set.of(teams.getFirst()), true))
                    .isEqualTo(full);
            assertBoundedPrincipalReads(query, 1, 1);
            assertThat(f.store.resolveSessionPrincipal(admin.id(), teams, true)).isEqualTo(full);
            assertBoundedPrincipalReads(query, 2, 2);
        }

        // The owner itself must still be visible without a global role, and extra global grants survive.
        deleteById(f.ds, "DELETE FROM clever_user_role WHERE user_id=? AND scope_type='GLOBAL'", admin.id());
        assertThat(f.store.resolveSessionPrincipal(admin.id(), teams, true)).isEqualTo(full);
        f.store.assignRole(admin.id(), "platform_viewer", RoleCatalog.Scope.GLOBAL, null);
        var changed = f.store.resolveSessionPrincipal(admin.id(), teams, true);
        assertThat(changed.permissions()).contains("*", "tools.read");
        assertThat(changed).isEqualTo(f.store.resolveSessionPrincipal(admin.id(), null, false));
    }

    @Test
    void narrowedPrincipalRequiresAnEnabledOwnerEvenWithoutGrants() throws Exception {
        var f = fixture(false);
        var user = f.store.createUser("owner", null, null, "hash", false, List.of());
        var scope = Set.of("no-membership");
        deleteById(f.ds, "DELETE FROM clever_user_role WHERE user_id=?", user.id());
        var principal = f.store.resolveSessionPrincipal(user.id(), scope, true);
        assertThat(principal.permissions()).isEmpty();
        assertThat(principal.teamPermissions()).isEmpty();
        assertThat(principal.teams()).isEmpty();
        try (var connection = f.ds.getConnection();
                var update = connection.prepareStatement("UPDATE clever_user SET enabled=FALSE WHERE id=?")) {
            update.setString(1, user.id());
            assertThat(update.executeUpdate()).isOne();
        }
        assertThatThrownBy(() -> f.store.resolveSessionPrincipal(user.id(), scope, true))
                .isInstanceOf(AuthenticationException.class)
                .hasMessage("Authenticated user is disabled");
        for (String missing : new String[] {"absent", "", " ", null}) {
            assertThatThrownBy(() -> f.store.resolveSessionPrincipal(missing, scope, true))
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessage("Authenticated user no longer exists");
        }
    }

    @Test
    void cleanupContinuesAfterFailuresWithoutDeletingUnrelatedRecords() throws Exception {
        var f = fixture(false);
        var user = f.store.createUser("cleanup-user", null, null, "hash", false, List.of());
        var unrelated = f.store.createUser("unrelated-user", null, null, "hash", false, List.of());
        addTeam(f, user.id(), "blocked-one");
        addTeam(f, user.id(), "blocked-two");
        addTeam(f, user.id(), "removable");
        addTeam(f, unrelated.id(), "unrelated-team");
        try (var connection = f.ds.getConnection();
                var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE cleanup_blocker (team_id VARCHAR(36) REFERENCES clever_team(id))");
            statement.execute("INSERT INTO cleanup_blocker VALUES ('blocked-one'), ('blocked-two')");
        }
        assertThatThrownBy(() -> cleanupCreatedRecords(
                        f.ds, null, List.of("blocked-one", "blocked-two", "removable"), user.id(), null))
                .isInstanceOf(SQLException.class)
                .satisfies(error -> assertThat(error.getSuppressed()).hasSize(1));
        assertThat(countRecord(f.ds, "clever_team", "id", "removable")).isZero();
        assertThat(countRecord(f.ds, "clever_user", "id", user.id())).isZero();
        assertThat(countRecord(f.ds, "clever_team", "id", "blocked-one")).isEqualTo(1);
        assertThat(countRecord(f.ds, "clever_team", "id", "blocked-two")).isEqualTo(1);
        assertThat(countRecord(f.ds, "clever_team", "id", "unrelated-team")).isEqualTo(1);
        assertThat(countRecord(f.ds, "clever_user", "id", unrelated.id())).isEqualTo(1);
    }

    private static long countRecord(DataSource ds, String table, String column, String id) throws Exception {
        try (var connection = ds.getConnection();
                var ps = connection.prepareStatement("SELECT COUNT(*) FROM " + table + " WHERE " + column + "=?")) {
            ps.setString(1, id);
            try (var result = ps.executeQuery()) {
                if (!result.next()) throw new SQLException("Missing fixture count");
                return result.getLong(1);
            }
        }
    }

    @Test
    void postgres() throws Exception {
        verifyDatabase("POSTGRES", StandardDatabaseDialect.POSTGRESQL);
    }

    @Test
    void mysql() throws Exception {
        verifyDatabase("MYSQL", StandardDatabaseDialect.MYSQL);
    }

    @Test
    void delegatedTokenAndFilteringH2() throws Exception {
        var f = fixture(true);
        var h2 = (JdbcDataSource) f.ds();
        try (var broken = badCredentialsPool(h2.getURL(), h2.getUser(), "wrong-password")) {
            verifyDelegationAndFiltering(f.ds(), f.store(), broken, true);
        }
    }

    private static void verifyDatabase(String engine, StandardDatabaseDialect dialect) throws Exception {
        assumeTrue("true".equals(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")));
        String prefix = "CLEVER_TEST_" + engine + "_";
        String url = System.getenv(prefix + "URL");
        assumeTrue(url != null && !url.isBlank());
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(System.getenv(prefix + "USER"));
        config.setPassword(System.getenv(prefix + "PASSWORD"));
        config.setMaximumPoolSize(3);
        config.setMinimumIdle(0);
        try (var ds = new HikariDataSource(config);
                var broken = badCredentialsPool(
                        url, System.getenv(prefix + "USER"), System.getenv(prefix + "PASSWORD") + "-wrong")) {
            // Use the production ServiceLoader module set on the shared disposable matrix database.
            new JdbcSchemaMigrator(ds, dialect).migrate();
            var identities = new JdbcIdentityStore(ds);
            identities.ensureBuiltInRoles();
            verifyDelegationAndFiltering(ds, identities, broken, dialect == StandardDatabaseDialect.MYSQL);
        }
    }

    private static HikariDataSource badCredentialsPool(String url, String username, String password) {
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(username);
        config.setPassword(password);
        config.setMaximumPoolSize(1);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(1_000);
        config.setInitializationFailTimeout(-1);
        return new HikariDataSource(config);
    }

    private static void verifyDelegationAndFiltering(
            DataSource ds, JdbcIdentityStore identities, DataSource broken, boolean caseInsensitive) throws Exception {
        var f = new Fixture(ds, identities);
        String suffix = UUID.randomUUID().toString().substring(0, 12);
        String userId = null;
        String adminId = null;
        String tokenId = null;
        List<String> createdTeams = new ArrayList<>();
        Throwable primaryFailure = null;
        try {
            userId = identities
                    .createUser("filter-user-" + suffix, null, null, "hash", false, List.of())
                    .id();
            adminId = identities
                    .createUser("filter-admin-" + suffix, null, null, "hash", true, List.of())
                    .id();
            String teamA = "case-" + suffix;
            String teamB = "other-" + suffix;
            addTeam(f, userId, teamA);
            createdTeams.add(teamA);
            addTeam(f, userId, teamB);
            createdTeams.add(teamB);
            insertMembership(ds, adminId, teamA);
            identities.assignRole(userId, "developer", RoleCatalog.Scope.TEAM, teamA);
            identities.assignRole(userId, "viewer", RoleCatalog.Scope.TEAM, teamB);
            identities.assignRole(adminId, "developer", RoleCatalog.Scope.TEAM, teamA);
            var all = identities.resolveSessionPrincipal(userId, null, false);
            assertThat(all.teamPermissions()).containsOnlyKeys(teamA, teamB);
            // The default platform_viewer assignment is a real GLOBAL role, including after narrowing.
            assertThat(all.permissions()).contains("tools.read");
            assertThat(identities.resolveSessionPrincipal(userId, Set.of(), true))
                    .isEqualTo(all);
            var narrowed = identities.resolveSessionPrincipal(userId, Set.of(teamA), true);
            assertThat(narrowed.teamPermissions()).containsOnlyKeys(teamA);
            assertThat(narrowed.permissions()).contains("tools.read");
            assertThat(identities.resolveSessionPrincipal(userId, Set.of(teamA, teamB), true))
                    .isEqualTo(all);
            assertThat(identities.resolveSessionPrincipal(userId, Set.of(teamA, "missing-" + suffix), true))
                    .isEqualTo(narrowed);
            var noTeam = identities.resolveSessionPrincipal(userId, Set.of("missing-" + suffix), true);
            assertThat(noTeam.teamPermissions()).isEmpty();
            assertThat(noTeam.permissions()).isEqualTo(all.permissions());
            var admin = identities.resolveSessionPrincipal(adminId, null, false);
            assertThat(admin.teams()).isNull();
            assertThat(admin.teamPermissions()).isEmpty();
            assertThat(admin.permissions()).contains("*");
            assertThat(identities.resolveSessionPrincipal(adminId, Set.of(teamA), true))
                    .isEqualTo(admin);
            assertThat(identities.resolveOidcPrincipal(userId).teamPermissions())
                    .isEqualTo(all.teamPermissions());

            // Legacy rows can be returned by a case-insensitive SQL comparison; neither may grant access.
            String badTeamRole = insertRole(f, userId, "team_admin", "TEAM", teamA.toUpperCase(Locale.ROOT));
            String badGlobalRole = insertRole(f, userId, "developer", "global", "");
            if (caseInsensitive) {
                try (var c = ds.getConnection();
                        var ps = c.prepareStatement(
                                "SELECT scope_id = ?, scope_type = ? FROM clever_user_role WHERE id=?")) {
                    ps.setString(1, teamA);
                    ps.setString(2, "team");
                    ps.setString(3, badTeamRole);
                    try (var rs = ps.executeQuery()) {
                        assertThat(rs.next()).isTrue();
                        assertThat(rs.getBoolean(1)).isTrue();
                        assertThat(rs.getBoolean(2)).isTrue();
                    }
                }
            }
            var withBadRoles = identities.resolveSessionPrincipal(userId, Set.of(teamA), true);
            assertThat(withBadRoles.permissions()).isEqualTo(narrowed.permissions());
            assertThat(withBadRoles.teamPermissions()).isEqualTo(narrowed.teamPermissions());
            assertThat(identities.resolveSessionPrincipal(userId, Set.of(teamA.toUpperCase(Locale.ROOT)), true))
                    .isEqualTo(noTeam);
            deleteById(ds, "DELETE FROM clever_user_role WHERE id=?", badTeamRole);
            deleteById(ds, "DELETE FROM clever_user_role WHERE id=?", badGlobalRole);

            // Verify authorization at 64 effective teams, then cross into the 65-team fallback.
            for (int i = 0; i < 62; i++) {
                String team = "extra-" + suffix + "-" + i;
                addTeam(f, userId, team);
                createdTeams.add(team);
            }
            var atLimit = identities.resolveSessionPrincipal(userId, null, false);
            assertThat(atLimit.teams()).hasSize(64);
            // Principal.teams() need not preserve insertion order. Exercise the final SQL bind explicitly.
            var requestedTeams = new LinkedHashSet<>(createdTeams);
            assertThat(requestedTeams).hasSize(64).isEqualTo(atLimit.teams());
            String finalTeam = requestedTeams.getLast();
            assertThat(finalTeam).isEqualTo("extra-" + suffix + "-61");
            identities.assignRole(userId, "team_admin", RoleCatalog.Scope.TEAM, finalTeam);
            var withFinalRole = identities.resolveSessionPrincipal(userId, null, false);
            assertThat(withFinalRole.teamPermissions().get(finalTeam)).contains("teams.delete");
            assertThat(identities.resolveSessionPrincipal(userId, requestedTeams, true))
                    .isEqualTo(withFinalRole);
            String overflowTeam = "overflow-" + suffix;
            addTeam(f, userId, overflowTeam);
            createdTeams.add(overflowTeam);
            var overLimit = identities.resolveSessionPrincipal(userId, null, false);
            assertThat(overLimit.teams()).hasSize(65);
            assertThat(overLimit.teamPermissions()).containsOnlyKeys(teamA, teamB, finalTeam);
            assertThat(overLimit.teamPermissions().get(finalTeam)).contains("teams.delete");
            requestedTeams.add(overflowTeam);
            assertThat(requestedTeams).hasSize(65).isEqualTo(overLimit.teams());
            assertThat(identities.resolveSessionPrincipal(userId, requestedTeams, true))
                    .isEqualTo(overLimit);
            try (var c = ds.getConnection();
                    var ps = c.prepareStatement(
                            "DELETE FROM clever_user_role WHERE user_id=? AND role_name=? AND scope_id=?")) {
                ps.setString(1, userId);
                ps.setString(2, "team_admin");
                ps.setString(3, finalTeam);
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }

            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    UUID.randomUUID().toString(),
                    userId,
                    "filter-test",
                    Set.of("llm.invoke"),
                    Set.of(teamA),
                    false,
                    now,
                    now + 3600,
                    null);
            var tokens = new JdbcApiTokenStore(ds);
            tokens.create(token);
            tokenId = token.jti();
            var jwt = new LocalJwtService(Optional.of("identity-filter-cross-db-test-key-at-least-32-characters"));
            var request = new GatewayRequest(
                    "POST",
                    "/mcp",
                    null,
                    Map.of("authorization", List.of("Bearer " + jwt.issueApiToken(token))),
                    new byte[0],
                    null);
            var snapshot = new JdbcAuthenticationSnapshotLoader(ds).load();
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    tokens,
                    identities,
                    new SessionTokenService(new JdbcSessionTokenStore(ds)));
            var caller = auth.verifyApiCallerSnapshot(request, () -> snapshot);
            assertThat(caller.current()).isEqualTo(token);
            var authWithBrokenIdentityStore = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    tokens,
                    new JdbcIdentityStore(broken),
                    new SessionTokenService(new JdbcSessionTokenStore(ds)));
            assertThatThrownBy(() -> authWithBrokenIdentityStore.verifyApiCallerSnapshot(request, () -> snapshot))
                    .isInstanceOf(AuthenticationStoreUnavailableException.class);
            assertThat(caller.current()).isEqualTo(token);
            try (var c = ds.getConnection();
                    var ps = c.prepareStatement(
                            "DELETE FROM clever_user_role WHERE user_id=? AND role_name=? AND scope_type=? AND scope_id=?")) {
                ps.setString(1, userId);
                ps.setString(2, "developer");
                ps.setString(3, "TEAM");
                ps.setString(4, teamA);
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }
            assertThatThrownBy(caller::current).isInstanceOf(AuthenticationException.class);
            identities.assignRole(userId, "developer", RoleCatalog.Scope.TEAM, teamA);
            assertThat(caller.current()).isEqualTo(token);
            try (var c = ds.getConnection();
                    var ps = c.prepareStatement("DELETE FROM clever_team_member WHERE user_id=? AND team_id=?")) {
                ps.setString(1, userId);
                ps.setString(2, teamA);
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }
            assertThatThrownBy(caller::current).isInstanceOf(AuthenticationException.class);
            insertMembership(ds, userId, teamA);
            assertThat(caller.current()).isEqualTo(token);
            try (var c = ds.getConnection();
                    var ps = c.prepareStatement("UPDATE clever_user SET enabled=? WHERE id=?")) {
                ps.setBoolean(1, false);
                ps.setString(2, userId);
                assertThat(ps.executeUpdate()).isEqualTo(1);
            }
            assertThatThrownBy(caller::current).isInstanceOf(AuthenticationException.class);
        } catch (Exception | Error e) {
            primaryFailure = e;
            throw e;
        } finally {
            try {
                cleanupCreatedRecords(ds, tokenId, createdTeams, userId, adminId);
            } catch (Exception cleanupFailure) {
                if (primaryFailure != null) primaryFailure.addSuppressed(cleanupFailure);
                else throw cleanupFailure;
            }
        }
    }

    private static void cleanupCreatedRecords(
            DataSource ds, String tokenId, List<String> teamIds, String userId, String adminId) throws Exception {
        Exception failure = null;
        if (tokenId != null) failure = cleanupOne(ds, "clever_api_token", "jti", tokenId, failure);
        for (String teamId : teamIds) failure = cleanupOne(ds, "clever_team", "id", teamId, failure);
        if (userId != null) failure = cleanupOne(ds, "clever_user", "id", userId, failure);
        if (adminId != null) failure = cleanupOne(ds, "clever_user", "id", adminId, failure);
        if (failure != null) throw failure;
    }

    private static Exception cleanupOne(DataSource ds, String table, String column, String id, Exception previous) {
        try (var connection = ds.getConnection()) {
            // Identifiers are fixed by this fixture; values are limited to its own generated IDs.
            try (var delete = connection.prepareStatement("DELETE FROM " + table + " WHERE " + column + "=?")) {
                delete.setString(1, id);
                delete.executeUpdate();
            }
            try (var verify =
                    connection.prepareStatement("SELECT COUNT(*) FROM " + table + " WHERE " + column + "=?")) {
                verify.setString(1, id);
                try (var rows = verify.executeQuery()) {
                    if (!rows.next() || rows.getLong(1) != 0) {
                        throw new SQLException("Fixture record cleanup verification failed for " + table);
                    }
                }
            }
        } catch (Exception e) {
            if (previous == null) return e;
            previous.addSuppressed(e);
        }
        return previous;
    }

    private static void deleteById(DataSource ds, String sql, String id) throws Exception {
        try (var c = ds.getConnection();
                var ps = c.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.executeUpdate();
        }
    }

    private static void insertMembership(DataSource ds, String userId, String teamId) throws Exception {
        try (var c = ds.getConnection();
                var ps = c.prepareStatement(
                        "INSERT INTO clever_team_member(team_id,user_id,created_at) VALUES(?,?,1)")) {
            ps.setString(1, teamId);
            ps.setString(2, userId);
            ps.executeUpdate();
        }
    }

    private Fixture fixture(boolean caseInsensitive) throws Exception {
        var ds = new JdbcDataSource();
        h2Databases.add(ds);
        ds.setURL("jdbc:h2:mem:identity_filter_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1"
                + (caseInsensitive ? ";IGNORECASE=TRUE" : ""));
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        var store = new JdbcIdentityStore(ds);
        store.ensureBuiltInRoles();
        return new Fixture(ds, store);
    }

    private static void addTeam(Fixture f, String userId, String teamId) throws Exception {
        try (var connection = f.ds.getConnection();
                var team = connection.prepareStatement(
                        "INSERT INTO clever_team(id,name,created_at,updated_at,version) VALUES(?,?,1,1,1)");
                var member = connection.prepareStatement(
                        "INSERT INTO clever_team_member(team_id,user_id,created_at) VALUES(?,?,1)")) {
            connection.setAutoCommit(false);
            team.setString(1, teamId);
            team.setString(2, teamId);
            team.executeUpdate();
            member.setString(1, teamId);
            member.setString(2, userId);
            member.executeUpdate();
            connection.commit();
        }
    }

    private static String insertRole(Fixture f, String userId, String role, String scope, String team)
            throws Exception {
        String id = UUID.randomUUID().toString();
        try (var connection = f.ds.getConnection();
                var ps = connection.prepareStatement(
                        "INSERT INTO clever_user_role(id,user_id,role_name,scope_type,scope_id,granted_at) VALUES(?,?,?,?,?,1)")) {
            ps.setString(1, id);
            ps.setString(2, userId);
            ps.setString(3, role);
            ps.setString(4, scope);
            ps.setString(5, team);
            ps.executeUpdate();
        }
        return id;
    }

    private record Fixture(DataSource ds, JdbcIdentityStore store) {}
}

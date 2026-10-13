package icu.funkye.clever.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RouteMatch;
import icu.funkye.clever.routing.Router;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

/** Exact-team RBAC, optimistic concurrency and atomic ordinary-role replacement. */
class TeamRoleReplacementContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String JWT_SECRET = "team-role-replacement-tests-long-secret-123456";

    @Test
    void downgradeRemovesEveryOldScopedGrantAndPreservesGlobalAndOtherTeamRoles() throws Exception {
        Fixture f = fixture();
        UserRecord manager = f.user("manager", true);
        UserRecord target = f.user("developer-user", false);
        TeamRecord first = f.team("first", manager);
        TeamRecord second = f.team("second", manager);
        f.identities().addTeamMembers(first.id(), List.of(new MemberSeed(target.id(), "developer"),
                new MemberSeed(target.id(), "viewer")));
        f.identities().addTeamMembers(second.id(), List.of(new MemberSeed(target.id(), "developer")));
        TeamMemberRecord old = member(f, first.id(), target.id());
        assertThat(old.role()).isEqualTo("developer");

        String targetSession = f.session(target);
        String delegated = f.apiToken(target, Set.of("tools.create"), Set.of(first.id()));
        assertThat(f.auth().authenticate(bearer(targetSession)).hasPermission("tools.create", first.id())).isTrue();
        assertThat(f.auth().authenticate(bearer(delegated)).hasPermission("tools.create", first.id())).isTrue();
        GatewayResponse response = update(f, f.session(manager), first.id(), target.id(), "developer", "viewer");
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.headers()).containsEntry("cache-control", "no-store");
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.path("team_id").asText()).isEqualTo(first.id());
        assertThat(body.path("user_id").asText()).isEqualTo(target.id());
        assertThat(body.path("role").asText()).isEqualTo("viewer");
        assertThat(body.path("joined_at").asLong()).isEqualTo(old.joinedAt());
        assertThat(teamRoles(f, first.id(), target.id())).containsExactly("viewer");
        assertThat(teamRoles(f, second.id(), target.id())).containsExactly("developer");
        Principal after = f.auth().authenticate(bearer(targetSession));
        assertThat(after.hasPermission("tools.create", first.id())).isFalse();
        assertThat(after.hasPermission("tools.read", first.id())).isTrue();
        assertThat(after.hasPermission("tools.create", second.id())).isTrue();
        assertThat(after.hasGlobalPermission("teams.read")).isTrue();
        assertThatThrownBy(() -> f.auth().authenticate(bearer(delegated)))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("permissions have been revoked");

        // Repeating the same role is idempotent rather than reinserting a new grant.
        assertThat(update(f, f.session(manager), first.id(), target.id(), "viewer", "viewer").status()).isEqualTo(200);
        assertThat(teamRoles(f, first.id(), target.id())).containsExactly("viewer");
    }

    @Test
    void staleRoleOrPrivilegedRoleFailsWithoutChangingAssignments() throws Exception {
        Fixture f = fixture();
        UserRecord manager = f.user("manager", true);
        UserRecord user = f.user("target", false);
        TeamRecord team = f.team("primary", manager);
        f.identities().addTeamMembers(team.id(), List.of(new MemberSeed(user.id(), "developer")));

        String token = f.session(manager);
        assertThat(update(f, token, team.id(), user.id(), "viewer", "viewer").status()).isEqualTo(409);
        assertThat(update(f, token, team.id(), user.id(), "developer", "team_admin").status()).isEqualTo(400);
        assertThat(update(f, token, team.id(), user.id(), "developer", "platform_admin").status()).isEqualTo(400);
        assertThat(update(f, token, team.id(), user.id(), "developer", "viewer", true).status()).isEqualTo(400);
        assertThat(update(f, token, team.id(), UUID.randomUUID().toString(), "viewer", "developer").status())
                .isEqualTo(409);
        assertThat(teamRoles(f, team.id(), user.id())).containsExactly("developer");
        assertThat(update(f, token, team.id(), manager.id(), "team_admin", "viewer").status()).isEqualTo(400);
        assertThat(update(f, token, team.id(), manager.id(), "developer", "viewer").status()).isEqualTo(409);
        assertThat(teamRoles(f, team.id(), manager.id())).containsExactly("team_admin");
    }

    @Test
    void crossTeamManagerCannotModifyMembersDespiteCoarsePermission() throws Exception {
        Fixture f = fixture();
        UserRecord actor = f.user("team-admin", false);
        UserRecord target = f.user("target", false);
        TeamRecord allowed = f.identities().createTeam("allowed", null, actor.id(), List.of());
        TeamRecord denied = f.identities().createTeam("denied", null, null, List.of());
        f.identities().addTeamMembers(denied.id(), List.of(new MemberSeed(target.id(), "developer"),
                new MemberSeed(actor.id(), "viewer")));
        String token = f.session(actor);
        assertThat(f.auth().authenticate(bearer(token)).hasPermission("teams.manage_members")).isTrue();
        assertThat(update(f, token, denied.id(), target.id(), "developer", "viewer").status()).isEqualTo(403);
        assertThat(teamRoles(f, denied.id(), target.id())).containsExactly("developer");
        assertThat(member(f, allowed.id(), actor.id()).role()).isEqualTo("team_admin");
    }

    @Test
    void competingExpectedRoleWritesCannotBothWin() throws Exception {
        Fixture f = fixture();
        UserRecord manager = f.user("manager", true);
        UserRecord target = f.user("target", false);
        TeamRecord team = f.team("shared", manager);
        f.identities().addTeamMembers(team.id(), List.of(new MemberSeed(target.id(), "developer")));
        String token = f.session(manager);
        CountDownLatch gate = new CountDownLatch(1);
        try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
            java.util.concurrent.Callable<Integer> mutation = () -> {
                if (!gate.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("barrier timeout");
                return update(f, token, team.id(), target.id(), "developer", "viewer").status();
            };
            Future<Integer> a = workers.submit(mutation);
            Future<Integer> b = workers.submit(mutation);
            gate.countDown();
            assertThat(List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
        assertThat(teamRoles(f, team.id(), target.id())).containsExactly("viewer");
    }

    private static TeamMemberRecord member(Fixture f, String teamId, String userId) throws Exception {
        return f.identities().listTeamMembers(teamId).stream()
                .filter(record -> record.userId().equals(userId)).findFirst().orElseThrow();
    }

    private static List<String> teamRoles(Fixture f, String teamId, String userId) throws Exception {
        List<String> result = new ArrayList<>();
        try (Connection connection = f.dataSource().getConnection();
             PreparedStatement ps = connection.prepareStatement(
                     "SELECT role_name FROM clever_user_role WHERE user_id=? AND scope_type=? AND scope_id=?"
                             + " ORDER BY role_name")) {
            ps.setString(1, userId);
            ps.setString(2, RoleCatalog.Scope.TEAM.name());
            ps.setString(3, teamId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) result.add(rs.getString(1));
            }
        }
        return result;
    }

    private static GatewayResponse update(Fixture f, String bearer, String teamId, String userId,
                                          String expected, String next) throws Exception {
        return update(f, bearer, teamId, userId, expected, next, false);
    }

    private static GatewayResponse update(Fixture f, String bearer, String teamId, String userId,
                                          String expected, String next, boolean extraField) throws Exception {
        String path = "/teams/" + teamId + "/members/" + userId + "/role";
        RouteMatch route = f.router().lookup("PUT", path);
        assertThat(route).isNotNull();
        String body = JSON.createObjectNode().put("expected_role", expected).put("role", next)
                .toString();
        if (extraField) body = body.substring(0, body.length() - 1) + ",\"is_admin\":true}";
        GatewayRequest request = new GatewayRequest("PUT", path, null,
                Map.of("authorization", List.of("Bearer " + bearer),
                        "content-type", List.of("application/json")),
                body.getBytes(StandardCharsets.UTF_8), null);
        return route.handler().handle(request.withPathParams(route.pathParams()));
    }

    private static GatewayRequest bearer(String token) {
        return new GatewayRequest("GET", "/teams", null,
                Map.of("authorization", List.of("Bearer " + token)), new byte[0], null);
    }

    private static Fixture fixture() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:role_replace_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        JdbcIdentityStore store = new JdbcIdentityStore(ds);
        store.ensureBuiltInRoles();
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        SessionTokenService sessions = new SessionTokenService(new JdbcSessionTokenStore(ds));
        JdbcApiTokenStore apiTokens = new JdbcApiTokenStore(ds);
        AuthService auth = new AuthService(CleverConfig.fromSystem(), jwt, apiTokens, store, sessions);
        Router router = new Router();
        new IdentityAdminApi(auth, store).register(router);
        return new Fixture(ds, store, apiTokens, jwt, sessions, auth, router);
    }

    private record Fixture(JdbcDataSource dataSource, JdbcIdentityStore identities, JdbcApiTokenStore apiTokens,
                           LocalJwtService jwt, SessionTokenService sessions, AuthService auth, Router router) {
        UserRecord user(String name, boolean admin) throws Exception {
            return identities.createUser(name, null, null, "unused-hash", admin, List.of());
        }

        TeamRecord team(String name, UserRecord creator) throws Exception {
            return identities.createTeam(name, null, creator.id(), List.of());
        }

        String session(UserRecord user) throws Exception {
            long now = Instant.now().getEpochSecond();
            return sessions.issue(jwt, user.id(), null, user.version(), now, now + 3600).token();
        }

        String apiToken(UserRecord user, Set<String> permissions, Set<String> teams) throws Exception {
            long now = Instant.now().getEpochSecond();
            ApiTokenRecord token = new ApiTokenRecord(UUID.randomUUID().toString(), user.id(),
                    "role-downgrade-test", permissions, teams, false, now, now + 3600, null);
            apiTokens.create(token);
            return jwt.issueApiToken(token);
        }
    }
}

package icu.funkye.clever.auth;

import static org.assertj.core.api.Assertions.assertThat;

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
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

class TeamMemberMutationContractTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String JWT_SECRET = "membership-response-fence-test-secret-12345";

    @Test
    void storeOnlyReturnsAffectedUsersNotEveryExistingTeamMember() throws Exception {
        Fixture f = fixture();
        UserRecord owner = f.create("a-owner", true);
        UserRecord alice = f.create("m-alice", false);
        UserRecord bob = f.create("z-bob", false);
        TeamRecord team = f.identities().createTeam("operators", null, owner.id(), List.of());
        assertThat(f.identities().listTeamMembers(team.id()))
                .extracting(TeamMemberRecord::userId).containsExactly(owner.id());

        List<TeamMemberRecord> affected = f.identities().addTeamMembers(team.id(),
                List.of(new MemberSeed("m-alice", "viewer")));
        assertThat(affected).extracting(TeamMemberRecord::userId).containsExactly(alice.id());

        List<TeamMemberRecord> batch = f.identities().addTeamMembers(team.id(),
                List.of(new MemberSeed("m-alice", "viewer"), new MemberSeed("z-bob", "developer")));
        assertThat(batch).extracting(TeamMemberRecord::userId)
                .containsExactlyInAnyOrder(alice.id(), bob.id());
        assertThat(f.identities().listTeamMembers(team.id()))
                .extracting(TeamMemberRecord::userId)
                .containsExactlyInAnyOrder(owner.id(), alice.id(), bob.id());
    }

    @Test
    void httpSingleMemberAddRespondsWithTheTargetInsteadOfFirstExistingMember() throws Exception {
        Fixture f = fixture();
        UserRecord owner = f.create("a-owner", true);
        UserRecord added = f.create("z-member", false);
        TeamRecord team = f.identities().createTeam("production", null, owner.id(), List.of());
        String session = f.session(owner);
        Router router = new Router();
        new IdentityAdminApi(f.auth(), f.identities()).register(router);

        String path = "/teams/" + team.id() + "/members";
        RouteMatch match = router.lookup("POST", path);
        assertThat(match).isNotNull();
        GatewayRequest request = new GatewayRequest("POST", path, null,
                Map.of("authorization", List.of("Bearer " + session),
                        "content-type", List.of("application/json")),
                "{\"identifier\":\"z-member\",\"role\":\"viewer\"}".getBytes(StandardCharsets.UTF_8), null);

        GatewayResponse response = match.handler().handle(request.withPathParams(match.pathParams()));
        assertThat(response.status()).isEqualTo(201);
        assertThat(response.headers()).containsEntry("cache-control", "no-store");
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.path("user_id").asText()).isEqualTo(added.id());
        assertThat(body.path("username").asText()).isEqualTo("z-member");
        assertThat(body.path("role").asText()).isEqualTo("viewer");
        assertThat(f.identities().listTeamMembers(team.id()))
                .extracting(TeamMemberRecord::userId).containsExactlyInAnyOrder(owner.id(), added.id());
    }

    @Test
    void exactUserIdBeatsCollidingUsernameForAddAndRemove() throws Exception {
        Fixture f = fixture();
        UserRecord owner = f.create("principal-owner", true);
        UserRecord target = f.create("intended-user", false);
        UserRecord collision = f.create(target.id(), false);
        TeamRecord team = f.identities().createTeam("security", null, owner.id(), List.of());

        List<TeamMemberRecord> added = f.identities().addTeamMembers(team.id(),
                List.of(new MemberSeed(target.id(), "viewer")));
        assertThat(added).extracting(TeamMemberRecord::userId).containsExactly(target.id());
        assertThat(f.identities().listTeamMembers(team.id()))
                .extracting(TeamMemberRecord::userId)
                .containsExactlyInAnyOrder(owner.id(), target.id());
        assertThat(f.identities().listTeamMembers(team.id()))
                .extracting(TeamMemberRecord::userId).doesNotContain(collision.id());

        Router router = new Router();
        new IdentityAdminApi(f.auth(), f.identities()).register(router);
        String path = "/teams/" + team.id() + "/members/" + target.id();
        RouteMatch match = router.lookup("DELETE", path);
        assertThat(match).isNotNull();
        GatewayRequest request = new GatewayRequest("DELETE", path, null,
                Map.of("authorization", List.of("Bearer " + f.session(owner))), new byte[0], null);
        GatewayResponse response = match.handler().handle(request.withPathParams(match.pathParams()));
        assertThat(response.status()).isEqualTo(200);
        assertThat(response.headers()).containsEntry("cache-control", "no-store");
        assertThat(f.identities().listTeamMembers(team.id()))
                .extracting(TeamMemberRecord::userId).containsExactly(owner.id());
    }

    @Test
    void teamReadGrantForOneTeamNeverOpensAnotherMembership() throws Exception {
        Fixture f = fixture();
        UserRecord scopedReader = f.create("scoped-reader", false);
        TeamRecord allowed = f.identities().createTeam("allowed", null, null, List.of());
        TeamRecord restricted = f.identities().createTeam("restricted", null, null, List.of());
        f.identities().addTeamMembers(allowed.id(), List.of(new MemberSeed(scopedReader.id(), "viewer")));
        f.identities().addTeamMembers(restricted.id(), List.of(new MemberSeed(scopedReader.id(), "viewer")));

        // A user may remain a member without retaining that team's role. Remove the default global
        // platform_viewer role as well, leaving only team-A's teams.read authorization.
        try (java.sql.Connection connection = f.dataSource().getConnection();
             java.sql.PreparedStatement ps = connection.prepareStatement(
                     "DELETE FROM clever_user_role WHERE user_id=? AND (scope_type=? OR scope_id=?)")) {
            ps.setString(1, scopedReader.id());
            ps.setString(2, RoleCatalog.Scope.GLOBAL.name());
            ps.setString(3, restricted.id());
            assertThat(ps.executeUpdate()).isEqualTo(2);
        }
        Principal granted = f.identities().resolveSessionPrincipal(scopedReader.id(), null, false);
        assertThat(granted.hasPermission("teams.read", allowed.id())).isTrue();
        assertThat(granted.hasPermission("teams.read", restricted.id())).isFalse();
        assertThat(granted.teams()).contains(allowed.id(), restricted.id());

        Router router = new Router();
        new IdentityAdminApi(f.auth(), f.identities()).register(router);
        String session = f.session(scopedReader);
        GatewayResponse visible = get(router, "/teams", session);
        assertThat(visible.status()).isEqualTo(200);
        JsonNode returned = JSON.readTree(visible.body()).path("teams");
        assertThat(returned.size()).isEqualTo(1);
        assertThat(returned.get(0).path("id").asText()).isEqualTo(allowed.id());
        assertThat(get(router, "/teams/" + allowed.id(), session).status()).isEqualTo(200);
        assertThat(get(router, "/teams/" + restricted.id(), session).status()).isEqualTo(403);
        assertThat(get(router, "/teams/" + restricted.id() + "/members", session).status()).isEqualTo(403);
        assertThat(get(router, "/teams/" + restricted.id() + "/external-members", session).status())
                .isEqualTo(403);
    }

    private static GatewayResponse get(Router router, String path, String token) throws Exception {
        RouteMatch match = router.lookup("GET", path);
        assertThat(match).isNotNull();
        GatewayRequest request = new GatewayRequest("GET", path, null,
                Map.of("authorization", List.of("Bearer " + token)), new byte[0], null);
        return match.handler().handle(request.withPathParams(match.pathParams()));
    }

    @Test
    void externalOidcInvitationsHaveCorrectEnvelopeAndSafeLifecycle() throws Exception {
        Fixture f = fixture();
        UserRecord owner = f.create("external-owner", true);
        TeamRecord team = f.identities().createTeam("sso-users", null, owner.id(), List.of());
        String token = f.session(owner);
        Router router = new Router();
        new IdentityAdminApi(f.auth(), f.identities()).register(router);
        String path = "/teams/" + team.id() + "/external-members";

        assertThat(JSON.readTree(get(router, path, token).body()).path("external_members").size()).isZero();

        RouteMatch add = router.lookup("POST", path);
        assertThat(add).isNotNull();
        GatewayRequest post = new GatewayRequest("POST", path, null,
                Map.of("authorization", List.of("Bearer " + token),
                        "content-type", List.of("application/json")),
                "{\"issuer\":\"https://login.example.com/oidc\",\"subject\":\"person-123\",\"role\":\"viewer\"}"
                        .getBytes(StandardCharsets.UTF_8), null);
        GatewayResponse created = add.handler().handle(post.withPathParams(add.pathParams()));
        assertThat(created.status()).isEqualTo(201);
        assertThat(created.headers()).containsEntry("cache-control", "no-store");
        JsonNode record = JSON.readTree(created.body());
        assertThat(record.path("team_id").asText()).isEqualTo(team.id());
        assertThat(record.path("match_type").asText()).isEqualTo("subject");
        assertThat(record.path("subject").asText()).isEqualTo("person-123");
        assertThat(record.has("verified_email")).isFalse();

        JsonNode list = JSON.readTree(get(router, path, token).body());
        assertThat(list.path("total").asInt()).isEqualTo(1);
        assertThat(list.path("external_members").get(0).path("id").asText())
                .isEqualTo(record.path("id").asText());

        GatewayRequest invalid = new GatewayRequest("POST", path, null,
                Map.of("authorization", List.of("Bearer " + token)),
                ("{\"issuer\":\"https://login.example.com/oidc\",\"subject\":\"person-123\","
                        + "\"verified_email\":\"person@example.com\",\"role\":\"viewer\"}")
                        .getBytes(StandardCharsets.UTF_8), null);
        GatewayResponse rejected = add.handler().handle(invalid.withPathParams(add.pathParams()));
        assertThat(rejected.status()).isEqualTo(400);
        assertThat(rejected.headers()).containsEntry("cache-control", "no-store");

        String deletePath = path + "/" + record.path("id").asText();
        RouteMatch delete = router.lookup("DELETE", deletePath);
        assertThat(delete).isNotNull();
        GatewayRequest del = new GatewayRequest("DELETE", deletePath, null,
                Map.of("authorization", List.of("Bearer " + token)), new byte[0], null);
        assertThat(delete.handler().handle(del.withPathParams(delete.pathParams())).status()).isEqualTo(200);
        assertThat(JSON.readTree(get(router, path, token).body()).path("total").asInt()).isZero();
    }

    private static Fixture fixture() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:member_mutation_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        JdbcIdentityStore identities = new JdbcIdentityStore(ds);
        identities.ensureBuiltInRoles();
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        SessionTokenService sessions = new SessionTokenService(new JdbcSessionTokenStore(ds));
        AuthService auth = new AuthService(CleverConfig.fromSystem(), jwt,
                new JdbcApiTokenStore(ds), identities, sessions);
        return new Fixture(ds, identities, jwt, sessions, auth);
    }

    private record Fixture(JdbcDataSource dataSource, JdbcIdentityStore identities, LocalJwtService jwt,
                           SessionTokenService sessions, AuthService auth) {
        UserRecord create(String name, boolean admin) throws Exception {
            return identities.createUser(name, null, null, "unused-hash", admin, List.of());
        }

        String session(UserRecord user) throws Exception {
            long now = Instant.now().getEpochSecond();
            return sessions.issue(jwt, user.id(), null, user.version(), now, now + 3600).token();
        }
    }
}

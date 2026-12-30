package icu.funkye.clever.auth;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuthenticationSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RouteMatch;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.snapshot.ProductionSnapshotSettings.Delegation;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApiTokenAuthorityE2ETest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String JWT_SECRET = "api-token-current-authority-e2e-secret-123456";

    @Test
    void memoryRevalidatesDelegationAgainstEachPublishedGeneration() throws Exception {
        Fixture f = fixture();
        var owner = f.identities().createUser("memory-owner", null, null, "unused-hash", false, List.of());
        var team = f.identities().createTeam("memory-team", null, null, List.of());
        f.identities().addTeamMembers(team.id(), List.of(new MemberSeed(owner.id(), "developer")));
        var token = f.issue(owner, "team", Set.of("tools.create"), Set.of(team.id()), false);
        var request = bearer(token);
        var loader = new JdbcAuthenticationSnapshotLoader(f.dataSource());
        var first = loader.load();
        var replica = loader.load();
        var verified = f.auth()
                .authenticateMcpSnapshot(request, first, null, Delegation.MEMORY)
                .verified();
        assertThat(f.identities().removeTeamMember(team.id(), owner.id())).isTrue();
        assertThatThrownBy(() -> f.auth().authenticate(request)).isInstanceOf(AuthenticationException.class);
        assertThatThrownBy(() -> f.auth().authenticateMcpSnapshot(request, first, verified, Delegation.DATABASE))
                .isInstanceOf(AuthenticationException.class);
        var removed = loader.load();
        assertThatThrownBy(() -> f.auth().authenticateMcpSnapshot(request, removed, verified, Delegation.MEMORY))
                .isInstanceOf(AuthenticationException.class);
        assertThat(f.auth()
                        .authenticateMcpSnapshot(request, replica, verified, Delegation.MEMORY)
                        .principal()
                        .hasPermission("tools.create", team.id()))
                .isTrue();
        f.identities().addTeamMembers(team.id(), List.of(new MemberSeed(owner.id(), "viewer")));
        var downgraded = loader.load();
        assertThatThrownBy(() -> f.auth().authenticateMcpSnapshot(request, downgraded, verified, Delegation.MEMORY))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("permissions");
        var reader = bearer(f.issue(owner, "read", Set.of("tools.read"), Set.of(team.id()), false));
        var active = loader.load();
        var read = f.auth().authenticateMcpSnapshot(reader, active, verified, Delegation.MEMORY);
        assertThat(read.verified()).isNotSameAs(verified);
        assertThat(read.principal().hasPermission("tools.create", team.id())).isFalse();
        try (var connection = f.dataSource().getConnection();
                var statement = connection.prepareStatement("UPDATE clever_user SET enabled=FALSE WHERE id=?")) {
            statement.setString(1, owner.id());
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }
        var disabled = loader.load();
        assertThatThrownBy(() -> f.auth().authenticateMcpSnapshot(reader, disabled, read.verified(), Delegation.MEMORY))
                .isInstanceOf(AuthenticationException.class);
    }

    @Test
    void revokedMembershipAndDowngradedRoleInvalidateAlreadyIssuedTeamToken() throws Exception {
        Fixture f = fixture();
        UserRecord owner = f.identities().createUser("developer", null, null, "unused-hash", false, List.of());
        TeamRecord team = f.identities().createTeam("backend", null, null, List.of());
        f.identities().addTeamMembers(team.id(), List.of(new MemberSeed(owner.id(), "developer")));
        String token = f.issue(owner, "developer-delegation", Set.of("tools.create"), Set.of(team.id()), false);

        Principal before = f.auth().authenticate(bearer(token));
        assertThat(before.teams()).containsExactly(team.id());
        assertThat(before.hasPermission("tools.create", team.id())).isTrue();
        assertThat(before.hasGlobalPermission("tools.create")).isFalse();

        assertThat(f.identities().removeTeamMember(team.id(), owner.id())).isTrue();
        assertThatThrownBy(() -> f.auth().authenticate(bearer(token)))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("membership has been revoked");

        // Re-adding a viewer must not restore the developer permissions embedded in the old JWT.
        f.identities().addTeamMembers(team.id(), List.of(new MemberSeed(owner.id(), "viewer")));
        assertThatThrownBy(() -> f.auth().authenticate(bearer(token)))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("permissions have been revoked");

        // New permission-scoped credentials can still be used after re-provisioning.
        String viewerToken = f.issue(owner, "viewer-delegation", Set.of("tools.read"), Set.of(team.id()), false);
        assertThat(f.auth().authenticate(bearer(viewerToken)).hasPermission("tools.read", team.id()))
                .isTrue();

        try (Connection connection = f.dataSource().getConnection();
                PreparedStatement ps = connection.prepareStatement("UPDATE clever_user SET enabled=FALSE WHERE id=?")) {
            ps.setString(1, owner.id());
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
        assertThatThrownBy(() -> f.auth().authenticate(bearer(viewerToken)))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("disabled");
    }

    @Test
    void privilegedApiTokenCannotSurviveOwnerAdministratorDemotion() throws Exception {
        Fixture f = fixture();
        UserRecord admin = f.identities().createUser("administrator", null, null, "unused-hash", true, List.of());
        String token = f.issue(admin, "admin-delegation", Set.of("*"), null, true);
        assertThat(f.auth().authenticate(bearer(token)).adminBypass()).isTrue();

        // Deliberately preserve the old global role to prove the is_admin authority itself is rechecked.
        try (Connection connection = f.dataSource().getConnection();
                PreparedStatement ps =
                        connection.prepareStatement("UPDATE clever_user SET is_admin=FALSE WHERE id=?")) {
            ps.setString(1, admin.id());
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
        assertThatThrownBy(() -> f.auth().authenticate(bearer(token)))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("no longer a platform administrator");
    }

    @Test
    void sensitiveIdentityAndTokenRoutesDisableCachingForSuccessAndDenial() throws Exception {
        Fixture f = fixture();
        UserRecord admin = f.identities().createUser("root", null, null, "unused-hash", true, List.of());
        UserRecord viewer = f.identities().createUser("reader", null, null, "unused-hash", false, List.of());
        String adminSession = f.session(admin);
        String viewerSession = f.session(viewer);

        Router router = new Router();
        new IdentityAdminApi(f.auth(), f.identities()).register(router);
        new TokenApi(f.auth(), f.tokens(), f.jwt()).register(router);

        GatewayResponse anonymous = call(router, "GET", "/users", null, "");
        assertNoStore(anonymous, 401);
        assertThat(anonymous.headers()).containsKey("www-authenticate");

        assertNoStore(call(router, "GET", "/users", viewerSession, ""), 403);
        assertNoStore(call(router, "GET", "/users", adminSession, ""), 200);
        assertNoStore(call(router, "GET", "/teams/unknown", adminSession, ""), 404);
        assertNoStore(call(router, "POST", "/teams", adminSession, "{\"name\":\"non-cacheable-team\"}"), 201);

        GatewayResponse tokenCreated = call(
                router,
                "POST",
                "/tokens",
                adminSession,
                """
                {"name":"limited-api","permissions":["teams.read"],"teams":[]}
                """);
        assertNoStore(tokenCreated, 201);
        JsonNode tokenJson = JSON.readTree(tokenCreated.body());
        String apiToken = tokenJson.path("access_token").asText();
        assertThat(apiToken).isNotBlank();
        assertNoStore(call(router, "GET", "/tokens", adminSession, ""), 200);
        assertNoStore(call(router, "GET", "/tokens", apiToken, ""), 403);
        assertNoStore(call(router, "GET", "/tokens", null, ""), 401);
    }

    private static void assertNoStore(GatewayResponse response, int status) {
        assertThat(response.status()).isEqualTo(status);
        assertThat(response.headers())
                .containsEntry("cache-control", "no-store")
                .containsEntry("pragma", "no-cache");
    }

    @Test
    void tokenLifetimeSupportsMinutesAndLongDurationsWithoutOverflow() throws Exception {
        Fixture f = fixture();
        UserRecord admin = f.identities().createUser("lifetime-admin", null, null, "unused-hash", true, List.of());
        Router router = new Router();
        new TokenApi(f.auth(), f.tokens(), f.jwt()).register(router);
        String session = f.session(admin);
        long farFutureSeconds = 8_640_000_000_000L - Instant.now().getEpochSecond() - 30;
        for (String[] value : List.of(
                new String[] {"minute", "\"expires_in_seconds\":60", "60"},
                new String[] {"long", "\"expires_in_days\":4000", "345600000"},
                new String[] {
                    "far-future", "\"expires_in_seconds\":" + farFutureSeconds, Long.toString(farFutureSeconds)
                },
                new String[] {"default", "", "2592000"})) {
            String suffix = value[1].isEmpty() ? "" : "," + value[1];
            GatewayResponse response = call(
                    router,
                    "POST",
                    "/tokens",
                    session,
                    "{\"name\":\"" + value[0] + "\",\"permissions\":[\"tools.read\"],\"teams\":[]" + suffix + "}");
            assertNoStore(response, 201);
            JsonNode body = JSON.readTree(response.body());
            JsonNode token = body.path("token");
            assertThat(token.path("expires_at").asLong()
                            - token.path("created_at").asLong())
                    .isEqualTo(Long.parseLong(value[2]));
            assertThat(f.jwt().verify(body.path("access_token").asText()).expiresAt())
                    .isEqualTo(token.path("expires_at").asLong());
            assertThat(f.auth()
                            .authenticate(bearer(body.path("access_token").asText()))
                            .authenticated())
                    .isTrue();
        }
        for (String invalid : List.of(
                "\"expires_in_seconds\":59",
                "\"expires_in_seconds\":0",
                "\"expires_in_seconds\":1.5",
                "\"expires_in_seconds\":null",
                "\"expires_in_seconds\":9223372036854775808",
                "\"expires_in_seconds\":8640000000000",
                "\"expires_in_seconds\":9223372036854775807",
                "\"expires_in_days\":9223372036854775807",
                "\"expires_in_days\":1,\"expires_in_seconds\":60")) {
            GatewayResponse response = call(
                    router,
                    "POST",
                    "/tokens",
                    session,
                    "{\"name\":\"invalid\",\"permissions\":[\"tools.read\"],\"teams\":[]," + invalid + "}");
            assertNoStore(response, 400);
        }
        assertThat(f.tokens().list(admin.id(), true)).hasSize(4);
    }

    private static GatewayResponse call(Router router, String method, String path, String token, String body)
            throws Exception {
        Map<String, List<String>> headers = token == null
                ? Map.of("content-type", List.of("application/json"))
                : Map.of("content-type", List.of("application/json"), "authorization", List.of("Bearer " + token));
        RouteMatch match = router.lookup(method, path);
        assertThat(match).isNotNull();
        GatewayRequest request =
                new GatewayRequest(method, path, null, headers, body.getBytes(StandardCharsets.UTF_8), null);
        return match.handler().handle(request.withPathParams(match.pathParams()));
    }

    private static GatewayRequest bearer(String token) {
        return new GatewayRequest(
                "GET", "/teams", null, Map.of("authorization", List.of("Bearer " + token)), new byte[0], null);
    }

    private static Fixture fixture() throws Exception {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:api_token_authority_"
                + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        JdbcIdentityStore identities = new JdbcIdentityStore(ds);
        identities.ensureBuiltInRoles();
        JdbcApiTokenStore tokens = new JdbcApiTokenStore(ds);
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        SessionTokenService sessions = new SessionTokenService(new JdbcSessionTokenStore(ds));
        AuthService auth = new AuthService(CleverConfig.fromSystem(), jwt, tokens, identities, sessions);
        return new Fixture(ds, identities, tokens, jwt, sessions, auth);
    }

    private record Fixture(
            JdbcDataSource dataSource,
            JdbcIdentityStore identities,
            JdbcApiTokenStore tokens,
            LocalJwtService jwt,
            SessionTokenService sessions,
            AuthService auth) {
        String issue(UserRecord user, String name, Set<String> permissions, Set<String> teams, boolean admin)
                throws Exception {
            long now = Instant.now().getEpochSecond();
            ApiTokenRecord record = new ApiTokenRecord(
                    UUID.randomUUID().toString(), user.id(), name, permissions, teams, admin, now, now + 3600, null);
            tokens.create(record);
            return jwt.issueApiToken(record);
        }

        String session(UserRecord user) throws Exception {
            long now = Instant.now().getEpochSecond();
            return sessions.issue(jwt, user.id(), null, user.version(), now, now + 3600)
                    .token();
        }
    }
}

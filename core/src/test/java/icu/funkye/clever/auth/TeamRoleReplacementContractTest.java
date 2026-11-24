package icu.funkye.clever.auth;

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
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Exact-team RBAC, optimistic concurrency and atomic ordinary-role replacement. */
class TeamRoleReplacementContractTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String JWT_SECRET = "team-role-replacement-tests-long-secret-123456";

    @Test
    void downgradeRemovesEveryOldScopedGrantAndPreservesGlobalAndOtherTeamRoles() throws Exception {
        Fixture f = fixture();
        UserRecord manager = f.user("manager", true);
        UserRecord target = f.user("developer-user", false);
        TeamRecord first = f.team("first", manager);
        TeamRecord second = f.team("second", manager);
        f.identities()
                .addTeamMembers(
                        first.id(),
                        List.of(new MemberSeed(target.id(), "developer"), new MemberSeed(target.id(), "viewer")));
        f.identities().addTeamMembers(second.id(), List.of(new MemberSeed(target.id(), "developer")));
        TeamMemberRecord old = member(f, first.id(), target.id());
        assertThat(old.role()).isEqualTo("developer");

        String targetSession = f.session(target);
        String delegated = f.apiToken(target, Set.of("tools.create"), Set.of(first.id()));
        assertThat(f.auth().authenticate(bearer(targetSession)).hasPermission("tools.create", first.id()))
                .isTrue();
        assertThat(f.auth().authenticate(bearer(delegated)).hasPermission("tools.create", first.id()))
                .isTrue();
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
        assertThat(update(f, f.session(manager), first.id(), target.id(), "viewer", "viewer")
                        .status())
                .isEqualTo(200);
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
        assertThat(update(f, token, team.id(), user.id(), "viewer", "viewer").status())
                .isEqualTo(409);
        assertThat(update(f, token, team.id(), user.id(), "developer", "team_admin")
                        .status())
                .isEqualTo(400);
        assertThat(update(f, token, team.id(), user.id(), "developer", "platform_admin")
                        .status())
                .isEqualTo(400);
        assertThat(update(f, token, team.id(), user.id(), "developer", "viewer", true)
                        .status())
                .isEqualTo(400);
        assertThat(update(f, token, team.id(), UUID.randomUUID().toString(), "viewer", "developer")
                        .status())
                .isEqualTo(409);
        assertThat(teamRoles(f, team.id(), user.id())).containsExactly("developer");
        assertThat(update(f, token, team.id(), manager.id(), "team_admin", "viewer")
                        .status())
                .isEqualTo(400);
        assertThat(update(f, token, team.id(), manager.id(), "developer", "viewer")
                        .status())
                .isEqualTo(409);
        assertThat(teamRoles(f, team.id(), manager.id())).containsExactly("team_admin");
    }

    @Test
    void crossTeamManagerCannotModifyMembersDespiteCoarsePermission() throws Exception {
        Fixture f = fixture();
        UserRecord actor = f.user("team-admin", false);
        UserRecord target = f.user("target", false);
        TeamRecord allowed = f.identities().createTeam("allowed", null, actor.id(), List.of());
        TeamRecord denied = f.identities().createTeam("denied", null, null, List.of());
        f.identities()
                .addTeamMembers(
                        denied.id(),
                        List.of(new MemberSeed(target.id(), "developer"), new MemberSeed(actor.id(), "viewer")));
        String token = f.session(actor);
        assertThat(f.auth().authenticate(bearer(token)).hasPermission("teams.manage_members"))
                .isTrue();
        assertThat(update(f, token, denied.id(), target.id(), "developer", "viewer")
                        .status())
                .isEqualTo(403);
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
                return update(f, token, team.id(), target.id(), "developer", "viewer")
                        .status();
            };
            Future<Integer> a = workers.submit(mutation);
            Future<Integer> b = workers.submit(mutation);
            gate.countDown();
            assertThat(List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
        assertThat(teamRoles(f, team.id(), target.id())).containsExactly("viewer");
    }

    @Test
    void httpProtectsLastAdministratorAndSelfTransferPreservesMembership() throws Exception {
        Fixture f = fixture();
        UserRecord owner = f.user("owner", false);
        UserRecord successor = f.user("successor", false);
        TeamRecord team = f.team("handoff", owner);
        f.identities().addTeamMembers(team.id(), List.of(new MemberSeed(successor.id(), "developer")));

        String ownerSession = f.session(owner);
        assertThat(remove(f, ownerSession, team.id(), owner.id()).status()).isEqualTo(409);
        assertThat(teamRoles(f, team.id(), owner.id())).containsExactly("team_admin");
        assertThat(member(f, team.id(), owner.id()).role()).isEqualTo("team_admin");
        assertThat(canTransfer(f, ownerSession, team.id(), owner.id())).isTrue();

        GatewayResponse moved = transfer(f, ownerSession, team.id(), owner.id(), successor.id());
        assertThat(moved.status()).isEqualTo(200);
        assertThat(moved.headers()).containsEntry("cache-control", "no-store");
        JsonNode newAdmin = JSON.readTree(moved.body());
        assertThat(newAdmin.path("user_id").asText()).isEqualTo(successor.id());
        assertThat(newAdmin.path("role").asText()).isEqualTo("team_admin");
        assertThat(teamRoles(f, team.id(), owner.id())).containsExactly("viewer");
        assertThat(teamRoles(f, team.id(), successor.id())).containsExactly("developer", "team_admin");
        assertThat(member(f, team.id(), owner.id()).role()).isEqualTo("viewer");
        assertThat(f.auth().authenticate(bearer(ownerSession)).hasPermission("teams.manage_members", team.id()))
                .isFalse();
        assertThat(canTransfer(f, ownerSession, team.id(), successor.id())).isFalse();

        String successorSession = f.session(successor);
        assertThat(canTransfer(f, successorSession, team.id(), successor.id())).isTrue();
        assertThat(remove(f, successorSession, team.id(), owner.id()).status()).isEqualTo(200);
        assertThat(remove(f, successorSession, team.id(), successor.id()).status())
                .isEqualTo(409);
        assertThat(member(f, team.id(), successor.id()).role()).isEqualTo("team_admin");
    }

    @Test
    void adminTransferRejectsThirdPartyAndNoninteractiveDelegatedCredentials() throws Exception {
        Fixture f = fixture();
        UserRecord alice = f.user("alice", false);
        UserRecord bob = f.user("bob", false);
        UserRecord viewer = f.user("viewer", false);
        TeamRecord team = f.team("scoped", alice);
        f.identities()
                .addTeamMembers(
                        team.id(),
                        List.of(new MemberSeed(bob.id(), "team_admin"), new MemberSeed(viewer.id(), "viewer")));
        String aliceSession = f.session(alice);
        String bobSession = f.session(bob);

        // A team administrator cannot silently strip another administrator's privilege.
        assertThat(transfer(f, aliceSession, team.id(), bob.id(), viewer.id()).status())
                .isEqualTo(403);
        assertThat(transfer(f, aliceSession, team.id(), alice.id(), bob.id()).status())
                .isEqualTo(409);
        assertThat(transfer(f, aliceSession, team.id(), alice.id(), alice.id()).status())
                .isEqualTo(400);
        assertThat(transfer(
                                f,
                                aliceSession,
                                team.id(),
                                alice.id(),
                                UUID.randomUUID().toString())
                        .status())
                .isEqualTo(409);
        assertThat(transfer(f, bobSession, team.id(), alice.id(), viewer.id()).status())
                .isEqualTo(403);
        assertThat(teamRoles(f, team.id(), alice.id())).containsExactly("team_admin");
        assertThat(teamRoles(f, team.id(), bob.id())).containsExactly("team_admin");

        String apiToken = f.apiToken(alice, Set.of("teams.manage_members"), Set.of(team.id()));
        assertThat(transfer(f, apiToken, team.id(), alice.id(), viewer.id()).status())
                .isEqualTo(403);
        assertThat(remove(f, aliceSession, team.id(), bob.id()).status()).isEqualTo(200);
        assertThat(teamRoles(f, team.id(), alice.id())).containsExactly("team_admin");
    }

    @Test
    void transferRejectsDisabledSuccessorWithoutChangingAdministratorRoles() throws Exception {
        Fixture f = fixture();
        UserRecord admin = f.user("admin", true);
        UserRecord owner = f.user("owner", false);
        UserRecord disabled = f.user("disabled", false);
        TeamRecord team = f.team("operating", owner);
        f.identities().addTeamMembers(team.id(), List.of(new MemberSeed(disabled.id(), "viewer")));
        try (Connection conn = f.dataSource().getConnection();
                PreparedStatement ps = conn.prepareStatement("UPDATE clever_user SET enabled=FALSE WHERE id=?")) {
            ps.setString(1, disabled.id());
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
        assertThat(transfer(f, f.session(admin), team.id(), owner.id(), disabled.id())
                        .status())
                .isEqualTo(409);
        assertThat(teamRoles(f, team.id(), owner.id())).containsExactly("team_admin");
        assertThat(teamRoles(f, team.id(), disabled.id())).containsExactly("viewer");
    }

    @Test
    void concurrentProtectedRemovalsNeverDeleteBothTeamAdministrators() throws Exception {
        Fixture f = fixture();
        UserRecord first = f.user("first", false);
        UserRecord second = f.user("second", false);
        TeamRecord team = f.team("concurrent", first);
        f.identities().addTeamMembers(team.id(), List.of(new MemberSeed(second.id(), "team_admin")));
        CountDownLatch ready = new CountDownLatch(1);
        try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
            Future<Boolean> a = workers.submit(() -> {
                ready.await(10, TimeUnit.SECONDS);
                return f.identities().removeTeamMemberPreservingAdmin(team.id(), first.id());
            });
            Future<Boolean> b = workers.submit(() -> {
                ready.await(10, TimeUnit.SECONDS);
                return f.identities().removeTeamMemberPreservingAdmin(team.id(), second.id());
            });
            ready.countDown();
            int removed = 0;
            int blocked = 0;
            for (Future<Boolean> future : List.of(a, b)) {
                try {
                    if (future.get(15, TimeUnit.SECONDS)) removed++;
                } catch (java.util.concurrent.ExecutionException ex) {
                    assertThat(ex.getCause())
                            .isInstanceOf(IdentityConflictException.class)
                            .hasMessageContaining("last team administrator");
                    blocked++;
                }
            }
            assertThat(removed).isEqualTo(1);
            assertThat(blocked).isEqualTo(1);
        }
        assertThat(f.identities().listTeamMembers(team.id())).hasSize(1);
        assertThat(f.identities().listTeamMembers(team.id()).getFirst().role()).isEqualTo("team_admin");
    }

    private static GatewayResponse remove(Fixture f, String credential, String teamId, String userId) throws Exception {
        return dispatch(f, "DELETE", "/teams/" + teamId + "/members/" + userId, credential, "");
    }

    private static GatewayResponse transfer(
            Fixture f, String credential, String teamId, String oldAdminId, String newAdminId) throws Exception {
        String body = JSON.createObjectNode()
                .put("from_user_id", oldAdminId)
                .put("to_user_id", newAdminId)
                .toString();
        return dispatch(f, "POST", "/teams/" + teamId + "/admin-transfer", credential, body);
    }

    private static boolean canTransfer(Fixture f, String credential, String teamId, String adminId) throws Exception {
        GatewayResponse response = dispatch(f, "GET", "/teams/" + teamId + "/members", credential, "");
        assertThat(response.status()).isEqualTo(200);
        for (JsonNode member : JSON.readTree(response.body())) {
            if (adminId.equals(member.path("user_id").asText())) {
                return member.path("can_transfer_admin").asBoolean();
            }
        }
        throw new AssertionError("Expected admin not found in team membership list");
    }

    private static GatewayResponse dispatch(Fixture f, String method, String path, String credential, String body)
            throws Exception {
        RouteMatch route = f.router().lookup(method, path);
        assertThat(route).isNotNull();
        GatewayRequest request = new GatewayRequest(
                method,
                path,
                null,
                Map.of("authorization", List.of("Bearer " + credential), "content-type", List.of("application/json")),
                body.getBytes(StandardCharsets.UTF_8),
                null);
        return route.handler().handle(request.withPathParams(route.pathParams()));
    }

    @Test
    void ordinaryTeamAddEndpointsRejectAdminAndOwnerAliasesWithoutPartialWrites() throws Exception {
        Fixture f = fixture();
        UserRecord manager = f.user("owner-manager", false);
        UserRecord target = f.user("ordinary-target", false);
        TeamRecord team = f.team("privileged-member-boundary", manager);
        String path = "/teams/" + team.id() + "/members";
        String session = f.session(manager);
        String delegated = f.apiToken(manager, Set.of("teams.manage_members"), Set.of(team.id()));

        for (String credential : List.of(session, delegated)) {
            for (String role : List.of("team_admin", "owner")) {
                String body = JSON.createObjectNode()
                        .put("identifier", target.id())
                        .put("role", role)
                        .toString();
                GatewayResponse denied = dispatch(f, "POST", path, credential, body);
                assertThat(denied.status()).isEqualTo(403);
                assertThat(denied.headers()).containsEntry("cache-control", "no-store");
            }
            // A privileged element rejects the entire batch before any members are added.
            String batch = JSON.createObjectNode()
                    .set(
                            "members",
                            JSON.createArrayNode()
                                    .add(JSON.createObjectNode()
                                            .put("identifier", target.id())
                                            .put("role", "viewer"))
                                    .add(JSON.createObjectNode()
                                            .put("identifier", target.id())
                                            .put("role", "team_admin")))
                    .toString();
            assertThat(dispatch(f, "POST", path, credential, batch).status()).isEqualTo(403);
            assertThat(f.identities().listTeamMembers(team.id())).hasSize(1);
        }

        // Existing ordinary automation remains valid and does not require a browser session.
        String ordinary = JSON.createObjectNode()
                .put("identifier", target.id())
                .put("role", "developer")
                .toString();
        assertThat(dispatch(f, "POST", path, delegated, ordinary).status()).isEqualTo(201);
        assertThat(teamRoles(f, team.id(), target.id())).containsExactly("developer");
    }

    @Test
    void externalOidcInvitationsCannotIssueDeferredAdministratorGrants() throws Exception {
        Fixture f = fixture();
        UserRecord owner = f.user("oidc-owner", false);
        TeamRecord team = f.team("oidc-boundary", owner);
        String path = "/teams/" + team.id() + "/external-members";
        for (String credential :
                List.of(f.session(owner), f.apiToken(owner, Set.of("teams.manage_members"), Set.of(team.id())))) {
            for (String role : List.of("team_admin", "owner")) {
                String body = JSON.createObjectNode()
                        .put("issuer", "https://idp.example.com")
                        .put("subject", "subject-one")
                        .put("role", role)
                        .toString();
                assertThat(dispatch(f, "POST", path, credential, body).status()).isEqualTo(403);
            }
        }
        assertThat(f.identities().listPendingExternalTeamMembers(team.id())).isEmpty();
        String ordinary = JSON.createObjectNode()
                .put("issuer", "https://idp.example.com")
                .put("subject", "subject-one")
                .put("role", "viewer")
                .toString();
        assertThat(dispatch(f, "POST", path, f.session(owner), ordinary).status())
                .isEqualTo(201);
        assertThat(f.identities().listPendingExternalTeamMembers(team.id())).hasSize(1);
        // Legacy Java seed remains readable and revocable; no old privileged invitation can be redeemed.
        PendingExternalTeamMemberRecord legacy = f.identities()
                .addPendingExternalTeamMember(
                        team.id(),
                        new PendingExternalMemberSeed(
                                "https://idp.example.com", "historical-admin", null, "team_admin"));
        assertThat(dispatch(f, "DELETE", path + "/" + legacy.id(), f.session(owner), "")
                        .status())
                .isEqualTo(200);
        assertThat(f.identities().listPendingExternalTeamMembers(team.id())).hasSize(1);
    }

    @Test
    void teamCreationCannotGrantAdditionalAdministratorsInInitialMemberList() throws Exception {
        Fixture f = fixture();
        UserRecord operator = f.user("new-team-operator", true);
        UserRecord target = f.user("new-team-target", false);
        String adminToken = f.adminApiToken(operator);
        for (String credential : List.of(f.session(operator), adminToken)) {
            for (String role : List.of("team_admin", "owner")) {
                String body = JSON.createObjectNode()
                        .put("name", "unsafe-" + UUID.randomUUID())
                        .set(
                                "members",
                                JSON.createArrayNode()
                                        .add(JSON.createObjectNode()
                                                .put("identifier", target.id())
                                                .put("role", role)))
                        .toString();
                assertThat(dispatch(f, "POST", "/teams", credential, body).status())
                        .isEqualTo(403);
            }
        }
        assertThat(f.identities().listTeams()).isEmpty();
        // The creator's initial ownership on a NEW team is a separate teams.create capability.
        String ordinary = JSON.createObjectNode()
                .put("name", "safe-automation")
                .set(
                        "members",
                        JSON.createArrayNode()
                                .add(JSON.createObjectNode()
                                        .put("identifier", target.id())
                                        .put("role", "viewer")))
                .toString();
        assertThat(dispatch(f, "POST", "/teams", adminToken, ordinary).status()).isEqualTo(201);
        TeamRecord created = f.identities().listTeams().getFirst();
        assertThat(teamRoles(f, created.id(), operator.id())).containsExactly("team_admin");
        assertThat(teamRoles(f, created.id(), target.id())).containsExactly("viewer");
    }

    @Test
    void platformAdminTokensCannotProvisionElevatedRolesButInteractiveAdminCan() throws Exception {
        Fixture f = fixture();
        UserRecord operator = f.user("global-operator", true);
        UserRecord target = f.user("role-target", false);
        TeamRecord team = f.team("direct-role-boundary", operator);
        String apiToken = f.adminApiToken(operator);
        String session = f.session(operator);
        String path = "/users/" + target.id() + "/roles";
        String role = JSON.createObjectNode()
                .put("role", "team_admin")
                .put("scope", "team")
                .put("scope_id", team.id())
                .toString();
        assertThat(dispatch(f, "POST", path, apiToken, role).status()).isEqualTo(403);
        String globalAdmin = JSON.createObjectNode()
                .put("role", "platform_admin")
                .put("scope", "global")
                .toString();
        assertThat(dispatch(f, "POST", path, apiToken, globalAdmin).status()).isEqualTo(403);
        assertThat(teamRoles(f, team.id(), target.id())).isEmpty();
        assertThat(dispatch(f, "POST", path, session, role).status()).isEqualTo(200);
        assertThat(teamRoles(f, team.id(), target.id())).containsExactly("team_admin");

        String newAdmin = JSON.createObjectNode()
                .put("username", "forbidden-admin-token")
                .put("password", "S0me-Long-Secret-For-Tests!")
                .put("is_admin", true)
                .toString();
        assertThat(dispatch(f, "POST", "/users", apiToken, newAdmin).status()).isEqualTo(403);
        String assignedAdmin = JSON.createObjectNode()
                .put("username", "forbidden-admin-assignment")
                .put("password", "S0me-Long-Secret-For-Tests!")
                .set(
                        "role_assignments",
                        JSON.createArrayNode()
                                .add(JSON.createObjectNode()
                                        .put("role", "team_admin")
                                        .put("scope", "team")
                                        .put("scope_id", team.id())))
                .toString();
        assertThat(dispatch(f, "POST", "/users", apiToken, assignedAdmin).status())
                .isEqualTo(403);
        String globalAssignment = JSON.createObjectNode()
                .put("username", "forbidden-global-assignment")
                .put("password", "S0me-Long-Secret-For-Tests!")
                .set(
                        "role_assignments",
                        JSON.createArrayNode()
                                .add(JSON.createObjectNode()
                                        .put("role", "platform_admin")
                                        .put("scope", "global")))
                .toString();
        assertThat(dispatch(f, "POST", "/users", apiToken, globalAssignment).status())
                .isEqualTo(403);
        assertThat(f.identities().findUserByLogin("forbidden-admin-token")).isEmpty();
        assertThat(f.identities().findUserByLogin("forbidden-admin-assignment")).isEmpty();
        assertThat(f.identities().findUserByLogin("forbidden-global-assignment"))
                .isEmpty();
    }

    @Test
    void disabledBackupCannotSatisfyTheLastEnabledTeamAdministratorRemovalFence() throws Exception {
        Fixture f = fixture();
        UserRecord active = f.user("last-active-admin", false);
        UserRecord disabledBackup = f.user("disabled-backup-admin", false);
        TeamRecord team = f.team("disabled-backup-scope", active);
        f.identities().addTeamMembers(team.id(), List.of(new MemberSeed(disabledBackup.id(), "team_admin")));
        setUserEnabled(f, disabledBackup.id(), false);

        GatewayResponse denied = remove(f, f.session(active), team.id(), active.id());
        assertThat(denied.status()).isEqualTo(409);
        assertThat(denied.headers()).containsEntry("cache-control", "no-store");
        assertThat(teamRoles(f, team.id(), active.id())).containsExactly("team_admin");
        assertThat(teamRoles(f, team.id(), disabledBackup.id())).containsExactly("team_admin");

        // Cleanup of the disabled backup remains permitted while an enabled administrator survives.
        assertThat(remove(f, f.session(active), team.id(), disabledBackup.id()).status())
                .isEqualTo(200);
        assertThat(teamRoles(f, team.id(), disabledBackup.id())).isEmpty();
        assertThat(remove(f, f.session(active), team.id(), active.id()).status())
                .isEqualTo(409);
    }

    @Test
    void protectedRemovalSucceedsWhenAnotherEnabledAdministratorSurvives() throws Exception {
        Fixture f = fixture();
        UserRecord departing = f.user("departing-active-admin", false);
        UserRecord successor = f.user("surviving-active-admin", false);
        UserRecord disabled = f.user("extra-disabled-admin", false);
        TeamRecord team = f.team("enabled-standby-scope", departing);
        f.identities()
                .addTeamMembers(
                        team.id(),
                        List.of(
                                new MemberSeed(successor.id(), "team_admin"),
                                new MemberSeed(disabled.id(), "team_admin")));
        setUserEnabled(f, disabled.id(), false);

        assertThat(remove(f, f.session(departing), team.id(), departing.id()).status())
                .isEqualTo(200);
        assertThat(teamRoles(f, team.id(), departing.id())).isEmpty();
        assertThat(teamRoles(f, team.id(), successor.id())).containsExactly("team_admin");
        assertThat(teamRoles(f, team.id(), disabled.id())).containsExactly("team_admin");
        assertThat(remove(f, f.session(successor), team.id(), successor.id()).status())
                .isEqualTo(409);
    }

    @Test
    void interactivePlatformAdminCanRecoverDisabledOnlyAdministratorThroughTransfer() throws Exception {
        Fixture f = fixture();
        UserRecord platform = f.user("interactive-platform-operator", true);
        UserRecord disabledOwner = f.user("disabled-team-owner", false);
        UserRecord candidate = f.user("enabled-team-successor", false);
        TeamRecord team = f.team("disabled-owner-recovery", disabledOwner);
        f.identities().addTeamMembers(team.id(), List.of(new MemberSeed(candidate.id(), "viewer")));
        setUserEnabled(f, disabledOwner.id(), false);

        // The last persisted admin grant cannot be deleted, even though the account is disabled.
        assertThat(remove(f, f.session(platform), team.id(), disabledOwner.id()).status())
                .isEqualTo(409);
        GatewayResponse recovery = transfer(f, f.session(platform), team.id(), disabledOwner.id(), candidate.id());
        assertThat(recovery.status()).isEqualTo(200);
        assertThat(teamRoles(f, team.id(), disabledOwner.id())).containsExactly("viewer");
        assertThat(teamRoles(f, team.id(), candidate.id())).containsExactly("team_admin", "viewer");
        assertThat(f.auth().authenticate(bearer(f.session(candidate))).hasPermission("teams.manage_members", team.id()))
                .isTrue();
    }

    private static void setUserEnabled(Fixture f, String userId, boolean enabled) throws Exception {
        try (Connection conn = f.dataSource().getConnection();
                PreparedStatement ps = conn.prepareStatement("UPDATE clever_user SET enabled=? WHERE id=?")) {
            ps.setBoolean(1, enabled);
            ps.setString(2, userId);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
    }

    private static TeamMemberRecord member(Fixture f, String teamId, String userId) throws Exception {
        return f.identities().listTeamMembers(teamId).stream()
                .filter(record -> record.userId().equals(userId))
                .findFirst()
                .orElseThrow();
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

    private static GatewayResponse update(
            Fixture f, String bearer, String teamId, String userId, String expected, String next) throws Exception {
        return update(f, bearer, teamId, userId, expected, next, false);
    }

    private static GatewayResponse update(
            Fixture f, String bearer, String teamId, String userId, String expected, String next, boolean extraField)
            throws Exception {
        String path = "/teams/" + teamId + "/members/" + userId + "/role";
        RouteMatch route = f.router().lookup("PUT", path);
        assertThat(route).isNotNull();
        String body = JSON.createObjectNode()
                .put("expected_role", expected)
                .put("role", next)
                .toString();
        if (extraField) body = body.substring(0, body.length() - 1) + ",\"is_admin\":true}";
        GatewayRequest request = new GatewayRequest(
                "PUT",
                path,
                null,
                Map.of("authorization", List.of("Bearer " + bearer), "content-type", List.of("application/json")),
                body.getBytes(StandardCharsets.UTF_8),
                null);
        return route.handler().handle(request.withPathParams(route.pathParams()));
    }

    private static GatewayRequest bearer(String token) {
        return new GatewayRequest(
                "GET", "/teams", null, Map.of("authorization", List.of("Bearer " + token)), new byte[0], null);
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

    private record Fixture(
            JdbcDataSource dataSource,
            JdbcIdentityStore identities,
            JdbcApiTokenStore apiTokens,
            LocalJwtService jwt,
            SessionTokenService sessions,
            AuthService auth,
            Router router) {
        UserRecord user(String name, boolean admin) throws Exception {
            return identities.createUser(name, null, null, "unused-hash", admin, List.of());
        }

        TeamRecord team(String name, UserRecord creator) throws Exception {
            return identities.createTeam(name, null, creator.id(), List.of());
        }

        String session(UserRecord user) throws Exception {
            long now = Instant.now().getEpochSecond();
            return sessions.issue(jwt, user.id(), null, user.version(), now, now + 3600)
                    .token();
        }

        String apiToken(UserRecord user, Set<String> permissions, Set<String> teams) throws Exception {
            long now = Instant.now().getEpochSecond();
            ApiTokenRecord token = new ApiTokenRecord(
                    UUID.randomUUID().toString(),
                    user.id(),
                    "role-downgrade-test-" + UUID.randomUUID(),
                    permissions,
                    teams,
                    false,
                    now,
                    now + 3600,
                    null);
            apiTokens.create(token);
            return jwt.issueApiToken(token);
        }

        String adminApiToken(UserRecord administrator) throws Exception {
            long now = Instant.now().getEpochSecond();
            ApiTokenRecord token = new ApiTokenRecord(
                    UUID.randomUUID().toString(),
                    administrator.id(),
                    "admin-privilege-boundary-" + UUID.randomUUID(),
                    Set.of("*"),
                    null,
                    true,
                    now,
                    now + 3600,
                    null);
            apiTokens.create(token);
            return jwt.issueApiToken(token);
        }
    }
}

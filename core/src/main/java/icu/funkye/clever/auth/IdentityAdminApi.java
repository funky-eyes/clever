package icu.funkye.clever.auth;

import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.ManagementAuditSupport;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Minimal JDBC user/team/RBAC management surface needed to operate interactive sessions without Redis. */
public final class IdentityAdminApi {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private final AuthService auth;
    private final IdentityStore identities;
    private final AuditTrailService audit;
    private final PasswordPolicy passwordPolicy;

    public IdentityAdminApi(AuthService auth, IdentityStore identities) {
        this(auth, identities, null, PasswordPolicy.defaults());
    }

    public IdentityAdminApi(AuthService auth, IdentityStore identities, AuditTrailService audit) {
        this(auth, identities, audit, PasswordPolicy.defaults());
    }

    public IdentityAdminApi(
            AuthService auth, IdentityStore identities, AuditTrailService audit, PasswordPolicy passwordPolicy) {
        this.auth = auth;
        this.identities = identities;
        this.audit = audit;
        this.passwordPolicy = java.util.Objects.requireNonNull(passwordPolicy, "passwordPolicy");
    }

    public void register(Router router) {
        router.get("/users", secure("users.read", this::listUsers));
        router.post("/users", secure("users.create", AuditAction.CREATE, "user", this::createUser));
        router.post("/users/{id}/roles", secure("users.update", AuditAction.UPDATE, "user", this::assignRole));

        router.get("/teams", secure("teams.read", this::listTeams));
        router.post("/teams", secure("teams.create", AuditAction.CREATE, "team", this::createTeam));
        router.get("/teams/{id}", secure("teams.read", this::getTeam));
        router.get("/teams/{id}/members", secure("teams.read", this::listMembers));
        router.post(
                "/teams/{id}/members", secure("teams.manage_members", AuditAction.UPDATE, "team", this::addMembers));
        router.delete(
                "/teams/{id}/members/{user}",
                secure("teams.manage_members", AuditAction.UPDATE, "team", this::removeMember));
        router.put(
                "/teams/{id}/members/{user}/role",
                secure("teams.manage_members", AuditAction.UPDATE, "team", this::replaceMemberRole));
        router.post(
                "/teams/{id}/admin-transfer",
                secure("teams.manage_members", AuditAction.UPDATE, "team", this::transferAdministrator));
        router.get("/teams/{id}/external-members", secure("teams.read", this::listExternalMembers));
        router.post(
                "/teams/{id}/external-members",
                secure("teams.manage_members", AuditAction.UPDATE, "team", this::addExternalMember));
        router.delete(
                "/teams/{id}/external-members/{pending}",
                secure("teams.manage_members", AuditAction.UPDATE, "team", this::removeExternalMember));
    }

    private GatewayHandler secure(String permission, GatewayHandler delegate) {
        return secure(permission, null, null, delegate);
    }

    private GatewayHandler secure(
            String permission, AuditAction auditAction, String resourceType, GatewayHandler delegate) {
        return request -> {
            Principal principal;
            try {
                principal = auth.authenticate(request);
            } catch (AuthenticationException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/IdentityAdminApi.java:87", e);
                return unauthorized(e.getMessage()).withNoStore();
            }
            if (!principal.authenticated())
                return unauthorized("Authentication required").withNoStore();
            GatewayRequest authenticated = request.withPrincipal(principal);
            if (!principal.hasPermission(permission)) {
                GatewayResponse denied = error(403, "Missing permission: " + permission);
                ManagementAuditSupport.record(audit, authenticated, auditAction, resourceType, permission, denied);
                return denied.withNoStore();
            }
            GatewayResponse response;
            try {
                response = delegate.handle(authenticated);
            } catch (IllegalArgumentException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/IdentityAdminApi.java:103", e);
                response = error(400, e.getMessage());
            } catch (IdentityConflictException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/IdentityAdminApi.java:107", e);
                response = error(409, e.getMessage());
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/IdentityAdminApi.java:111", e);
                response = error(500, "Identity operation failed");
            }
            ManagementAuditSupport.record(audit, authenticated, auditAction, resourceType, permission, response);
            return response.withNoStore();
        };
    }

    private GatewayResponse listUsers(GatewayRequest request) throws Exception {
        // No built-in non-admin role in v1.0.7 has users.*; wildcard platform admin is the intended caller.
        if (!request.principal().adminBypass()) return error(403, "Platform administrator required");
        ArrayNode users = JSON.createArrayNode();
        for (UserRecord user : identities.listUsers()) users.add(userJson(user));
        ObjectNode body = JSON.createObjectNode();
        body.set("users", users);
        body.put("total", users.size());
        return GatewayResponse.json(200, body.toString());
    }

    private GatewayResponse createUser(GatewayRequest request) throws Exception {
        if (!request.principal().adminBypass()) return error(403, "Platform administrator required");
        ObjectNode body = objectBody(request);
        String username = requiredText(body, "username");
        String email = nullableText(body, "email");
        String displayName = nullableText(body, "display_name");
        JsonNode passwordNode = body.get("password");
        if (passwordNode == null || !passwordNode.isTextual())
            throw new IllegalArgumentException("password is required");
        List<RoleAssignmentSeed> assignments = roleAssignments(body.get("role_assignments"));
        boolean createAdmin = booleanValue(body, "is_admin", false);
        if ((createAdmin || assignments.stream().anyMatch(seed -> privilegedRole(seed.role())))
                && !request.principal().managementSession()) {
            return error(403, "Administrator provisioning requires an interactive management session");
        }
        char[] password = passwordNode.asText().toCharArray();
        UserRecord user;
        try {
            passwordPolicy.validate(password);
            user = identities.createUser(
                    username, email, displayName, PasswordHasher.hash(password), createAdmin, assignments);
        } finally {
            Arrays.fill(password, '\0');
        }
        return GatewayResponse.json(201, userJson(user).toString());
    }

    private GatewayResponse assignRole(GatewayRequest request) throws Exception {
        if (!request.principal().adminBypass()) return error(403, "Platform administrator required");
        UserRecord user = identities.findUserById(request.pathParam("id")).orElse(null);
        if (user == null) return error(404, "User not found");
        RoleAssignmentSeed seed = roleAssignment(objectBody(request));
        if (privilegedRole(seed.role()) && !request.principal().managementSession()) {
            return error(403, "Administrator grants require an interactive platform administrator");
        }
        applyRoleAssignment(user.id(), seed);
        return GatewayResponse.json(200, userJson(user).toString());
    }

    private void applyRoleAssignment(String userId, RoleAssignmentSeed seed) throws Exception {
        if (seed.scope() == RoleCatalog.Scope.TEAM) {
            identities.addTeamMembers(seed.scopeId(), List.of(new MemberSeed(userId, seed.role())));
        } else {
            identities.assignRole(userId, seed.role(), seed.scope(), seed.scopeId());
        }
    }

    private static List<RoleAssignmentSeed> roleAssignments(JsonNode node) {
        if (node == null || node.isNull()) return List.of();
        if (!node.isArray()) throw new IllegalArgumentException("role_assignments must be an array");
        List<RoleAssignmentSeed> result = new ArrayList<>();
        for (JsonNode assignment : node) result.add(roleAssignment(assignment));
        return List.copyOf(result);
    }

    private static RoleAssignmentSeed roleAssignment(JsonNode assignment) {
        if (assignment == null || !assignment.isObject())
            throw new IllegalArgumentException("role assignment must be an object");
        String role = requiredText(assignment, "role");
        String scopeText = requiredText(assignment, "scope").toUpperCase(java.util.Locale.ROOT);
        RoleCatalog.Scope scope;
        try {
            scope = RoleCatalog.Scope.valueOf(scopeText);
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/IdentityAdminApi.java:195", e);
            throw new IllegalArgumentException("scope must be global or team");
        }
        return new RoleAssignmentSeed(role, scope, nullableText(assignment, "scope_id"));
    }

    private GatewayResponse listTeams(GatewayRequest request) throws Exception {
        Principal principal = request.principal();
        String search = teamSearchQuery(request);
        ArrayNode teams = JSON.createArrayNode();
        for (TeamRecord team : identities.listTeams()) {
            // Apply the caller's exact-team authorization before search, including
            // before asking the store for membership counts or other team details.
            if (!hasTeamPermission(principal, "teams.read", team.id())) continue;
            if (!matchesTeamSearch(team, search)) continue;
            ObjectNode visible =
                    teamJson(team, identities.listTeamMembers(team.id()).size());
            visible.put("can_manage_members", hasTeamPermission(principal, "teams.manage_members", team.id()));
            teams.add(visible);
        }
        ObjectNode body = JSON.createObjectNode();
        body.set("teams", teams);
        body.put("total", teams.size());
        return GatewayResponse.json(200, body.toString());
    }

    private static String teamSearchQuery(GatewayRequest request) {
        List<String> terms = request.queryParams().get("search_query");
        if (terms == null) return "";
        if (terms.size() != 1) throw new IllegalArgumentException("search_query must be specified only once");
        String term = terms.getFirst().trim();
        if (term.codePointCount(0, term.length()) > 500 || term.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(
                    "search_query must be at most 500 characters without control characters");
        }
        return term.toLowerCase(Locale.ROOT);
    }

    private static boolean matchesTeamSearch(TeamRecord team, String term) {
        if (term.isEmpty()) return true;
        return team.name().toLowerCase(Locale.ROOT).contains(term)
                || (team.description() != null
                        && team.description().toLowerCase(Locale.ROOT).contains(term));
    }

    private GatewayResponse createTeam(GatewayRequest request) throws Exception {
        ObjectNode body = objectBody(request);
        List<MemberSeed> members = memberSeeds(body.get("members"));
        if (members.stream().anyMatch(seed -> !ordinaryTeamRole(seed.role()))) {
            return error(403, "Additional team administrators require interactive platform provisioning");
        }
        TeamRecord team = identities.createTeam(
                requiredText(body, "name"),
                nullableText(body, "description"),
                request.principal().subject(),
                members);
        ObjectNode response =
                teamJson(team, identities.listTeamMembers(team.id()).size());
        ArrayNode added = response.putArray("members_added");
        for (TeamMemberRecord member : identities.listTeamMembers(team.id())) added.add(memberJson(member));
        response.putArray("invitations_sent");
        return GatewayResponse.json(201, response.toString());
    }

    private GatewayResponse getTeam(GatewayRequest request) throws Exception {
        TeamRecord team = identities.findTeam(request.pathParam("id")).orElse(null);
        if (team == null) return error(404, "Team not found");
        if (!hasTeamPermission(request.principal(), "teams.read", team.id())) {
            return error(403, "Team access denied");
        }
        ObjectNode visible =
                teamJson(team, identities.listTeamMembers(team.id()).size());
        visible.put("can_manage_members", hasTeamPermission(request.principal(), "teams.manage_members", team.id()));
        return GatewayResponse.json(200, visible.toString());
    }

    private GatewayResponse listMembers(GatewayRequest request) throws Exception {
        String teamId = request.pathParam("id");
        if (identities.findTeam(teamId).isEmpty()) return error(404, "Team not found");
        if (!hasTeamPermission(request.principal(), "teams.read", teamId)) {
            return error(403, "Team access denied");
        }
        ArrayNode members = JSON.createArrayNode();
        for (TeamMemberRecord member : identities.listTeamMembers(teamId)) {
            ObjectNode visible = memberJson(member);
            boolean canTransfer = "team_admin".equals(member.role())
                    && request.principal().managementSession()
                    && hasTeamPermission(request.principal(), "teams.manage_members", teamId)
                    && (request.principal().adminBypass()
                            || member.userId().equals(request.principal().subject()));
            visible.put("can_transfer_admin", canTransfer);
            members.add(visible);
        }
        return GatewayResponse.json(200, members.toString());
    }

    private GatewayResponse addMembers(GatewayRequest request) throws Exception {
        String teamId = request.pathParam("id");
        if (!hasTeamPermission(request.principal(), "teams.manage_members", teamId)) {
            return error(403, "Missing permission for team scope");
        }
        ObjectNode body = objectBody(request);
        List<MemberSeed> seeds = body.has("members") ? memberSeeds(body.get("members")) : List.of(memberSeed(body));
        if (seeds.stream().anyMatch(seed -> !ordinaryTeamRole(seed.role()))) {
            return error(403, "Team administrator grants require interactive platform provisioning");
        }
        List<TeamMemberRecord> added = identities.addTeamMembers(teamId, seeds);
        if (seeds.size() == 1) {
            if (added.isEmpty()) throw new IllegalArgumentException("Team member was not added");
            return GatewayResponse.json(201, memberJson(added.getFirst()).toString());
        }
        ArrayNode members = JSON.createArrayNode();
        for (TeamMemberRecord member : added) members.add(memberJson(member));
        ObjectNode response = JSON.createObjectNode();
        response.set("members", members);
        response.put("total", members.size());
        return GatewayResponse.json(200, response.toString());
    }

    private GatewayResponse replaceMemberRole(GatewayRequest request) throws Exception {
        String teamId = request.pathParam("id");
        if (!hasTeamPermission(request.principal(), "teams.manage_members", teamId)) {
            return error(403, "Missing permission for team scope");
        }
        ObjectNode body = objectBody(request);
        if (body.size() != 2 || !body.has("role") || !body.has("expected_role")) {
            throw new IllegalArgumentException("role and expected_role are required");
        }
        String nextRole = requiredText(body, "role");
        String expectedRole = requiredText(body, "expected_role");
        TeamMemberRecord updated =
                identities.replaceTeamMemberRole(teamId, request.pathParam("user"), expectedRole, nextRole);
        return GatewayResponse.json(200, memberJson(updated).toString());
    }

    private GatewayResponse transferAdministrator(GatewayRequest request) throws Exception {
        String teamId = request.pathParam("id");
        Principal principal = request.principal();
        if (!principal.managementSession() || !hasTeamPermission(principal, "teams.manage_members", teamId)) {
            return error(403, "Interactive team administrator authorization required");
        }
        ObjectNode body = objectBody(request);
        if (body.size() != 2 || !body.has("from_user_id") || !body.has("to_user_id")) {
            throw new IllegalArgumentException("from_user_id and to_user_id are required");
        }
        String fromUserId = requiredText(body, "from_user_id");
        String toUserId = requiredText(body, "to_user_id");
        if (!principal.adminBypass() && !fromUserId.equals(principal.subject())) {
            return error(403, "Only the departing administrator may transfer this role");
        }
        TeamMemberRecord newAdmin = identities.transferTeamAdministrator(teamId, fromUserId, toUserId);
        return GatewayResponse.json(200, memberJson(newAdmin).toString());
    }

    private GatewayResponse removeMember(GatewayRequest request) throws Exception {
        String teamId = request.pathParam("id");
        if (!hasTeamPermission(request.principal(), "teams.manage_members", teamId)) {
            return error(403, "Missing permission for team scope");
        }
        String identifier = request.pathParam("user");
        // Route values may be either IDs or aliases. An exact immutable ID wins over a colliding username.
        UserRecord user = identities.findUserById(identifier).orElse(null);
        if (user == null) user = identities.findUserByLogin(identifier).orElse(null);
        if (user == null) return error(404, "User not found");
        return identities.removeTeamMemberPreservingAdmin(teamId, user.id())
                ? GatewayResponse.json(200, "{\"message\":\"Team member removed\"}")
                : error(404, "Team member not found");
    }

    private GatewayResponse listExternalMembers(GatewayRequest request) throws Exception {
        String teamId = request.pathParam("id");
        if (identities.findTeam(teamId).isEmpty()) return error(404, "Team not found");
        if (!hasTeamPermission(request.principal(), "teams.read", teamId)) {
            return error(403, "Team access denied");
        }
        ArrayNode members = JSON.createArrayNode();
        for (PendingExternalTeamMemberRecord member : identities.listPendingExternalTeamMembers(teamId)) {
            members.add(externalMemberJson(member));
        }
        ObjectNode response = JSON.createObjectNode();
        response.set("external_members", members);
        response.put("total", members.size());
        return GatewayResponse.json(200, response.toString());
    }

    private GatewayResponse addExternalMember(GatewayRequest request) throws Exception {
        String teamId = request.pathParam("id");
        if (!hasTeamPermission(request.principal(), "teams.manage_members", teamId)) {
            return error(403, "Missing permission for team scope");
        }
        PendingExternalMemberSeed seed = pendingExternalMemberSeed(objectBody(request));
        if (!ordinaryTeamRole(seed.role())) {
            return error(403, "External OIDC invitations cannot grant administrator roles");
        }
        PendingExternalTeamMemberRecord member = identities.addPendingExternalTeamMember(teamId, seed);
        return GatewayResponse.json(201, externalMemberJson(member).toString());
    }

    private GatewayResponse removeExternalMember(GatewayRequest request) throws Exception {
        String teamId = request.pathParam("id");
        if (!hasTeamPermission(request.principal(), "teams.manage_members", teamId)) {
            return error(403, "Missing permission for team scope");
        }
        return identities.removePendingExternalTeamMember(teamId, request.pathParam("pending"))
                ? GatewayResponse.json(200, "{\"message\":\"Pending external Team member removed\"}")
                : error(404, "Pending external Team member not found");
    }

    static boolean hasTeamPermission(Principal principal, String permission, String teamId) {
        if (principal.adminBypass()) return true;
        return principal.teams() != null
                && principal.teams().contains(teamId)
                && principal.hasPermission(permission, teamId);
    }

    private static boolean ordinaryTeamRole(String role) {
        return "viewer".equals(role) || "developer".equals(role);
    }

    private static boolean privilegedRole(String role) {
        return "platform_admin".equals(role) || "team_admin".equals(role);
    }

    private static List<MemberSeed> memberSeeds(JsonNode node) {
        if (node == null || node.isNull()) return List.of();
        if (!node.isArray()) throw new IllegalArgumentException("members must be an array");
        List<MemberSeed> result = new ArrayList<>();
        for (JsonNode member : node) result.add(memberSeed(member));
        return List.copyOf(result);
    }

    private static MemberSeed memberSeed(JsonNode node) {
        if (node == null) throw new IllegalArgumentException("member is required");
        if (node.isTextual()) return new MemberSeed(node.asText(), "viewer");
        if (!node.isObject()) throw new IllegalArgumentException("member must be a string or object");
        String identifier = firstText(node, "user_id", "email", "username", "identifier");
        if (identifier == null)
            throw new IllegalArgumentException("member requires user_id, email, username, or identifier");
        return new MemberSeed(identifier, nullableText(node, "role"));
    }

    private static PendingExternalMemberSeed pendingExternalMemberSeed(JsonNode node) {
        if (node == null || !node.isObject()) throw new IllegalArgumentException("external member must be an object");
        return new PendingExternalMemberSeed(
                requiredText(node, "issuer"),
                nullableText(node, "subject"),
                nullableText(node, "verified_email"),
                nullableText(node, "role"));
    }

    private static String firstText(JsonNode node, String... names) {
        for (String name : names) {
            String value = nullableText(node, name);
            if (value != null && !value.isBlank()) return value;
        }
        return null;
    }

    private static ObjectNode userJson(UserRecord user) {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", user.id());
        node.put("username", user.username());
        if (user.email() == null) node.putNull("email");
        else node.put("email", user.email());
        if (user.displayName() != null) node.put("display_name", user.displayName());
        node.put("enabled", user.enabled());
        node.put("is_admin", user.admin());
        node.put("created_at", user.createdAt());
        node.put("updated_at", user.updatedAt());
        node.put("version", user.version());
        return node;
    }

    private static ObjectNode teamJson(TeamRecord team, int memberCount) {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", team.id());
        node.put("name", team.name());
        if (team.description() == null) node.putNull("description");
        else node.put("description", team.description());
        node.put("member_count", memberCount);
        node.put("created_at", team.createdAt());
        node.put("updated_at", team.updatedAt());
        node.put("version", team.version());
        return node;
    }

    private static ObjectNode memberJson(TeamMemberRecord member) {
        ObjectNode node = JSON.createObjectNode();
        node.put("team_id", member.teamId());
        node.put("user_id", member.userId());
        node.put("username", member.username());
        if (member.email() != null) node.put("email", member.email());
        node.put("role", member.role());
        node.put("joined_at", member.joinedAt());
        return node;
    }

    private static ObjectNode externalMemberJson(PendingExternalTeamMemberRecord member) {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", member.id());
        node.put("team_id", member.teamId());
        node.put("issuer", member.issuer());
        node.put("match_type", member.matchType());
        if ("subject".equals(member.matchType())) {
            node.put("subject", member.matchValue());
        } else {
            node.put("verified_email", member.matchValue());
        }
        node.put("role", member.role());
        node.put("created_at", member.createdAt());
        return node;
    }

    private static ObjectNode objectBody(GatewayRequest request) throws Exception {
        JsonNode body = JSON.readTree(request.body());
        if (body == null || !body.isObject()) throw new IllegalArgumentException("JSON object body required");
        return (ObjectNode) body;
    }

    private static String requiredText(JsonNode body, String field) {
        String value = nullableText(body, field);
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required");
        return value;
    }

    private static String nullableText(JsonNode body, String field) {
        JsonNode value = body.get(field);
        if (value == null || value.isNull()) return null;
        if (!value.isTextual()) throw new IllegalArgumentException(field + " must be a string");
        return value.asText();
    }

    private static boolean booleanValue(JsonNode body, String field, boolean fallback) {
        JsonNode value = body.get(field);
        if (value == null || value.isNull()) return fallback;
        if (!value.isBoolean()) throw new IllegalArgumentException(field + " must be boolean");
        return value.booleanValue();
    }

    private static GatewayResponse unauthorized(String message) {
        return new GatewayResponse(
                401,
                Map.of(
                        "content-type",
                        "application/json; charset=utf-8",
                        "www-authenticate",
                        "Bearer realm=\"clever-management\""),
                errorBytes(message));
    }

    private static GatewayResponse error(int status, String message) {
        return GatewayResponse.json(status, new String(errorBytes(message), StandardCharsets.UTF_8));
    }

    private static byte[] errorBytes(String message) {
        return JSON.createObjectNode()
                .put("detail", message == null ? "error" : message)
                .toString()
                .getBytes(StandardCharsets.UTF_8);
    }
}

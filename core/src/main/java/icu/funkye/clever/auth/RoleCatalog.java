package icu.funkye.clever.auth;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** ContextForge-compatible built-in RBAC roles, kept as code so bootstrap is deterministic. */
public final class RoleCatalog {
    public enum Scope {
        GLOBAL,
        TEAM
    }

    public record RoleDefinition(String name, Scope scope, Set<String> permissions) {
        public RoleDefinition {
            permissions = Set.copyOf(permissions);
        }
    }

    private static final Set<String> TEAM_ADMIN = Set.of(
            "admin.dashboard",
            "admin.overview",
            "gateways.read",
            "gateways.create",
            "gateways.update",
            "gateways.delete",
            "servers.read",
            "servers.use",
            "servers.create",
            "servers.update",
            "servers.delete",
            "teams.read",
            "teams.update",
            "teams.join",
            "teams.delete",
            "teams.manage_members",
            "tools.read",
            "tools.create",
            "tools.update",
            "tools.delete",
            "tools.execute",
            "tools.preview",
            "tools.manage_plugins",
            "resources.read",
            "resources.create",
            "resources.update",
            "resources.delete",
            "prompts.read",
            "prompts.create",
            "prompts.update",
            "prompts.delete",
            "a2a.read",
            "a2a.create",
            "a2a.update",
            "a2a.delete",
            "a2a.invoke",
            "grpc.read",
            "grpc.create",
            "grpc.update",
            "grpc.delete",
            "grpc.invoke",
            "llm.manage",
            "llm.read",
            "llm.invoke",
            "plugins.read",
            "tokens.create",
            "tokens.read",
            "tokens.update",
            "tokens.revoke");

    private static final Set<String> DEVELOPER = Set.of(
            "admin.dashboard",
            "admin.overview",
            "gateways.read",
            "gateways.create",
            "gateways.update",
            "gateways.delete",
            "servers.read",
            "servers.use",
            "servers.create",
            "servers.update",
            "servers.delete",
            "teams.read",
            "teams.join",
            "tools.read",
            "tools.create",
            "tools.update",
            "tools.delete",
            "tools.execute",
            "tools.preview",
            "resources.read",
            "resources.create",
            "resources.update",
            "resources.delete",
            "prompts.read",
            "prompts.create",
            "prompts.update",
            "prompts.delete",
            "a2a.read",
            "a2a.create",
            "a2a.update",
            "a2a.delete",
            "a2a.invoke",
            "grpc.read",
            "grpc.create",
            "grpc.update",
            "grpc.delete",
            "grpc.invoke",
            "llm.read",
            "llm.invoke",
            "plugins.read",
            "tokens.create",
            "tokens.read",
            "tokens.update",
            "tokens.revoke");

    private static final Set<String> VIEWER = Set.of(
            "admin.dashboard",
            "admin.overview",
            "gateways.read",
            "servers.read",
            "servers.use",
            "teams.read",
            "teams.join",
            "tools.read",
            "tools.execute",
            "tools.preview",
            "resources.read",
            "prompts.read",
            "a2a.read",
            "grpc.read",
            "llm.read",
            "plugins.read",
            "tokens.create",
            "tokens.read",
            "tokens.update",
            "tokens.revoke");

    private static final Set<String> PLATFORM_VIEWER = Set.of(
            "admin.dashboard",
            "admin.overview",
            "gateways.read",
            "servers.read",
            "servers.use",
            "teams.read",
            "teams.join",
            "tools.read",
            "tools.preview",
            "workloads.read",
            "workloads.credentials.read",
            "resources.read",
            "prompts.read",
            "a2a.read",
            "grpc.read",
            "llm.read",
            "plugins.read",
            "tokens.create",
            "tokens.read",
            "tokens.update",
            "tokens.revoke");

    private static final Map<String, RoleDefinition> BUILT_INS;

    static {
        LinkedHashMap<String, RoleDefinition> roles = new LinkedHashMap<>();
        roles.put("platform_admin", new RoleDefinition("platform_admin", Scope.GLOBAL, Set.of("*")));
        roles.put("team_admin", new RoleDefinition("team_admin", Scope.TEAM, TEAM_ADMIN));
        roles.put("developer", new RoleDefinition("developer", Scope.TEAM, DEVELOPER));
        roles.put("viewer", new RoleDefinition("viewer", Scope.TEAM, VIEWER));
        roles.put("platform_viewer", new RoleDefinition("platform_viewer", Scope.GLOBAL, PLATFORM_VIEWER));
        BUILT_INS = Map.copyOf(roles);
    }

    private RoleCatalog() {}

    public static Map<String, RoleDefinition> builtIns() {
        return BUILT_INS;
    }

    public static RoleDefinition require(String name) {
        RoleDefinition role = BUILT_INS.get(name);
        if (role == null) throw new IllegalArgumentException("Unknown built-in role: " + name);
        return role;
    }
}

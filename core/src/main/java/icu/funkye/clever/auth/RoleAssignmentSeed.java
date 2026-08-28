package icu.funkye.clever.auth;

public record RoleAssignmentSeed(String role, RoleCatalog.Scope scope, String scopeId) {
    public RoleAssignmentSeed {
        RoleCatalog.RoleDefinition definition = RoleCatalog.require(role);
        if (definition.scope() != scope) throw new IllegalArgumentException("Role scope mismatch for " + role);
        if (scope == RoleCatalog.Scope.TEAM && (scopeId == null || scopeId.isBlank())) {
            throw new IllegalArgumentException("scope_id is required for team role assignments");
        }
        scopeId = scope == RoleCatalog.Scope.GLOBAL ? "" : scopeId;
    }
}

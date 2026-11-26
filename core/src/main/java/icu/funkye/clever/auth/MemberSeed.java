package icu.funkye.clever.auth;

public record MemberSeed(String identifier, String role) {
    public MemberSeed {
        if (identifier == null || identifier.isBlank())
            throw new IllegalArgumentException("member identifier is required");
        role = normalizeRole(role);
        RoleCatalog.RoleDefinition definition = RoleCatalog.require(role);
        if (definition.scope() != RoleCatalog.Scope.TEAM) {
            throw new IllegalArgumentException("Member role must be team-scoped: " + role);
        }
    }

    private static String normalizeRole(String value) {
        if (value == null || value.isBlank() || "member".equalsIgnoreCase(value)) return "viewer";
        if ("owner".equalsIgnoreCase(value)) return "team_admin";
        return value.trim().toLowerCase(java.util.Locale.ROOT);
    }
}

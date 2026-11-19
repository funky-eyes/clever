package icu.funkye.clever.auth;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** Immutable authenticated identity plus global and team-scoped action permissions. */
public record Principal(
        String subject,
        CredentialType credentialType,
        Set<String> permissions,
        Map<String, Set<String>> teamPermissions,
        Set<String> teams,
        boolean adminBypass,
        UserIdentity userIdentity,
        WorkloadIdentity workloadIdentity) {

    public Principal {
        permissions = Set.copyOf(permissions == null ? Set.of() : permissions);
        LinkedHashMap<String, Set<String>> scoped = new LinkedHashMap<>();
        if (teamPermissions != null) {
            teamPermissions.forEach((team, values) -> scoped.put(team, Set.copyOf(values)));
        }
        teamPermissions = Map.copyOf(scoped);
        teams = teams == null ? null : Set.copyOf(teams);
        if (userIdentity != null && subject != null && !subject.equals(userIdentity.id())) {
            throw new IllegalArgumentException("principal subject must match user identity id");
        }
    }

    /** Compatibility constructor for authenticated user identities before workload binding. */
    public Principal(
            String subject,
            CredentialType credentialType,
            Set<String> permissions,
            Map<String, Set<String>> teamPermissions,
            Set<String> teams,
            boolean adminBypass,
            UserIdentity userIdentity) {
        this(subject, credentialType, permissions, teamPermissions, teams, adminBypass, userIdentity, null);
    }

    /** Compatibility constructor for callers that do not yet attach authoritative identity metadata. */
    public Principal(
            String subject,
            CredentialType credentialType,
            Set<String> permissions,
            Map<String, Set<String>> teamPermissions,
            Set<String> teams,
            boolean adminBypass) {
        this(subject, credentialType, permissions, teamPermissions, teams, adminBypass, null, null);
    }

    /** Compatibility constructor for API/bootstrap identities whose permissions apply to their whole token scope. */
    public Principal(
            String subject,
            CredentialType credentialType,
            Set<String> permissions,
            Set<String> teams,
            boolean adminBypass) {
        this(subject, credentialType, permissions, Map.of(), teams, adminBypass, null, null);
    }

    public static Principal anonymous() {
        return new Principal(null, CredentialType.ANONYMOUS, Set.of(), Map.of(), Set.of(), false, null, null);
    }

    public static Principal bootstrap() {
        return new Principal(
                "bootstrap", CredentialType.BOOTSTRAP_SESSION, Set.of("*"), Map.of(), null, true, null, null);
    }

    public Principal withUserIdentity(UserIdentity identity) {
        if (identity == null) return this;
        return new Principal(
                subject, credentialType, permissions, teamPermissions, teams, adminBypass, identity, workloadIdentity);
    }

    Principal withWorkloadIdentity(WorkloadIdentity identity) {
        if (identity == null) return this;
        return new Principal(
                subject, credentialType, permissions, teamPermissions, teams, adminBypass, userIdentity, identity);
    }

    /** True when the authenticated request carries both a human and a workload/agent identity. */
    public boolean delegatedWorkload() {
        return userIdentity != null && workloadIdentity != null;
    }

    public boolean authenticated() {
        return credentialType != CredentialType.ANONYMOUS;
    }

    public boolean managementSession() {
        return credentialType == CredentialType.BOOTSTRAP_SESSION
                || credentialType == CredentialType.SESSION
                || credentialType == CredentialType.OIDC;
    }

    /** Coarse route gate: global permission or the permission in at least one team scope. */
    public boolean hasPermission(String permission) {
        if (permissions.contains("*") || permissions.contains(permission)) return true;
        return teamPermissions.values().stream()
                .anyMatch(values -> values.contains("*") || values.contains(permission));
    }

    /**
     * Global-only control-plane permission. Scoped API/workload credentials and a human request narrowed by a
     * workload never satisfy global control-plane gates merely because the effective permission set contains the
     * action name.
     */
    public boolean hasGlobalPermission(String permission) {
        boolean scopedCredential = credentialType == CredentialType.API_TOKEN
                || credentialType == CredentialType.WORKLOAD_TOKEN
                || workloadIdentity != null;
        if (scopedCredential && teams != null) return false;
        return permissions.contains("*") || permissions.contains(permission);
    }

    /** Resource-aware gate: global permission or the exact team-scoped assignment. */
    public boolean hasPermission(String permission, String teamId) {
        if (permissions.contains("*") || permissions.contains(permission)) return true;
        if (teamId == null) return hasPermission(permission);
        Set<String> values = teamPermissions.get(teamId);
        return values != null && (values.contains("*") || values.contains(permission));
    }

    public Set<String> allPermissions() {
        if (permissions.contains("*")) return Set.of("*");
        LinkedHashSet<String> result = new LinkedHashSet<>(permissions);
        teamPermissions.values().forEach(result::addAll);
        return Set.copyOf(result);
    }

    /** Permissions safe to delegate into an API token covering the given team set. */
    public Set<String> delegablePermissions(Set<String> tokenTeams) {
        if (permissions.contains("*")) return Set.of("*");
        LinkedHashSet<String> result = new LinkedHashSet<>(permissions);
        if (tokenTeams == null || tokenTeams.isEmpty()) {
            // A public-only token must not inherit a team-scoped permission from an unrelated team.
            return Set.copyOf(result);
        }
        boolean first = true;
        LinkedHashSet<String> intersection = new LinkedHashSet<>();
        for (String team : tokenTeams) {
            LinkedHashSet<String> perTeam = new LinkedHashSet<>(permissions);
            Set<String> scoped = teamPermissions.get(team);
            if (scoped != null) perTeam.addAll(scoped);
            if (first) {
                intersection.addAll(perTeam);
                first = false;
            } else {
                intersection.retainAll(perTeam);
            }
        }
        return Set.copyOf(intersection);
    }
}

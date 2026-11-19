package icu.funkye.clever.auth;

import java.util.List;
import java.util.Optional;
import java.util.Set;

public interface IdentityStore {
    void ensureBuiltInRoles() throws Exception;

    UserRecord ensureBootstrapAdmin(String username, String email, String passwordHash) throws Exception;

    Optional<UserRecord> findUserByLogin(String login) throws Exception;

    Optional<UserRecord> findUserById(String id) throws Exception;

    List<UserRecord> listUsers() throws Exception;

    UserRecord createUser(
            String username,
            String email,
            String displayName,
            String passwordHash,
            boolean admin,
            List<RoleAssignmentSeed> assignments)
            throws Exception;

    UserRecord findOrCreateOidcUser(
            String issuer,
            String subject,
            String preferredUsername,
            String email,
            boolean emailVerified,
            String displayName,
            boolean jitProvisioning)
            throws Exception;

    List<TeamRecord> listTeams() throws Exception;

    Optional<TeamRecord> findTeam(String id) throws Exception;

    TeamRecord createTeam(String name, String description, String creatorUserId, List<MemberSeed> members)
            throws Exception;

    List<TeamMemberRecord> listTeamMembers(String teamId) throws Exception;
    /** Add or update members and return only records referenced by the request, not the whole team. */
    List<TeamMemberRecord> addTeamMembers(String teamId, List<MemberSeed> members) throws Exception;

    boolean removeTeamMember(String teamId, String userId) throws Exception;
    /**
     * HTTP-safe removal: fail closed when removing the last team_admin grant.
     * The legacy removeTeamMember method remains available for internal compatibility.
     */
    default boolean removeTeamMemberPreservingAdmin(String teamId, String userId) throws Exception {
        throw new UnsupportedOperationException("Protected team member removal is not supported");
    }

    /**
     * Atomically transfer team_admin to an existing team member and retain the source as a viewer
     * if they have no other ordinary team role. Callers must enforce privileged actor authorization.
     */
    default TeamMemberRecord transferTeamAdministrator(String teamId, String fromUserId, String toUserId)
            throws Exception {
        throw new UnsupportedOperationException("Atomic team administrator transfer is not supported");
    }

    /**
     * Atomically replace ordinary team roles with one viewer/developer grant.
     * Implementations must lock the membership, compare the expected displayed role, and preserve global roles.
     * A default preserves compatibility for alternate IdentityStore providers that do not support replacement.
     */
    default TeamMemberRecord replaceTeamMemberRole(String teamId, String userId, String expectedRole, String nextRole)
            throws Exception {
        throw new UnsupportedOperationException("Atomic team role replacement is not supported");
    }

    List<PendingExternalTeamMemberRecord> listPendingExternalTeamMembers(String teamId) throws Exception;

    PendingExternalTeamMemberRecord addPendingExternalTeamMember(String teamId, PendingExternalMemberSeed member)
            throws Exception;

    boolean removePendingExternalTeamMember(String teamId, String pendingMemberId) throws Exception;

    void assignRole(String userId, String role, RoleCatalog.Scope scope, String scopeId) throws Exception;

    Principal resolveSessionPrincipal(String userId, Set<String> narrowedTeams, boolean narrowingRequested)
            throws Exception;

    Principal resolveOidcPrincipal(String userId) throws Exception;
}

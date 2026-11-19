package icu.funkye.clever.mcpapps;

import icu.funkye.clever.auth.*;
import icu.funkye.clever.config.CleverConfig;

import java.util.List;
import java.util.Optional;
import java.util.Set;

final class TestAuthFactory {
    private TestAuthFactory() {}

    static AuthService unauthenticatedOnly() {
        return new AuthService(
                CleverConfig.fromSystem(),
                new LocalJwtService(Optional.empty()),
                new EmptyApiTokenStore(),
                new EmptyIdentityStore(),
                new SessionTokenService(new EmptySessionTokenStore()));
    }

    private static final class EmptySessionTokenStore implements SessionTokenStore {
        @Override
        public boolean createForUserVersion(SessionTokenRecord record, long expectedUserVersion) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<SessionTokenRecord> find(String jti) {
            return Optional.empty();
        }

        @Override
        public boolean revoke(String jti, String userId, long revokedAt) {
            return false;
        }

        @Override
        public int revokeAllForUser(String userId, long revokedAt) {
            return 0;
        }

        @Override
        public int deleteExpiredBefore(long nowEpochSeconds, int limit) {
            return 0;
        }
    }

    private static final class EmptyApiTokenStore implements ApiTokenStore {
        @Override
        public ApiTokenRecord create(ApiTokenRecord record) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<ApiTokenRecord> find(String jti) {
            return Optional.empty();
        }

        @Override
        public List<ApiTokenRecord> list(String subject, boolean allSubjects) {
            return List.of();
        }

        @Override
        public boolean revoke(String jti, String subject, boolean allSubjects, long revokedAt) {
            return false;
        }
    }

    private static final class EmptyIdentityStore implements IdentityStore {
        @Override
        public void ensureBuiltInRoles() {}

        @Override
        public UserRecord ensureBootstrapAdmin(String username, String email, String passwordHash) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<UserRecord> findUserByLogin(String login) {
            return Optional.empty();
        }

        @Override
        public Optional<UserRecord> findUserById(String id) {
            return Optional.empty();
        }

        @Override
        public List<UserRecord> listUsers() {
            return List.of();
        }

        @Override
        public UserRecord createUser(
                String username,
                String email,
                String displayName,
                String passwordHash,
                boolean admin,
                List<RoleAssignmentSeed> assignments) {
            throw new UnsupportedOperationException();
        }

        @Override
        public UserRecord findOrCreateOidcUser(
                String issuer,
                String subject,
                String preferredUsername,
                String email,
                boolean emailVerified,
                String displayName,
                boolean jitProvisioning) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<TeamRecord> listTeams() {
            return List.of();
        }

        @Override
        public Optional<TeamRecord> findTeam(String id) {
            return Optional.empty();
        }

        @Override
        public TeamRecord createTeam(String name, String description, String creatorUserId, List<MemberSeed> members) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<TeamMemberRecord> listTeamMembers(String teamId) {
            return List.of();
        }

        @Override
        public List<TeamMemberRecord> addTeamMembers(String teamId, List<MemberSeed> members) {
            return List.of();
        }

        @Override
        public boolean removeTeamMember(String teamId, String userId) {
            return false;
        }

        @Override
        public List<PendingExternalTeamMemberRecord> listPendingExternalTeamMembers(String teamId) {
            return List.of();
        }

        @Override
        public PendingExternalTeamMemberRecord addPendingExternalTeamMember(
                String teamId, PendingExternalMemberSeed member) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean removePendingExternalTeamMember(String teamId, String pendingMemberId) {
            return false;
        }

        @Override
        public void assignRole(String userId, String role, RoleCatalog.Scope scope, String scopeId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Principal resolveSessionPrincipal(String userId, Set<String> narrowedTeams, boolean narrowingRequested) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Principal resolveOidcPrincipal(String userId) {
            throw new UnsupportedOperationException();
        }
    }
}

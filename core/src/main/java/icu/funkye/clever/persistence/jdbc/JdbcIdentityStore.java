package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.IdentityConflictException;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.MemberSeed;
import icu.funkye.clever.auth.PendingExternalMemberSeed;
import icu.funkye.clever.auth.PendingExternalTeamMemberRecord;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.PrincipalResolution;
import icu.funkye.clever.auth.RoleAssignmentSeed;
import icu.funkye.clever.auth.RoleCatalog;
import icu.funkye.clever.auth.TeamMemberRecord;
import icu.funkye.clever.auth.TeamRecord;
import icu.funkye.clever.auth.UserRecord;
import icu.funkye.clever.persistence.StableKeyHash;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** JDBC authority for users, memberships, roles and scoped role assignments. */
public final class JdbcIdentityStore implements IdentityStore {
    // Bound SQL text and bind parameter growth for users with unusually many memberships.
    private static final int MAX_FILTERED_PRINCIPAL_TEAMS = 64;

    private final DataSource dataSource;

    public JdbcIdentityStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    boolean usesDataSource(DataSource candidate) {
        return dataSource == candidate;
    }

    /**
     * Idempotent and replica-race-safe built-in seeding. PostgreSQL constraint errors abort a
     * transaction, so every optimistic insert is protected by a savepoint and then re-read.
     */
    @Override
    public void ensureBuiltInRoles() throws Exception {
        inTransaction(connection -> {
            for (RoleCatalog.RoleDefinition definition : RoleCatalog.builtIns().values()) {
                insertRoleIfAbsent(connection, definition);
                verifyRole(connection, definition);
                for (String permission : definition.permissions()) {
                    insertPermissionIfAbsent(connection, definition.name(), permission);
                }
            }
            return null;
        });
    }

    @Override
    public UserRecord ensureBootstrapAdmin(String username, String email, String passwordHash) throws Exception {
        if (username == null || username.isBlank())
            throw new IllegalArgumentException("bootstrap admin username is required");
        String normalizedUser = normalizeRequired(username, "username");
        String normalizedEmail = normalizeOptional(email);
        return inTransaction(connection -> {
            UserRecord existing = findByLogin(connection, normalizedUser).orElse(null);
            if (existing != null) {
                if (!existing.admin()) {
                    throw new IllegalStateException(
                            "Configured bootstrap username already exists but is not an administrator");
                }
                ensureRoleAssignment(connection, existing.id(), "platform_admin", RoleCatalog.Scope.GLOBAL, "");
                return existing;
            }

            long now = System.currentTimeMillis();
            String id = UUID.randomUUID().toString();
            Savepoint savepoint = connection.setSavepoint();
            try (PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO clever_user (id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) VALUES (?,?,?,?,?,?,?,?,?,?)")) {
                ps.setString(1, id);
                ps.setString(2, normalizedUser);
                ps.setString(3, normalizedEmail);
                ps.setString(4, normalizedUser);
                ps.setString(5, passwordHash);
                ps.setBoolean(6, true);
                ps.setBoolean(7, true);
                ps.setLong(8, now);
                ps.setLong(9, now);
                ps.setLong(10, 0);
                ps.executeUpdate();
            } catch (SQLException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcIdentityStore.java:102", e);
                if (!isIntegrityViolation(e)) throw e;
                connection.rollback(savepoint);
                UserRecord raced = findByLogin(connection, normalizedUser).orElseThrow(() -> e);
                if (!raced.admin())
                    throw new IllegalStateException("Bootstrap user creation raced with a non-admin user");
                id = raced.id();
            }
            ensureRoleAssignment(connection, id, "platform_admin", RoleCatalog.Scope.GLOBAL, "");
            return findById(connection, id).orElseThrow();
        });
    }

    @Override
    public Optional<UserRecord> findUserByLogin(String login) throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            return findByLogin(connection, login);
        }
    }

    @Override
    public Optional<UserRecord> findUserById(String id) throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            return findById(connection, id);
        }
    }

    @Override
    public List<UserRecord> listUsers() throws Exception {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement ps = connection.prepareStatement("SELECT * FROM clever_user ORDER BY username,id");
                ResultSet rs = ps.executeQuery()) {
            List<UserRecord> result = new ArrayList<>();
            while (rs.next()) result.add(readUser(rs));
            return List.copyOf(result);
        }
    }

    @Override
    public UserRecord createUser(
            String username,
            String email,
            String displayName,
            String passwordHash,
            boolean admin,
            List<RoleAssignmentSeed> assignments)
            throws Exception {
        String normalizedUser = normalizeRequired(username, "username");
        String normalizedEmail = normalizeOptional(email);
        String display = displayName == null || displayName.isBlank() ? normalizedUser : displayName.trim();
        List<RoleAssignmentSeed> roleAssignments = assignments == null ? List.of() : List.copyOf(assignments);
        return inTransaction(connection -> {
            if (findByLogin(connection, normalizedUser).isPresent())
                throw new IllegalArgumentException("User already exists");
            if (normalizedEmail != null
                    && findByLogin(connection, normalizedEmail).isPresent()) {
                throw new IllegalArgumentException("Email already exists");
            }
            String id = UUID.randomUUID().toString();
            long now = System.currentTimeMillis();
            try (PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO clever_user (id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) VALUES (?,?,?,?,?,?,?,?,?,?)")) {
                ps.setString(1, id);
                ps.setString(2, normalizedUser);
                ps.setString(3, normalizedEmail);
                ps.setString(4, display);
                ps.setString(5, passwordHash);
                ps.setBoolean(6, true);
                ps.setBoolean(7, admin);
                ps.setLong(8, now);
                ps.setLong(9, now);
                ps.setLong(10, 0);
                ps.executeUpdate();
            }
            ensureRoleAssignment(
                    connection, id, admin ? "platform_admin" : "platform_viewer", RoleCatalog.Scope.GLOBAL, "");
            for (RoleAssignmentSeed assignment : roleAssignments) {
                if (assignment.scope() == RoleCatalog.Scope.TEAM) {
                    requireTeam(connection, assignment.scopeId());
                    addMembership(connection, assignment.scopeId(), id);
                }
                ensureRoleAssignment(connection, id, assignment.role(), assignment.scope(), assignment.scopeId());
            }
            return findById(connection, id).orElseThrow();
        });
    }

    @Override
    public UserRecord findOrCreateOidcUser(
            String issuer,
            String subject,
            String preferredUsername,
            String email,
            boolean emailVerified,
            String displayName,
            boolean jitProvisioning)
            throws Exception {
        if (issuer == null || issuer.isBlank() || issuer.length() > 1024)
            throw new AuthenticationException("Invalid OIDC issuer");
        if (subject == null || subject.isBlank() || subject.length() > 1024)
            throw new AuthenticationException("Invalid OIDC subject");
        return inTransaction(connection -> {
            String verifiedEmail = emailVerified ? normalizeOptional(email) : null;
            List<PendingExternalTeamMemberRecord> pending =
                    matchingPendingExternalMembers(connection, issuer, subject, verifiedEmail);
            // Pre-existing admin invitations from older versions must not be redeemed by an
            // unattended OIDC login. Check before ANY user creation or membership mutation.
            if (pending.stream()
                    .anyMatch(member -> !"viewer".equals(member.role()) && !"developer".equals(member.role()))) {
                throw new AuthenticationException("Privileged pending OIDC membership requires interactive approval");
            }
            Optional<String> mapped = findExternalUserId(connection, issuer, subject);
            if (mapped.isPresent()) {
                String userId = mapped.orElseThrow();
                consumePendingExternalMembers(connection, userId, pending);
                return requireUser(connection, userId);
            }
            if (!jitProvisioning && pending.isEmpty()) {
                throw new AuthenticationException("OIDC identity is not provisioned");
            }

            Savepoint provision = connection.setSavepoint();
            String suffix = stableSuffix(issuer + "\n" + subject);
            String username = uniqueOidcUsername(connection, preferredUsername, verifiedEmail, suffix);
            String storedEmail = verifiedEmail;
            if (storedEmail != null && findByLogin(connection, storedEmail).isPresent()) storedEmail = null;
            String display =
                    displayName == null || displayName.isBlank() ? username : truncate(displayName.trim(), 512);
            try {
                String userId = insertOidcUser(connection, issuer, subject, username, storedEmail, display);
                consumePendingExternalMembers(connection, userId, pending);
                return requireUser(connection, userId);
            } catch (SQLException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcIdentityStore.java:236", e);
                if (!isIntegrityViolation(e)) throw e;
                connection.rollback(provision);
                Optional<String> raced = findExternalUserId(connection, issuer, subject);
                if (raced.isPresent()) {
                    String userId = raced.orElseThrow();
                    consumePendingExternalMembers(connection, userId, pending);
                    return requireUser(connection, userId);
                }
                // Never auto-link by email/username. A collision retries with a guaranteed distinct local identity.
                Savepoint retry = connection.setSavepoint();
                String retryName =
                        "oidc-" + suffix + "-" + UUID.randomUUID().toString().substring(0, 8);
                try {
                    String userId = insertOidcUser(connection, issuer, subject, retryName, null, display);
                    consumePendingExternalMembers(connection, userId, pending);
                    return requireUser(connection, userId);
                } catch (SQLException second) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcIdentityStore.java:255", second);
                    if (!isIntegrityViolation(second)) throw second;
                    connection.rollback(retry);
                    Optional<String> secondRace = findExternalUserId(connection, issuer, subject);
                    if (secondRace.isPresent()) {
                        String userId = secondRace.orElseThrow();
                        consumePendingExternalMembers(connection, userId, pending);
                        return requireUser(connection, userId);
                    }
                    throw second;
                }
            }
        });
    }

    @Override
    public List<TeamRecord> listTeams() throws Exception {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement ps = connection.prepareStatement("SELECT * FROM clever_team ORDER BY name,id");
                ResultSet rs = ps.executeQuery()) {
            List<TeamRecord> result = new ArrayList<>();
            while (rs.next()) result.add(readTeam(rs));
            return List.copyOf(result);
        }
    }

    @Override
    public Optional<TeamRecord> findTeam(String id) throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            return findTeam(connection, id);
        }
    }

    @Override
    public TeamRecord createTeam(String name, String description, String creatorUserId, List<MemberSeed> members)
            throws Exception {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("team name is required");
        String normalizedName = name.trim();
        List<MemberSeed> seeds = members == null ? List.of() : List.copyOf(members);
        return inTransaction(connection -> {
            String id = UUID.randomUUID().toString();
            long now = System.currentTimeMillis();
            try (PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO clever_team (id,name,description,created_at,updated_at,version) VALUES (?,?,?,?,?,?)")) {
                ps.setString(1, id);
                ps.setString(2, normalizedName);
                ps.setString(3, emptyToNull(description));
                ps.setLong(4, now);
                ps.setLong(5, now);
                ps.setLong(6, 0);
                ps.executeUpdate();
            }

            // Local interactive creator becomes a team admin. Transitional bootstrap-token identity is not a DB user.
            if (creatorUserId != null && findById(connection, creatorUserId).isPresent()) {
                addMembership(connection, id, creatorUserId);
                ensureRoleAssignment(connection, creatorUserId, "team_admin", RoleCatalog.Scope.TEAM, id);
            }
            addSeeds(connection, id, seeds);
            return findTeam(connection, id).orElseThrow();
        });
    }

    @Override
    public List<TeamMemberRecord> listTeamMembers(String teamId) throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            requireTeam(connection, teamId);
            return listMembers(connection, teamId);
        }
    }

    @Override
    public List<TeamMemberRecord> addTeamMembers(String teamId, List<MemberSeed> members) throws Exception {
        if (members == null || members.isEmpty()) throw new IllegalArgumentException("members must not be empty");
        return inTransaction(connection -> {
            // A later new membership takes the team FK. Lock the parent before any existing
            // member to match protected removals and administrator handoffs.
            lockTeamForAdminMutation(connection, teamId);
            var affectedUserIds = addSeeds(connection, teamId, members);
            List<TeamMemberRecord> affected = new ArrayList<>();
            for (TeamMemberRecord member : listMembers(connection, teamId)) {
                if (affectedUserIds.contains(member.userId())) affected.add(member);
            }
            return List.copyOf(affected);
        });
    }

    @Override
    public boolean removeTeamMember(String teamId, String userId) throws Exception {
        // Legacy internal contract, retained for existing callers and data migrations.
        return inTransaction(connection -> removeLockedMember(connection, teamId, userId, false));
    }

    @Override
    public boolean removeTeamMemberPreservingAdmin(String teamId, String userId) throws Exception {
        return inTransaction(connection -> {
            // Serialize all public last-administrator removals and handoffs on the same team row.
            lockTeamForAdminMutation(connection, teamId);
            return removeLockedMember(connection, teamId, userId, true);
        });
    }

    private static boolean removeLockedMember(
            Connection connection, String teamId, String userId, boolean protectLastAdmin) throws Exception {
        requireTeam(connection, teamId);
        if (!lockMembership(connection, teamId, userId)) return false;
        if (protectLastAdmin && hasTeamRole(connection, teamId, userId, "team_admin")) {
            // A disabled administrator still owns a role row, but cannot log in and manage the team.
            // Refuse to strand the team with only disabled administrators after a protected removal.
            boolean lastGrant = teamAdminCount(connection, teamId) <= 1;
            boolean lastEnabled =
                    requireUser(connection, userId).enabled() && enabledTeamAdminCount(connection, teamId) <= 1;
            if (lastGrant || lastEnabled) {
                throw new IdentityConflictException(
                        "Cannot remove the last team administrator (or last enabled team administrator); "
                                + "transfer administration first");
            }
        }

        MembershipDependency dependency =
                findPrivateServerTeamDependency(connection, teamId, userId).orElse(null);
        if (dependency != null) {
            throw new IdentityConflictException(
                    "Team membership is required by private Virtual Server association: server="
                            + dependency.serverId() + ", entity_type=" + dependency.entityType()
                            + ", entity_id=" + dependency.entityId());
        }

        try (PreparedStatement roles = connection.prepareStatement(
                "DELETE FROM clever_user_role WHERE user_id=? AND scope_type=? AND scope_id=?")) {
            roles.setString(1, userId);
            roles.setString(2, RoleCatalog.Scope.TEAM.name());
            roles.setString(3, teamId);
            roles.executeUpdate();
        }
        try (PreparedStatement ps =
                connection.prepareStatement("DELETE FROM clever_team_member WHERE team_id=? AND user_id=?")) {
            ps.setString(1, teamId);
            ps.setString(2, userId);
            return ps.executeUpdate() == 1;
        }
    }

    @Override
    public TeamMemberRecord transferTeamAdministrator(String teamId, String fromUserId, String toUserId)
            throws Exception {
        if (fromUserId == null
                || fromUserId.isBlank()
                || toUserId == null
                || toUserId.isBlank()
                || fromUserId.equals(toUserId)) {
            throw new IllegalArgumentException("Transfer requires two distinct user IDs");
        }
        return inTransaction(connection -> {
            lockTeamForAdminMutation(connection, teamId);
            // Acquire memberships in deterministic order to avoid opposite-direction transfer deadlocks.
            String first = fromUserId.compareTo(toUserId) < 0 ? fromUserId : toUserId;
            String second = fromUserId.compareTo(toUserId) < 0 ? toUserId : fromUserId;
            if (!lockMembership(connection, teamId, first) || !lockMembership(connection, teamId, second)) {
                throw new IdentityConflictException("Both administrators must be current team members");
            }
            if (!hasTeamRole(connection, teamId, fromUserId, "team_admin")) {
                throw new IdentityConflictException("Source is no longer a team administrator");
            }
            if (hasTeamRole(connection, teamId, toUserId, "team_admin")) {
                throw new IdentityConflictException("Target is already a team administrator");
            }
            if (!requireUser(connection, toUserId).enabled()) {
                throw new IdentityConflictException("Target administrator account is disabled");
            }

            // Grant first, revoke second, and publish neither if the transaction rolls back.
            ensureRoleAssignment(connection, toUserId, "team_admin", RoleCatalog.Scope.TEAM, teamId);
            try (PreparedStatement ps = connection.prepareStatement(
                    "DELETE FROM clever_user_role WHERE user_id=? AND scope_type=? AND scope_id=?"
                            + " AND role_name=?")) {
                ps.setString(1, fromUserId);
                ps.setString(2, RoleCatalog.Scope.TEAM.name());
                ps.setString(3, teamId);
                ps.setString(4, "team_admin");
                if (ps.executeUpdate() != 1) {
                    throw new IdentityConflictException("Source administrator changed during transfer");
                }
            }
            if (!hasTeamRole(connection, teamId, fromUserId, "viewer")
                    && !hasTeamRole(connection, teamId, fromUserId, "developer")) {
                ensureRoleAssignment(connection, fromUserId, "viewer", RoleCatalog.Scope.TEAM, teamId);
            }
            return findMemberWithRole(connection, teamId, toUserId, "team_admin");
        });
    }

    private static void lockTeamForAdminMutation(Connection connection, String teamId) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("SELECT id FROM clever_team WHERE id=? FOR UPDATE")) {
            ps.setString(1, teamId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new IllegalArgumentException("Team not found");
            }
        }
    }

    private static boolean hasTeamRole(Connection connection, String teamId, String userId, String role)
            throws SQLException {
        try (PreparedStatement ps =
                connection.prepareStatement("SELECT 1 FROM clever_user_role WHERE user_id=? AND scope_type=?"
                        + " AND scope_id=? AND role_name=?")) {
            ps.setString(1, userId);
            ps.setString(2, RoleCatalog.Scope.TEAM.name());
            ps.setString(3, teamId);
            ps.setString(4, role);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static long teamAdminCount(Connection connection, String teamId) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("SELECT COUNT(*) FROM clever_user_role ur"
                + " JOIN clever_team_member tm ON tm.user_id=ur.user_id AND tm.team_id=ur.scope_id"
                + " WHERE ur.scope_type=? AND ur.scope_id=? AND ur.role_name=?")) {
            ps.setString(1, RoleCatalog.Scope.TEAM.name());
            ps.setString(2, teamId);
            ps.setString(3, "team_admin");
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new SQLException("Failed to count team administrators");
                return rs.getLong(1);
            }
        }
    }

    private static long enabledTeamAdminCount(Connection connection, String teamId) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("SELECT COUNT(*) FROM clever_user_role ur"
                + " JOIN clever_team_member tm ON tm.user_id=ur.user_id AND tm.team_id=ur.scope_id"
                + " JOIN clever_user u ON u.id=ur.user_id"
                + " WHERE ur.scope_type=? AND ur.scope_id=? AND ur.role_name=? AND u.enabled=TRUE")) {
            ps.setString(1, RoleCatalog.Scope.TEAM.name());
            ps.setString(2, teamId);
            ps.setString(3, "team_admin");
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new SQLException("Failed to count enabled team administrators");
                return rs.getLong(1);
            }
        }
    }

    /**
     * Serializes a role replacement against member removal, legacy grant and OIDC materialization using the
     * membership row. A stale expected role fails closed rather than overwriting another administrator's change.
     * Existing team_admin or unknown grants must be handled by an explicitly reviewed privileged flow.
     */
    @Override
    public TeamMemberRecord replaceTeamMemberRole(String teamId, String userId, String expectedRole, String nextRole)
            throws Exception {
        requireOrdinaryTeamRole(expectedRole);
        requireOrdinaryTeamRole(nextRole);
        if (userId == null || userId.isBlank()) throw new IllegalArgumentException("user id is required");
        return inTransaction(connection -> {
            requireTeam(connection, teamId);
            if (!lockMembership(connection, teamId, userId)) {
                throw new IdentityConflictException("Team membership has changed; refresh before updating the role");
            }
            Set<String> existing = new LinkedHashSet<>();
            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT role_name FROM clever_user_role WHERE user_id=? AND scope_type=? AND scope_id=?")) {
                ps.setString(1, userId);
                ps.setString(2, RoleCatalog.Scope.TEAM.name());
                ps.setString(3, teamId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) existing.add(rs.getString("role_name"));
                }
            }
            if (existing.stream().anyMatch(role -> !"viewer".equals(role) && !"developer".equals(role))) {
                throw new IdentityConflictException("Elevated team roles require a separate privileged review");
            }
            String current = existing.contains("developer") ? "developer" : "viewer";
            if (!current.equals(expectedRole)) {
                throw new IdentityConflictException("Team role has changed; refresh before updating");
            }
            if (!(existing.size() == 1 && existing.contains(nextRole))) {
                try (PreparedStatement ps = connection.prepareStatement(
                        "DELETE FROM clever_user_role WHERE user_id=? AND scope_type=? AND scope_id=?")) {
                    ps.setString(1, userId);
                    ps.setString(2, RoleCatalog.Scope.TEAM.name());
                    ps.setString(3, teamId);
                    ps.executeUpdate();
                }
                ensureRoleAssignment(connection, userId, nextRole, RoleCatalog.Scope.TEAM, teamId);
            }
            return findMemberWithRole(connection, teamId, userId, nextRole);
        });
    }

    private static TeamMemberRecord findMemberWithRole(Connection connection, String teamId, String userId, String role)
            throws SQLException {
        try (PreparedStatement ps =
                connection.prepareStatement("SELECT u.username,u.email,tm.created_at FROM clever_team_member tm "
                        + "JOIN clever_user u ON u.id=tm.user_id WHERE tm.team_id=? AND tm.user_id=?")) {
            ps.setString(1, teamId);
            ps.setString(2, userId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new IllegalStateException("Updated team membership disappeared");
                return new TeamMemberRecord(
                        teamId,
                        userId,
                        rs.getString("username"),
                        rs.getString("email"),
                        role,
                        rs.getLong("created_at"));
            }
        }
    }

    private static void requireOrdinaryTeamRole(String role) {
        if (!"viewer".equals(role) && !"developer".equals(role)) {
            throw new IllegalArgumentException("Only viewer or developer team roles can be replaced here");
        }
    }

    @Override
    public List<PendingExternalTeamMemberRecord> listPendingExternalTeamMembers(String teamId) throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            requireTeam(connection, teamId);
            return listPendingExternalTeamMembers(connection, teamId);
        }
    }

    @Override
    public PendingExternalTeamMemberRecord addPendingExternalTeamMember(String teamId, PendingExternalMemberSeed member)
            throws Exception {
        if (member == null) throw new IllegalArgumentException("pending external member is required");
        return inTransaction(connection -> {
            requireTeam(connection, teamId);
            Optional<PendingExternalTeamMemberRecord> existing =
                    findPendingExternalTeamMember(connection, teamId, member);
            if (existing.isPresent()) return existing.orElseThrow();

            String id = UUID.randomUUID().toString();
            long now = System.currentTimeMillis();
            Savepoint savepoint = connection.setSavepoint();
            try (PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO clever_pending_external_team_member "
                            + "(id,team_id,match_hash,issuer,match_type,match_value,role_name,created_at) VALUES (?,?,?,?,?,?,?,?)")) {
                ps.setString(1, id);
                ps.setString(2, teamId);
                ps.setString(3, pendingMatchHash(member.issuer(), member.matchType(), member.matchValue()));
                ps.setString(4, member.issuer());
                ps.setString(5, member.matchType());
                ps.setString(6, member.matchValue());
                ps.setString(7, member.role());
                ps.setLong(8, now);
                ps.executeUpdate();
            } catch (SQLException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcIdentityStore.java:607", e);
                if (!isIntegrityViolation(e)) throw e;
                connection.rollback(savepoint);
                return findPendingExternalTeamMember(connection, teamId, member).orElseThrow(() -> e);
            }
            return new PendingExternalTeamMemberRecord(
                    id, teamId, member.issuer(), member.matchType(), member.matchValue(), member.role(), now);
        });
    }

    @Override
    public boolean removePendingExternalTeamMember(String teamId, String pendingMemberId) throws Exception {
        if (pendingMemberId == null || pendingMemberId.isBlank()) return false;
        return inTransaction(connection -> {
            requireTeam(connection, teamId);
            try (PreparedStatement ps = connection.prepareStatement(
                    "DELETE FROM clever_pending_external_team_member WHERE team_id=? AND id=?")) {
                ps.setString(1, teamId);
                ps.setString(2, pendingMemberId);
                return ps.executeUpdate() == 1;
            }
        });
    }

    @Override
    public void assignRole(String userId, String role, RoleCatalog.Scope scope, String scopeId) throws Exception {
        RoleCatalog.RoleDefinition definition = RoleCatalog.require(role);
        if (definition.scope() != scope) throw new IllegalArgumentException("Role scope mismatch for " + role);
        inTransaction(connection -> {
            requireUser(connection, userId);
            if (scope == RoleCatalog.Scope.TEAM) {
                requireTeam(connection, scopeId);
                if (!lockMembership(connection, scopeId, userId)) {
                    throw new IllegalArgumentException(
                            "User must be a team member before a team-scoped role can be assigned");
                }
            }
            ensureRoleAssignment(connection, userId, role, scope, scope == RoleCatalog.Scope.GLOBAL ? "" : scopeId);
            return null;
        });
    }

    @Override
    public Principal resolveSessionPrincipal(String userId, Set<String> narrowedTeams, boolean narrowingRequested)
            throws Exception {
        return resolvePrincipal(userId, CredentialType.SESSION, narrowedTeams, narrowingRequested);
    }

    @Override
    public Principal resolveOidcPrincipal(String userId) throws Exception {
        return resolvePrincipal(userId, CredentialType.OIDC, null, false);
    }

    private Principal resolvePrincipal(
            String userId, CredentialType credentialType, Set<String> narrowedTeams, boolean narrowingRequested)
            throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            if (narrowingRequested
                    && narrowedTeams != null
                    && !narrowedTeams.isEmpty()
                    && narrowedTeams.size() <= MAX_FILTERED_PRINCIPAL_TEAMS) {
                return resolveNarrowedPrincipal(connection, userId, credentialType, narrowedTeams);
            }
            UserRecord user = findById(connection, userId)
                    .orElseThrow(() -> new AuthenticationException("Authenticated user no longer exists"));
            if (!user.enabled()) throw new AuthenticationException("Authenticated user is disabled");

            Set<String> memberships = memberships(connection, user.id());
            Set<String> effectiveTeams =
                    PrincipalResolution.effectiveTeams(user.admin(), memberships, narrowedTeams, narrowingRequested);

            LinkedHashSet<String> globalPermissions = new LinkedHashSet<>();
            Map<String, LinkedHashSet<String>> scoped = new LinkedHashMap<>();
            String sql = "SELECT ur.scope_type,ur.scope_id,rp.permission FROM clever_user_role ur "
                    + "JOIN clever_role_permission rp ON rp.role_name=ur.role_name WHERE ur.user_id=?";
            int teamCount = effectiveTeams == null ? 0 : effectiveTeams.size();
            boolean filterTeams = teamCount > 0 && teamCount <= MAX_FILTERED_PRINCIPAL_TEAMS;
            if (teamCount == 0) {
                sql += " AND ur.scope_type='GLOBAL'";
            } else if (filterTeams) {
                sql += " AND (ur.scope_type='GLOBAL' OR (ur.scope_type='TEAM' AND ur.scope_id IN ("
                        + "?,".repeat(teamCount - 1) + "?)))";
            }
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setString(1, user.id());
                if (filterTeams) {
                    int parameter = 2;
                    for (String team : effectiveTeams) ps.setString(parameter++, team);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) collectGrant(rs, effectiveTeams, globalPermissions, scoped);
                }
            }
            return PrincipalResolution.assemble(
                    user.id(), credentialType, user.admin(), effectiveTeams, globalPermissions, scoped);
        }
    }

    private static Principal resolveNarrowedPrincipal(
            Connection connection, String userId, CredentialType credentialType, Set<String> requested)
            throws SQLException, AuthenticationException {
        if (userId == null || userId.isBlank())
            throw new AuthenticationException("Authenticated user no longer exists");

        try (PreparedStatement ps = connection.prepareStatement(narrowedPrincipalSql(requested.size()))) {
            bindNarrowedPrincipal(ps, 1, userId, requested);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new AuthenticationException("Authenticated user no longer exists");
                return readNarrowedPrincipal(rs, credentialType, requested);
            }
        }
    }

    static String narrowedPrincipalSql(int teamCount) {
        // Read the owner, memberships and grants at one statement snapshot. UNION ALL keeps the
        // result additive even for members of many teams. An enabled owner may have neither kind of row.
        // Administrators have no effective team set. Gate both team inputs before expanding grants,
        // leaving the independent global grants and the outer owner row intact.
        String placeholders = "?,".repeat(teamCount - 1) + "?";
        return """
                SELECT u.id,u.enabled,u.is_admin AS owner_admin,a.team_id,a.scope_type,a.scope_id,a.permission
                FROM clever_user u LEFT JOIN (
                    SELECT user_id,team_id,NULL AS scope_type,NULL AS scope_id,NULL AS permission
                    FROM clever_team_member
                    WHERE user_id=(SELECT id FROM clever_user WHERE id=? AND is_admin=FALSE) AND team_id IN (%1$s)
                    UNION ALL
                    SELECT ur.user_id,NULL,ur.scope_type,ur.scope_id,rp.permission
                    FROM clever_user_role ur JOIN clever_role_permission rp ON rp.role_name=ur.role_name
                    WHERE ur.user_id=(SELECT id FROM clever_user WHERE id=? AND is_admin=FALSE)
                      AND ur.scope_type='TEAM' AND ur.scope_id IN (%1$s)
                    UNION ALL
                    SELECT ur.user_id,NULL,ur.scope_type,ur.scope_id,rp.permission
                    FROM clever_user_role ur JOIN clever_role_permission rp ON rp.role_name=ur.role_name
                    WHERE ur.user_id=? AND ur.scope_type='GLOBAL'
                ) a ON a.user_id=u.id WHERE u.id=?
                """
                .formatted(placeholders);
    }

    static void bindNarrowedPrincipal(PreparedStatement ps, int parameter, String userId, Set<String> requested)
            throws SQLException {
        ps.setString(parameter++, userId);
        for (String team : requested) ps.setString(parameter++, team);
        ps.setString(parameter++, userId);
        for (String team : requested) ps.setString(parameter++, team);
        ps.setString(parameter++, userId);
        ps.setString(parameter, userId);
    }

    static Principal readNarrowedPrincipal(ResultSet rs, CredentialType credentialType, Set<String> requested)
            throws SQLException, AuthenticationException {
        if (!rs.getBoolean("enabled")) throw new AuthenticationException("Authenticated user is disabled");
        String id = rs.getString("id");
        boolean admin = rs.getBoolean("owner_admin");
        Set<String> memberships = new HashSet<>();
        Set<String> globalPermissions = new LinkedHashSet<>();
        Map<String, LinkedHashSet<String>> scoped = new LinkedHashMap<>();
        do {
            String team = rs.getString("team_id");
            if (team != null) memberships.add(team);
            else collectGrant(rs, requested, globalPermissions, scoped);
        } while (rs.next());
        // Grants are candidates only. Re-intersect with exact current memberships before assembly.
        var effectiveTeams = PrincipalResolution.effectiveTeams(admin, memberships, requested, true);
        return PrincipalResolution.assemble(id, credentialType, admin, effectiveTeams, globalPermissions, scoped);
    }

    private static void collectGrant(
            ResultSet rs, Set<String> teams, Set<String> globalPermissions, Map<String, LinkedHashSet<String>> scoped)
            throws SQLException {
        String scope = rs.getString("scope_type");
        String scopeId = rs.getString("scope_id");
        String permission = rs.getString("permission");
        // SQL collation may be case-insensitive; exact Java checks prevent scope expansion.
        if (RoleCatalog.Scope.GLOBAL.name().equals(scope)) globalPermissions.add(permission);
        else if (RoleCatalog.Scope.TEAM.name().equals(scope) && teams != null && teams.contains(scopeId))
            scoped.computeIfAbsent(scopeId, ignored -> new LinkedHashSet<>()).add(permission);
    }

    private static Set<String> addSeeds(Connection connection, String teamId, List<MemberSeed> seeds) throws Exception {
        // Resolve aliases first. Match the membership lock order of admin transfers and quota selectors.
        var rolesByUser = new java.util.TreeMap<String, List<String>>();
        for (MemberSeed seed : seeds) {
            // Canonical IDs win over aliases: a username may legally equal another user's UUID.
            UserRecord user = findById(connection, seed.identifier()).orElse(null);
            if (user == null) user = findByLogin(connection, seed.identifier()).orElse(null);
            if (user == null) throw new IllegalArgumentException("Unknown team member: " + seed.identifier());
            rolesByUser.computeIfAbsent(user.id(), ignored -> new ArrayList<>()).add(seed.role());
        }
        for (var entry : rolesByUser.entrySet()) {
            String userId = entry.getKey();
            addMembership(connection, teamId, userId);
            if (!lockMembership(connection, teamId, userId)) {
                throw new IllegalStateException("Team membership disappeared before role assignment");
            }
            for (String role : entry.getValue()) {
                ensureRoleAssignment(connection, userId, role, RoleCatalog.Scope.TEAM, teamId);
            }
        }
        return rolesByUser.keySet();
    }

    private static void addMembership(Connection connection, String teamId, String userId) throws SQLException {
        Savepoint savepoint = connection.setSavepoint();
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO clever_team_member (team_id,user_id,created_at) VALUES (?,?,?)")) {
            ps.setString(1, teamId);
            ps.setString(2, userId);
            ps.setLong(3, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (SQLException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcIdentityStore.java:720", e);
            if (!isIntegrityViolation(e)) throw e;
            connection.rollback(savepoint);
            if (!isMember(connection, teamId, userId)) throw e;
        }
    }

    private static List<TeamMemberRecord> listMembers(Connection connection, String teamId) throws SQLException {
        String sql =
                "SELECT tm.team_id,tm.user_id,tm.created_at,u.username,u.email,ur.role_name FROM clever_team_member tm "
                        + "JOIN clever_user u ON u.id=tm.user_id LEFT JOIN clever_user_role ur ON ur.user_id=tm.user_id "
                        + "AND ur.scope_type=? AND ur.scope_id=tm.team_id WHERE tm.team_id=? ORDER BY u.username,u.id";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, RoleCatalog.Scope.TEAM.name());
            ps.setString(2, teamId);
            try (ResultSet rs = ps.executeQuery()) {
                java.util.LinkedHashMap<String, MutableMember> grouped = new java.util.LinkedHashMap<>();
                while (rs.next()) {
                    String userId = rs.getString("user_id");
                    MutableMember member = grouped.computeIfAbsent(
                            userId,
                            ignored -> new MutableMember(
                                    rsString(rs, "team_id"),
                                    userId,
                                    rsString(rs, "username"),
                                    rsString(rs, "email"),
                                    rsLong(rs, "created_at")));
                    member.role = preferRole(member.role, rs.getString("role_name"));
                }
                List<TeamMemberRecord> result = new ArrayList<>();
                for (MutableMember member : grouped.values()) {
                    result.add(new TeamMemberRecord(
                            member.teamId,
                            member.userId,
                            member.username,
                            member.email,
                            member.role == null ? "viewer" : member.role,
                            member.joinedAt));
                }
                return List.copyOf(result);
            }
        }
    }

    private static List<PendingExternalTeamMemberRecord> listPendingExternalTeamMembers(
            Connection connection, String teamId) throws SQLException {
        try (PreparedStatement ps =
                connection.prepareStatement("SELECT id,team_id,issuer,match_type,match_value,role_name,created_at "
                        + "FROM clever_pending_external_team_member WHERE team_id=? ORDER BY created_at,id")) {
            ps.setString(1, teamId);
            try (ResultSet rs = ps.executeQuery()) {
                List<PendingExternalTeamMemberRecord> result = new ArrayList<>();
                while (rs.next()) result.add(readPendingExternalTeamMember(rs));
                return List.copyOf(result);
            }
        }
    }

    private static Optional<PendingExternalTeamMemberRecord> findPendingExternalTeamMember(
            Connection connection, String teamId, PendingExternalMemberSeed member) throws SQLException {
        String hash = pendingMatchHash(member.issuer(), member.matchType(), member.matchValue());
        try (PreparedStatement ps =
                connection.prepareStatement("SELECT id,team_id,issuer,match_type,match_value,role_name,created_at "
                        + "FROM clever_pending_external_team_member WHERE team_id=? AND match_hash=?")) {
            ps.setString(1, teamId);
            ps.setString(2, hash);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    PendingExternalTeamMemberRecord record = readPendingExternalTeamMember(rs);
                    if (record.issuer().equals(member.issuer())
                            && record.matchType().equals(member.matchType())
                            && record.matchValue().equals(member.matchValue())) {
                        return Optional.of(record);
                    }
                }
                return Optional.empty();
            }
        }
    }

    private static List<PendingExternalTeamMemberRecord> matchingPendingExternalMembers(
            Connection connection, String issuer, String subject, String verifiedEmail) throws SQLException {
        LinkedHashMap<String, PendingExternalTeamMemberRecord> result = new LinkedHashMap<>();
        collectPendingExternalMatches(connection, result, issuer, "subject", subject);
        if (verifiedEmail != null) {
            collectPendingExternalMatches(connection, result, issuer, "verified_email", verifiedEmail);
        }
        return List.copyOf(result.values());
    }

    private static void collectPendingExternalMatches(
            Connection connection,
            Map<String, PendingExternalTeamMemberRecord> result,
            String issuer,
            String matchType,
            String matchValue)
            throws SQLException {
        String hash = pendingMatchHash(issuer, matchType, matchValue);
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT id,team_id,issuer,match_type,match_value,role_name,created_at "
                        + "FROM clever_pending_external_team_member WHERE match_hash=? ORDER BY created_at,id FOR UPDATE")) {
            ps.setString(1, hash);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    PendingExternalTeamMemberRecord record = readPendingExternalTeamMember(rs);
                    // Hashes provide portable fixed-width lookup only. Authorization equality stays exact in Java.
                    if (record.issuer().equals(issuer)
                            && record.matchType().equals(matchType)
                            && record.matchValue().equals(matchValue)) {
                        result.putIfAbsent(record.id(), record);
                    }
                }
            }
        }
    }

    private static void consumePendingExternalMembers(
            Connection connection, String userId, List<PendingExternalTeamMemberRecord> pending) throws SQLException {
        for (PendingExternalTeamMemberRecord member : pending) {
            addMembership(connection, member.teamId(), userId);
            if (!lockMembership(connection, member.teamId(), userId)) {
                throw new IllegalStateException("Pending external membership disappeared before role assignment");
            }
            ensureRoleAssignment(connection, userId, member.role(), RoleCatalog.Scope.TEAM, member.teamId());
            try (PreparedStatement ps =
                    connection.prepareStatement("DELETE FROM clever_pending_external_team_member WHERE id=?")) {
                ps.setString(1, member.id());
                ps.executeUpdate();
            }
        }
    }

    private static PendingExternalTeamMemberRecord readPendingExternalTeamMember(ResultSet rs) throws SQLException {
        return new PendingExternalTeamMemberRecord(
                rs.getString("id"),
                rs.getString("team_id"),
                rs.getString("issuer"),
                rs.getString("match_type"),
                rs.getString("match_value"),
                rs.getString("role_name"),
                rs.getLong("created_at"));
    }

    private static String pendingMatchHash(String issuer, String matchType, String matchValue) {
        return StableKeyHash.composite(issuer, matchType + "\n" + matchValue);
    }

    private static String preferRole(String current, String candidate) {
        if (candidate == null) return current;
        return roleRank(candidate) > roleRank(current) ? candidate : current;
    }

    private static int roleRank(String role) {
        if (role == null) return -1;
        return switch (role) {
            case "team_admin" -> 3;
            case "developer" -> 2;
            case "viewer" -> 1;
            default -> 0;
        };
    }

    private static String rsString(ResultSet rs, String column) {
        try {
            return rs.getString(column);
        } catch (SQLException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcIdentityStore.java:887", e);
            throw new IllegalStateException(e);
        }
    }

    private static long rsLong(ResultSet rs, String column) {
        try {
            return rs.getLong(column);
        } catch (SQLException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcIdentityStore.java:897", e);
            throw new IllegalStateException(e);
        }
    }

    private static final class MutableMember {
        final String teamId;
        final String userId;
        final String username;
        final String email;
        final long joinedAt;
        String role;

        MutableMember(String teamId, String userId, String username, String email, long joinedAt) {
            this.teamId = teamId;
            this.userId = userId;
            this.username = username;
            this.email = email;
            this.joinedAt = joinedAt;
        }
    }

    private static boolean isMember(Connection connection, String teamId, String userId) throws SQLException {
        try (PreparedStatement ps =
                connection.prepareStatement("SELECT 1 FROM clever_team_member WHERE team_id=? AND user_id=?")) {
            ps.setString(1, teamId);
            ps.setString(2, userId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static void insertRoleIfAbsent(Connection connection, RoleCatalog.RoleDefinition definition)
            throws SQLException {
        if (rowExists(connection, "SELECT 1 FROM clever_role WHERE name=?", definition.name())) return;
        Savepoint savepoint = connection.setSavepoint();
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO clever_role (name,scope_type,built_in,version) VALUES (?,?,?,?)")) {
            ps.setString(1, definition.name());
            ps.setString(2, definition.scope().name());
            ps.setBoolean(3, true);
            ps.setLong(4, 0);
            ps.executeUpdate();
        } catch (SQLException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcIdentityStore.java:942", e);
            if (!isIntegrityViolation(e)) throw e;
            connection.rollback(savepoint);
        }
    }

    private static void verifyRole(Connection connection, RoleCatalog.RoleDefinition definition) throws SQLException {
        try (PreparedStatement ps =
                connection.prepareStatement("SELECT scope_type,built_in FROM clever_role WHERE name=?")) {
            ps.setString(1, definition.name());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new SQLException("Built-in role disappeared during seed: " + definition.name());
                if (!definition.scope().name().equals(rs.getString(1)) || !rs.getBoolean(2)) {
                    throw new SQLException("Built-in role conflicts with persisted definition: " + definition.name());
                }
            }
        }
    }

    private static void insertPermissionIfAbsent(Connection connection, String role, String permission)
            throws SQLException {
        if (rowExists(
                connection,
                "SELECT 1 FROM clever_role_permission WHERE role_name=? AND permission=?",
                role,
                permission)) return;
        Savepoint savepoint = connection.setSavepoint();
        try (PreparedStatement ps =
                connection.prepareStatement("INSERT INTO clever_role_permission (role_name,permission) VALUES (?,?)")) {
            ps.setString(1, role);
            ps.setString(2, permission);
            ps.executeUpdate();
        } catch (SQLException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcIdentityStore.java:971", e);
            if (!isIntegrityViolation(e)) throw e;
            connection.rollback(savepoint);
        }
    }

    private static void ensureRoleAssignment(
            Connection connection, String userId, String role, RoleCatalog.Scope scope, String scopeId)
            throws SQLException {
        String effectiveScopeId = scopeId == null ? "" : scopeId;
        if (rowExists(
                connection,
                "SELECT 1 FROM clever_user_role WHERE user_id=? AND role_name=? AND scope_type=? AND scope_id=?",
                userId,
                role,
                scope.name(),
                effectiveScopeId)) return;
        Savepoint savepoint = connection.setSavepoint();
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO clever_user_role (id,user_id,role_name,scope_type,scope_id,granted_at) VALUES (?,?,?,?,?,?)")) {
            ps.setString(1, UUID.randomUUID().toString());
            ps.setString(2, userId);
            ps.setString(3, role);
            ps.setString(4, scope.name());
            ps.setString(5, effectiveScopeId);
            ps.setLong(6, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (SQLException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcIdentityStore.java:992", e);
            if (!isIntegrityViolation(e)) throw e;
            connection.rollback(savepoint);
        }
    }

    private static boolean rowExists(Connection connection, String sql, String... values) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) ps.setString(i + 1, values[i]);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static String insertOidcUser(
            Connection connection, String issuer, String subject, String username, String email, String display)
            throws SQLException {
        String userId = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO clever_user (id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) VALUES (?,?,?,?,?,?,?,?,?,?)")) {
            ps.setString(1, userId);
            ps.setString(2, username);
            ps.setString(3, email);
            ps.setString(4, display);
            ps.setString(5, null);
            ps.setBoolean(6, true);
            ps.setBoolean(7, false);
            ps.setLong(8, now);
            ps.setLong(9, now);
            ps.setLong(10, 0);
            ps.executeUpdate();
        }
        ensureRoleAssignment(connection, userId, "platform_viewer", RoleCatalog.Scope.GLOBAL, "");
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO clever_external_identity (identity_hash,issuer,subject,user_id,created_at) VALUES (?,?,?,?,?)")) {
            ps.setString(1, StableKeyHash.composite(issuer, subject));
            ps.setString(2, issuer);
            ps.setString(3, subject);
            ps.setString(4, userId);
            ps.setLong(5, now);
            ps.executeUpdate();
        }
        return userId;
    }

    private static Optional<String> findExternalUserId(Connection connection, String issuer, String subject)
            throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT issuer,subject,user_id FROM clever_external_identity WHERE identity_hash=?")) {
            ps.setString(1, StableKeyHash.composite(issuer, subject));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    // Do not delegate security-sensitive issuer/subject equality to database collation. MySQL
                    // installations commonly use case-insensitive collations while PostgreSQL defaults to exact text.
                    if (issuer.equals(rs.getString("issuer")) && subject.equals(rs.getString("subject"))) {
                        return Optional.of(rs.getString("user_id"));
                    }
                }
                return Optional.empty();
            }
        }
    }

    private static String uniqueOidcUsername(
            Connection connection, String preferred, String verifiedEmail, String suffix) throws SQLException {
        String base = preferred;
        if (base == null || base.isBlank()) base = verifiedEmail;
        if (base == null || base.isBlank()) base = "oidc-" + suffix;
        base = base.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._@-]+", "-");
        if (base.isBlank()) base = "oidc-" + suffix;
        base = truncate(base, 220);
        if (findByLogin(connection, base).isEmpty()) return base;
        String candidate = truncate(base, Math.max(1, 220 - suffix.length() - 1)) + "-" + suffix;
        if (findByLogin(connection, candidate).isEmpty()) return candidate;
        return "oidc-" + suffix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static String stableSuffix(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(hash, 0, 8);
        } catch (java.security.NoSuchAlgorithmException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcIdentityStore.java:1068", e);
            throw new IllegalStateException(e);
        }
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static Optional<UserRecord> findByLogin(Connection connection, String login) throws SQLException {
        if (login == null || login.isBlank()) return Optional.empty();
        String sql = "SELECT * FROM clever_user WHERE LOWER(username)=LOWER(?) OR LOWER(email)=LOWER(?)";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, login.trim());
            ps.setString(2, login.trim());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                UserRecord first = readUser(rs);
                if (rs.next()) throw new SQLException("Ambiguous login identifier");
                return Optional.of(first);
            }
        }
    }

    private static Optional<UserRecord> findById(Connection connection, String id) throws SQLException {
        if (id == null || id.isBlank()) return Optional.empty();
        try (PreparedStatement ps = connection.prepareStatement("SELECT * FROM clever_user WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(readUser(rs)) : Optional.empty();
            }
        }
    }

    private static Optional<TeamRecord> findTeam(Connection connection, String id) throws SQLException {
        if (id == null || id.isBlank()) return Optional.empty();
        try (PreparedStatement ps = connection.prepareStatement("SELECT * FROM clever_team WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(readTeam(rs)) : Optional.empty();
            }
        }
    }

    private static boolean lockMembership(Connection connection, String teamId, String userId) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT 1 FROM clever_team_member WHERE team_id=? AND user_id=? FOR UPDATE")) {
            ps.setString(1, teamId);
            ps.setString(2, userId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static Optional<MembershipDependency> findPrivateServerTeamDependency(
            Connection connection, String teamId, String userId) throws SQLException {
        MembershipDependency dependency;

        dependency = findPrivateServerTeamDependency(connection, teamId, userId, "tool", "clever_tool");
        if (dependency != null) return Optional.of(dependency);
        if (tableExists(connection, "clever_local_tool")) {
            dependency = findPrivateServerTeamDependency(connection, teamId, userId, "tool", "clever_local_tool");
            if (dependency != null) return Optional.of(dependency);
        }

        dependency = findPrivateServerTeamDependency(connection, teamId, userId, "resource", "clever_resource");
        if (dependency != null) return Optional.of(dependency);
        if (tableExists(connection, "clever_local_resource")) {
            dependency =
                    findPrivateServerTeamDependency(connection, teamId, userId, "resource", "clever_local_resource");
            if (dependency != null) return Optional.of(dependency);
        }

        dependency = findPrivateServerTeamDependency(connection, teamId, userId, "prompt", "clever_prompt");
        if (dependency != null) return Optional.of(dependency);
        if (tableExists(connection, "clever_local_prompt")) {
            dependency = findPrivateServerTeamDependency(connection, teamId, userId, "prompt", "clever_local_prompt");
            if (dependency != null) return Optional.of(dependency);
        }

        if (tableExists(connection, "clever_a2a_agent")) {
            dependency = findPrivateServerTeamDependency(connection, teamId, userId, "a2a", "clever_a2a_agent");
            if (dependency != null) return Optional.of(dependency);
        }
        if (tableExists(connection, "clever_grpc_service")) {
            dependency = findPrivateServerTeamDependency(connection, teamId, userId, "grpc", "clever_grpc_service");
            if (dependency != null) return Optional.of(dependency);
        }
        return Optional.empty();
    }

    private static MembershipDependency findPrivateServerTeamDependency(
            Connection connection, String teamId, String userId, String entityType, String entityTable)
            throws SQLException {
        // entityTable/entityType are fixed internal constants from the caller above.
        String sql =
                """
                SELECT s.id AS server_id,e.entity_id
                FROM clever_server_entity e
                JOIN clever_server s ON s.id=e.server_id
                JOIN %s child ON child.id=e.entity_id
                WHERE s.visibility='private'
                  AND s.owner_id=?
                  AND e.entity_type=?
                  AND child.visibility='team'
                  AND child.team_id=?
                ORDER BY s.id,e.entity_id
                """
                        .formatted(entityTable);
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, userId);
            ps.setString(2, entityType);
            ps.setString(3, teamId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new MembershipDependency(rs.getString("server_id"), entityType, rs.getString("entity_id"));
            }
        }
    }

    private static boolean tableExists(Connection connection, String tableName) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        try (ResultSet rs = metadata.getTables(null, null, "%", new String[] {"TABLE"})) {
            while (rs.next()) {
                if (tableName.equalsIgnoreCase(rs.getString("TABLE_NAME"))) return true;
            }
        }
        return false;
    }

    private record MembershipDependency(String serverId, String entityType, String entityId) {}

    private static Set<String> memberships(Connection connection, String userId) throws SQLException {
        HashSet<String> teams = new HashSet<>();
        try (PreparedStatement ps =
                connection.prepareStatement("SELECT team_id FROM clever_team_member WHERE user_id=?")) {
            ps.setString(1, userId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) teams.add(rs.getString(1));
            }
        }
        return Set.copyOf(teams);
    }

    private static UserRecord requireUser(Connection connection, String id) throws SQLException {
        return findById(connection, id).orElseThrow(() -> new IllegalArgumentException("User not found"));
    }

    private static TeamRecord requireTeam(Connection connection, String id) throws SQLException {
        return findTeam(connection, id).orElseThrow(() -> new IllegalArgumentException("Team not found"));
    }

    private static UserRecord readUser(ResultSet rs) throws SQLException {
        return new UserRecord(
                rs.getString("id"),
                rs.getString("username"),
                rs.getString("email"),
                rs.getString("display_name"),
                rs.getString("password_hash"),
                rs.getBoolean("enabled"),
                rs.getBoolean("is_admin"),
                rs.getLong("created_at"),
                rs.getLong("updated_at"),
                rs.getLong("version"));
    }

    private static TeamRecord readTeam(ResultSet rs) throws SQLException {
        return new TeamRecord(
                rs.getString("id"),
                rs.getString("name"),
                rs.getString("description"),
                rs.getLong("created_at"),
                rs.getLong("updated_at"),
                rs.getLong("version"));
    }

    private static boolean isIntegrityViolation(SQLException e) {
        String state = e.getSQLState();
        return state != null && state.startsWith("23");
    }

    private static String normalizeRequired(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " is required");
        return value.trim().toLowerCase(Locale.ROOT);
    }

    private static String normalizeOptional(String value) {
        return value == null || value.isBlank() ? null : value.trim().toLowerCase(Locale.ROOT);
    }

    private static String emptyToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private <T> T inTransaction(SqlWork<T> work) throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                T result = work.apply(connection);
                connection.commit();
                return result;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcIdentityStore.java:1273", e);
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        }
    }

    @FunctionalInterface
    private interface SqlWork<T> {
        T apply(Connection connection) throws Exception;
    }
}

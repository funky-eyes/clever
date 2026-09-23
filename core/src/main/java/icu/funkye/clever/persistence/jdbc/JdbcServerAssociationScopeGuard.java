package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.registry.OptimisticLockException;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.servers.ServerAssociationPolicy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;

/** JDBC transaction guard for child scope mutations that participate in Virtual Server associations. */
final class JdbcServerAssociationScopeGuard {
    private JdbcServerAssociationScopeGuard() {}

    static ScopeVersion lockScopeVersion(Connection connection, String table, String id) throws SQLException {
        // table is selected only from internal constants in callers.
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT version,visibility,team_id,owner_id FROM " + table + " WHERE id=? FOR UPDATE")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                return new ScopeVersion(
                        rs.getLong("version"),
                        Visibility.parse(rs.getString("visibility")),
                        rs.getString("team_id"),
                        rs.getString("owner_id"));
            }
        }
    }

    static void validateScopeMutation(
            Connection connection,
            String entityType,
            String displayType,
            String entityId,
            ScopeVersion current,
            Visibility targetVisibility,
            String targetTeamId,
            String targetOwnerId) throws Exception {
        if (current.visibility() == targetVisibility
                && Objects.equals(current.teamId(), targetTeamId)
                && Objects.equals(current.ownerId(), targetOwnerId)) {
            return;
        }

        try (PreparedStatement ps = connection.prepareStatement("""
                SELECT s.id,s.visibility,s.team_id,s.owner_id
                FROM clever_server_entity e
                JOIN clever_server s ON s.id=e.server_id
                WHERE e.entity_type=? AND e.entity_id=?
                ORDER BY s.id
                """)) {
            ps.setString(1, entityType);
            ps.setString(2, entityId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String serverId = rs.getString("id");
                    boolean contained = ServerAssociationPolicy.audienceContained(
                            Visibility.parse(rs.getString("visibility")),
                            rs.getString("team_id"),
                            rs.getString("owner_id"),
                            targetVisibility,
                            targetTeamId,
                            targetOwnerId,
                            (teamId, userId) -> lockTeamMembership(connection, teamId, userId));
                    if (!contained) {
                        throw new IllegalStateException(
                                displayType + " scope mutation would invalidate Virtual Server association: "
                                        + serverId);
                    }
                }
            }
        }
    }

    static void validateGatewayChildScopeMutation(
            Connection connection,
            String gatewayId,
            String table,
            String entityType,
            Visibility targetVisibility,
            String targetTeamId,
            String targetOwnerId) throws Exception {
        // table is selected only from internal constants in the Registry store.
        try (PreparedStatement ps = connection.prepareStatement("""
                SELECT e.entity_id,s.id,s.visibility,s.team_id,s.owner_id
                FROM clever_server_entity e
                JOIN clever_server s ON s.id=e.server_id
                JOIN %s child ON child.id=e.entity_id
                WHERE e.entity_type=? AND child.gateway_id=?
                ORDER BY e.entity_id,s.id
                """.formatted(table))) {
            ps.setString(1, entityType);
            ps.setString(2, gatewayId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String serverId = rs.getString("id");
                    boolean contained = ServerAssociationPolicy.audienceContained(
                            Visibility.parse(rs.getString("visibility")),
                            rs.getString("team_id"),
                            rs.getString("owner_id"),
                            targetVisibility,
                            targetTeamId,
                            targetOwnerId,
                            (teamId, userId) -> lockTeamMembership(connection, teamId, userId));
                    if (!contained) {
                        throw new OptimisticLockException(
                                "Gateway scope mutation would invalidate Virtual Server association: gateway="
                                        + gatewayId
                                        + ", entity_type=" + entityType
                                        + ", entity_id=" + rs.getString("entity_id")
                                        + ", server=" + serverId);
                    }
                }
            }
        }
    }

    static ScopeVersion lockDeleteCandidate(
            Connection connection,
            String table,
            String entityType,
            String displayType,
            String id,
            Long expectedVersion) throws Exception {
        ScopeVersion current = lockScopeVersion(connection, table, id);
        if (current == null) return null;
        if (expectedVersion != null && current.version() != expectedVersion.longValue()) {
            throw new IllegalStateException(
                    displayType + " version conflict before delete: id=" + id
                            + ", expectedVersion=" + expectedVersion
                            + ", actualVersion=" + current.version());
        }

        try (PreparedStatement ps = connection.prepareStatement("""
                SELECT s.id
                FROM clever_server_entity e
                JOIN clever_server s ON s.id=e.server_id
                WHERE e.entity_type=? AND e.entity_id=?
                ORDER BY s.id
                """)) {
            ps.setString(1, entityType);
            ps.setString(2, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    throw new IllegalStateException(
                            displayType + " is associated with Virtual Server: " + rs.getString("id"));
                }
            }
        }
        return current;
    }

    private static boolean lockTeamMembership(Connection connection, String teamId, String userId)
            throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT 1 FROM clever_team_member WHERE team_id=? AND user_id=? FOR UPDATE")) {
            ps.setString(1, teamId);
            ps.setString(2, userId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    record ScopeVersion(long version, Visibility visibility, String teamId, String ownerId) {}
}

package icu.funkye.clever.mcpapps;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Optional;
import javax.sql.DataSource;

/** Portable JDBC AppBridge session store; intentionally has no in-memory/Redis ownership cache. */
public final class JdbcAppBridgeSessionStore implements AppBridgeSessionStore {
    private final DataSource dataSource;

    public JdbcAppBridgeSessionStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public AppBridgeSession create(AppBridgeSession session) throws Exception {
        String sql = """
                INSERT INTO clever_appbridge_session
                (id,principal_subject,mcp_session_id,server_id,resource_uri,created_at,expires_at)
                VALUES (?,?,?,?,?,?,?)
                """;
        try (var connection = dataSource.getConnection(); PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, session.id());
            ps.setString(2, session.principalSubject());
            ps.setString(3, session.mcpSessionId());
            ps.setString(4, session.serverId());
            ps.setString(5, session.resourceUri());
            ps.setLong(6, session.createdAt());
            ps.setLong(7, session.expiresAt());
            ps.executeUpdate();
            return session;
        }
    }

    @Override
    public Optional<AppBridgeSession> findActive(
            String id, String principalSubject, String mcpSessionId, long now) throws Exception {
        String sql = """
                SELECT id,principal_subject,mcp_session_id,server_id,resource_uri,created_at,expires_at
                FROM clever_appbridge_session
                WHERE id=? AND principal_subject=? AND mcp_session_id=? AND expires_at>?
                """;
        try (var connection = dataSource.getConnection(); PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, principalSubject);
            ps.setString(3, mcpSessionId);
            ps.setLong(4, now);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    @Override
    public boolean deleteOwned(String id, String principalSubject) throws Exception {
        try (var connection = dataSource.getConnection(); PreparedStatement ps = connection.prepareStatement(
                "DELETE FROM clever_appbridge_session WHERE id=? AND principal_subject=?")) {
            ps.setString(1, id);
            ps.setString(2, principalSubject);
            return ps.executeUpdate() == 1;
        }
    }

    private static AppBridgeSession read(ResultSet rs) throws Exception {
        return new AppBridgeSession(
                rs.getString("id"),
                rs.getString("principal_subject"),
                rs.getString("mcp_session_id"),
                rs.getString("server_id"),
                rs.getString("resource_uri"),
                rs.getLong("created_at"),
                rs.getLong("expires_at"));
    }
}

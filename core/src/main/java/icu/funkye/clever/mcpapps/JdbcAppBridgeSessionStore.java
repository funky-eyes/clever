package icu.funkye.clever.mcpapps;

import javax.sql.DataSource;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Portable JDBC AppBridge session store; intentionally has no in-memory/Redis ownership cache. */
public final class JdbcAppBridgeSessionStore implements AppBridgeSessionStore {
    private final DataSource dataSource;

    public JdbcAppBridgeSessionStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public AppBridgeSession create(AppBridgeSession session) throws Exception {
        String sql =
                """
                INSERT INTO clever_appbridge_session
                (id,principal_subject,workload_id,mcp_session_id,server_id,resource_uri,created_at,expires_at,lifecycle_state)
                VALUES (?,?,?,?,?,?,?,?,?)
                """;
        try (var connection = dataSource.getConnection();
                PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, session.id());
            ps.setString(2, session.principalSubject());
            ps.setString(3, session.workloadId());
            ps.setString(4, session.mcpSessionId());
            ps.setString(5, session.serverId());
            ps.setString(6, session.resourceUri());
            ps.setLong(7, session.createdAt());
            ps.setLong(8, session.expiresAt());
            ps.setString(9, session.lifecycleState().storageValue());
            ps.executeUpdate();
            return session;
        }
    }

    @Override
    public Optional<AppBridgeSession> findActive(String id, String principalSubject, String mcpSessionId, long now)
            throws Exception {
        return findActive(id, principalSubject, null, mcpSessionId, now);
    }

    @Override
    public Optional<AppBridgeSession> findActive(
            String id, String principalSubject, String workloadId, String mcpSessionId, long now) throws Exception {
        String workloadPredicate = workloadId == null ? "workload_id IS NULL" : "workload_id=?";
        String sql = "SELECT id,principal_subject,workload_id,mcp_session_id,server_id,resource_uri,created_at,"
                + "expires_at,lifecycle_state FROM clever_appbridge_session WHERE id=? AND principal_subject=? AND "
                + workloadPredicate + " AND mcp_session_id=? AND expires_at>?";
        try (var connection = dataSource.getConnection();
                PreparedStatement ps = connection.prepareStatement(sql)) {
            int index = 1;
            ps.setString(index++, id);
            ps.setString(index++, principalSubject);
            if (workloadId != null) ps.setString(index++, workloadId);
            ps.setString(index++, mcpSessionId);
            ps.setLong(index, now);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    @Override
    public boolean transitionLifecycle(
            String id,
            String principalSubject,
            String mcpSessionId,
            AppBridgeLifecycleState expected,
            AppBridgeLifecycleState target,
            long now)
            throws Exception {
        return transitionLifecycle(id, principalSubject, null, mcpSessionId, expected, target, now);
    }

    @Override
    public boolean transitionLifecycle(
            String id,
            String principalSubject,
            String workloadId,
            String mcpSessionId,
            AppBridgeLifecycleState expected,
            AppBridgeLifecycleState target,
            long now)
            throws Exception {
        if (expected == null || target == null) throw new IllegalArgumentException("lifecycle states are required");
        if (expected == target) throw new IllegalArgumentException("lifecycle transition must change state");
        String workloadPredicate = workloadId == null ? "workload_id IS NULL" : "workload_id=?";
        String sql = "UPDATE clever_appbridge_session SET lifecycle_state=? WHERE id=? AND principal_subject=? AND "
                + workloadPredicate + " AND mcp_session_id=? AND lifecycle_state=? AND expires_at>?";
        try (var connection = dataSource.getConnection();
                PreparedStatement ps = connection.prepareStatement(sql)) {
            int index = 1;
            ps.setString(index++, target.storageValue());
            ps.setString(index++, id);
            ps.setString(index++, principalSubject);
            if (workloadId != null) ps.setString(index++, workloadId);
            ps.setString(index++, mcpSessionId);
            ps.setString(index++, expected.storageValue());
            ps.setLong(index, now);
            return ps.executeUpdate() == 1;
        }
    }

    @Override
    public boolean deleteOwned(String id, String principalSubject) throws Exception {
        try (var connection = dataSource.getConnection();
                PreparedStatement ps = connection.prepareStatement(
                        "DELETE FROM clever_appbridge_session WHERE id=? AND principal_subject=?")) {
            ps.setString(1, id);
            ps.setString(2, principalSubject);
            return ps.executeUpdate() == 1;
        }
    }

    @Override
    public int deleteExpired(long now, int limit) throws Exception {
        if (limit <= 0 || limit > 10_000) throw new IllegalArgumentException("limit must be between 1 and 10000");
        try (var connection = dataSource.getConnection()) {
            boolean oldAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                List<String> ids = new ArrayList<>();
                try (PreparedStatement select = connection.prepareStatement(
                        "SELECT id FROM clever_appbridge_session WHERE expires_at<=? ORDER BY expires_at,id LIMIT ?")) {
                    select.setLong(1, now);
                    select.setInt(2, limit);
                    try (ResultSet rs = select.executeQuery()) {
                        while (rs.next()) ids.add(rs.getString(1));
                    }
                }
                if (ids.isEmpty()) {
                    connection.commit();
                    return 0;
                }
                String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
                int deleted;
                try (PreparedStatement delete = connection.prepareStatement(
                        "DELETE FROM clever_appbridge_session WHERE id IN (" + placeholders + ") AND expires_at<=?")) {
                    int index = 1;
                    for (String id : ids) delete.setString(index++, id);
                    delete.setLong(index, now);
                    deleted = delete.executeUpdate();
                }
                connection.commit();
                return deleted;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/mcpapps/JdbcAppBridgeSessionStore.java:152", e);
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(oldAutoCommit);
            }
        }
    }

    private static AppBridgeSession read(ResultSet rs) throws Exception {
        return new AppBridgeSession(
                rs.getString("id"),
                rs.getString("principal_subject"),
                rs.getString("workload_id"),
                rs.getString("mcp_session_id"),
                rs.getString("server_id"),
                rs.getString("resource_uri"),
                rs.getLong("created_at"),
                rs.getLong("expires_at"),
                AppBridgeLifecycleState.fromStorage(rs.getString("lifecycle_state")));
    }
}

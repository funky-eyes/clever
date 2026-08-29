package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditExportPage;
import icu.funkye.clever.audit.AuditExportQuery;
import icu.funkye.clever.audit.AuditQuery;
import icu.funkye.clever.audit.AuditRecord;
import icu.funkye.clever.audit.AuditTrailStore;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;

/** JDBC audit trail with append-only normal writes, bounded queries and explicit retention deletion. */
public final class JdbcAuditTrailStore implements AuditTrailStore {
    private static final String SELECT_COLUMNS = """
            id,timestamp,correlation_id,action,resource_type,resource_id,resource_name,
            user_id,user_email,team_id,client_ip,user_agent,request_path,request_method,
            auth_method,data_classification,requires_review,success,error_message,context_json
            """;

    private final DataSource dataSource;

    public JdbcAuditTrailStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public void append(AuditRecord record) throws Exception {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     INSERT INTO clever_audit_trail(
                       id,timestamp,correlation_id,action,resource_type,resource_id,resource_name,
                       user_id,user_email,team_id,client_ip,user_agent,request_path,request_method,
                       auth_method,data_classification,requires_review,success,error_message,context_json
                     ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                     """)) {
            int i = 1;
            statement.setString(i++, record.id());
            statement.setLong(i++, record.timestamp());
            statement.setString(i++, record.correlationId());
            statement.setString(i++, record.action().name());
            statement.setString(i++, record.resourceType());
            statement.setString(i++, record.resourceId());
            statement.setString(i++, record.resourceName());
            statement.setString(i++, record.userId());
            statement.setString(i++, record.userEmail());
            statement.setString(i++, record.teamId());
            statement.setString(i++, record.clientIp());
            statement.setString(i++, record.userAgent());
            statement.setString(i++, record.requestPath());
            statement.setString(i++, record.requestMethod());
            statement.setString(i++, record.authMethod());
            statement.setString(i++, record.dataClassification());
            statement.setBoolean(i++, record.requiresReview());
            statement.setBoolean(i++, record.success());
            statement.setString(i++, record.errorMessage());
            statement.setString(i, record.contextJson());
            statement.executeUpdate();
        }
    }

    @Override
    public Optional<AuditRecord> get(String id) throws Exception {
        if (id == null || id.isBlank()) return Optional.empty();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT " + SELECT_COLUMNS + " FROM clever_audit_trail WHERE id=?")) {
            statement.setString(1, id.trim());
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(read(result)) : Optional.empty();
            }
        }
    }

    @Override
    public List<AuditRecord> search(AuditQuery query) throws Exception {
        StringBuilder sql = new StringBuilder("SELECT ").append(SELECT_COLUMNS)
                .append(" FROM clever_audit_trail WHERE 1=1");
        List<Object> params = new ArrayList<>();
        if (query.userId() != null) { sql.append(" AND user_id=?"); params.add(query.userId()); }
        if (query.action() != null) { sql.append(" AND action=?"); params.add(query.action().name()); }
        if (query.resourceType() != null) { sql.append(" AND resource_type=?"); params.add(query.resourceType()); }
        if (query.resourceId() != null) { sql.append(" AND resource_id=?"); params.add(query.resourceId()); }
        if (query.success() != null) { sql.append(" AND success=?"); params.add(query.success()); }
        if (query.fromTimestamp() != null) { sql.append(" AND timestamp>=?"); params.add(query.fromTimestamp()); }
        if (query.toTimestamp() != null) { sql.append(" AND timestamp<=?"); params.add(query.toTimestamp()); }
        sql.append(" ORDER BY timestamp DESC, id DESC LIMIT ? OFFSET ?");
        params.add(query.limit());
        params.add(query.offset());

        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) bind(statement, i + 1, params.get(i));
            try (ResultSet result = statement.executeQuery()) {
                List<AuditRecord> records = new ArrayList<>();
                while (result.next()) records.add(read(result));
                return List.copyOf(records);
            }
        }
    }

    @Override
    public AuditExportPage exportPage(AuditExportQuery query) throws Exception {
        StringBuilder sql = new StringBuilder("SELECT ").append(SELECT_COLUMNS)
                .append(" FROM clever_audit_trail WHERE 1=1");
        List<Object> params = new ArrayList<>();
        if (query.userId() != null) { sql.append(" AND user_id=?"); params.add(query.userId()); }
        if (query.action() != null) { sql.append(" AND action=?"); params.add(query.action().name()); }
        if (query.resourceType() != null) { sql.append(" AND resource_type=?"); params.add(query.resourceType()); }
        if (query.resourceId() != null) { sql.append(" AND resource_id=?"); params.add(query.resourceId()); }
        if (query.success() != null) { sql.append(" AND success=?"); params.add(query.success()); }
        if (query.fromTimestamp() != null) { sql.append(" AND timestamp>=?"); params.add(query.fromTimestamp()); }
        sql.append(" AND timestamp<=?");
        params.add(query.toTimestamp());
        if (query.afterTimestamp() != null) {
            sql.append(" AND (timestamp>? OR (timestamp=? AND id>?))");
            params.add(query.afterTimestamp());
            params.add(query.afterTimestamp());
            params.add(query.afterId());
        }
        sql.append(" ORDER BY timestamp ASC,id ASC LIMIT ?");
        params.add(query.limit() + 1);

        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) bind(statement, i + 1, params.get(i));
            try (ResultSet result = statement.executeQuery()) {
                List<AuditRecord> records = new ArrayList<>(query.limit() + 1);
                while (result.next()) records.add(read(result));
                boolean hasMore = records.size() > query.limit();
                if (hasMore) records.remove(records.size() - 1);
                return new AuditExportPage(records, hasMore);
            }
        }
    }

    @Override
    public int deleteOlderThan(long cutoffExclusive, int limit) throws Exception {
        if (cutoffExclusive < 0) throw new IllegalArgumentException("cutoffExclusive must be >= 0");
        if (limit <= 0 || limit > 5000) throw new IllegalArgumentException("limit must be between 1 and 5000");
        try (Connection connection = dataSource.getConnection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            if (originalAutoCommit) connection.setAutoCommit(false);
            try {
                List<String> ids = new ArrayList<>(limit);
                try (PreparedStatement select = connection.prepareStatement(
                        "SELECT id FROM clever_audit_trail WHERE timestamp<? ORDER BY timestamp ASC,id ASC LIMIT ?")) {
                    select.setLong(1, cutoffExclusive);
                    select.setInt(2, limit);
                    try (ResultSet rows = select.executeQuery()) {
                        while (rows.next()) ids.add(rows.getString(1));
                    }
                }
                if (ids.isEmpty()) {
                    connection.commit();
                    return 0;
                }
                String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
                String deleteSql = "DELETE FROM clever_audit_trail WHERE timestamp<? AND id IN (" + placeholders + ")";
                int deleted;
                try (PreparedStatement delete = connection.prepareStatement(deleteSql)) {
                    delete.setLong(1, cutoffExclusive);
                    for (int i = 0; i < ids.size(); i++) delete.setString(i + 2, ids.get(i));
                    deleted = delete.executeUpdate();
                }
                connection.commit();
                return deleted;
            } catch (Exception e) {
                try {
                    connection.rollback();
                } catch (Exception rollbackFailure) {
                    e.addSuppressed(rollbackFailure);
                }
                throw e;
            } finally {
                if (originalAutoCommit && !connection.getAutoCommit()) connection.setAutoCommit(true);
            }
        }
    }

    private static void bind(PreparedStatement statement, int index, Object value) throws Exception {
        if (value instanceof String string) statement.setString(index, string);
        else if (value instanceof Boolean bool) statement.setBoolean(index, bool);
        else if (value instanceof Integer integer) statement.setInt(index, integer);
        else if (value instanceof Long number) statement.setLong(index, number);
        else statement.setObject(index, value);
    }

    private static AuditRecord read(ResultSet result) throws Exception {
        return new AuditRecord(
                result.getString("id"),
                result.getLong("timestamp"),
                result.getString("correlation_id"),
                AuditAction.valueOf(result.getString("action")),
                result.getString("resource_type"),
                result.getString("resource_id"),
                result.getString("resource_name"),
                result.getString("user_id"),
                result.getString("user_email"),
                result.getString("team_id"),
                result.getString("client_ip"),
                result.getString("user_agent"),
                result.getString("request_path"),
                result.getString("request_method"),
                result.getString("auth_method"),
                result.getString("data_classification"),
                result.getBoolean("requires_review"),
                result.getBoolean("success"),
                result.getString("error_message"),
                result.getString("context_json"));
    }
}

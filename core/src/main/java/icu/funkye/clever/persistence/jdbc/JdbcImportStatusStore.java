package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.configuration.ImportStatusRecord;
import icu.funkye.clever.configuration.ImportStatusStore;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Types;
import java.util.List;
import java.util.Optional;

/** JDBC import status catalog; no process-local state is required for status queries. */
public final class JdbcImportStatusStore implements ImportStatusStore {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};
    private final DataSource dataSource;

    public JdbcImportStatusStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public void upsert(ImportStatusRecord status) throws Exception {
        String update =
                """
                UPDATE clever_import_status SET subject_id=?,status=?,dry_run=?,conflict_strategy=?,total=?,processed=?,
                  created_count=?,updated_count=?,skipped_count=?,failed_count=?,errors_json=?,warnings_json=?,
                  started_at=?,updated_at=?,completed_at=? WHERE import_id=?
                """;
        try (Connection c = dataSource.getConnection()) {
            boolean oldAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                int changed;
                try (PreparedStatement ps = c.prepareStatement(update)) {
                    bindMutable(ps, status);
                    ps.setString(16, status.importId());
                    changed = ps.executeUpdate();
                }
                if (changed == 0) {
                    try (PreparedStatement ps = c.prepareStatement(
                            """
                            INSERT INTO clever_import_status(import_id,subject_id,status,dry_run,conflict_strategy,total,processed,
                              created_count,updated_count,skipped_count,failed_count,errors_json,warnings_json,started_at,updated_at,completed_at)
                            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                            """)) {
                        ps.setString(1, status.importId());
                        ps.setString(2, status.subjectId());
                        ps.setString(3, status.status());
                        ps.setBoolean(4, status.dryRun());
                        ps.setString(5, status.conflictStrategy());
                        ps.setInt(6, status.total());
                        ps.setInt(7, status.processed());
                        ps.setInt(8, status.created());
                        ps.setInt(9, status.updated());
                        ps.setInt(10, status.skipped());
                        ps.setInt(11, status.failed());
                        ps.setString(12, JSON.writeValueAsString(status.errors()));
                        ps.setString(13, JSON.writeValueAsString(status.warnings()));
                        ps.setLong(14, status.startedAt());
                        ps.setLong(15, status.updatedAt());
                        setNullableLong(ps, 16, status.completedAt());
                        ps.executeUpdate();
                    }
                }
                c.commit();
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcImportStatusStore.java:73", e);
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(oldAutoCommit);
            }
        }
    }

    private static void bindMutable(PreparedStatement ps, ImportStatusRecord status) throws Exception {
        ps.setString(1, status.subjectId());
        ps.setString(2, status.status());
        ps.setBoolean(3, status.dryRun());
        ps.setString(4, status.conflictStrategy());
        ps.setInt(5, status.total());
        ps.setInt(6, status.processed());
        ps.setInt(7, status.created());
        ps.setInt(8, status.updated());
        ps.setInt(9, status.skipped());
        ps.setInt(10, status.failed());
        ps.setString(11, JSON.writeValueAsString(status.errors()));
        ps.setString(12, JSON.writeValueAsString(status.warnings()));
        ps.setLong(13, status.startedAt());
        ps.setLong(14, status.updatedAt());
        setNullableLong(ps, 15, status.completedAt());
    }

    @Override
    public Optional<ImportStatusRecord> get(String importId) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT * FROM clever_import_status WHERE import_id=?")) {
            ps.setString(1, importId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    @Override
    public int deleteCompletedOlderThan(long completedBefore) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "DELETE FROM clever_import_status WHERE completed_at IS NOT NULL AND completed_at<?")) {
            ps.setLong(1, completedBefore);
            return ps.executeUpdate();
        }
    }

    private static ImportStatusRecord read(ResultSet rs) throws Exception {
        long completed = rs.getLong("completed_at");
        Long completedAt = rs.wasNull() ? null : completed;
        return new ImportStatusRecord(
                rs.getString("import_id"),
                rs.getString("subject_id"),
                rs.getString("status"),
                rs.getBoolean("dry_run"),
                rs.getString("conflict_strategy"),
                rs.getInt("total"),
                rs.getInt("processed"),
                rs.getInt("created_count"),
                rs.getInt("updated_count"),
                rs.getInt("skipped_count"),
                rs.getInt("failed_count"),
                readList(rs.getString("errors_json")),
                readList(rs.getString("warnings_json")),
                rs.getLong("started_at"),
                rs.getLong("updated_at"),
                completedAt);
    }

    private static List<String> readList(String json) throws Exception {
        return json == null || json.isBlank() ? List.of() : List.copyOf(JSON.readValue(json, STRING_LIST));
    }

    private static void setNullableLong(PreparedStatement ps, int index, Long value) throws Exception {
        if (value == null) ps.setNull(index, Types.BIGINT);
        else ps.setLong(index, value);
    }
}

package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmFileStore;
import icu.funkye.clever.llm.LlmJobStore;
import icu.funkye.clever.persistence.StoreRegistry;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Captures file ownership, job bindings and event cursors in a single consistent read. */
public final class JdbcLlmResourceSnapshotLoader {
    public record FileBinding(LlmFileStore.Entry entry, String sourceJobId, boolean deleted) {}

    public record Snapshot(
            Map<String, FileBinding> files,
            Map<String, LlmJobStore.Entry> jobs,
            Map<String, Map<String, String>> events,
            long startedNanos) {
        public Snapshot {
            files = Map.copyOf(files);
            jobs = Map.copyOf(jobs);
            var immutable = new HashMap<String, Map<String, String>>();
            events.forEach((job, values) -> immutable.put(job, Map.copyOf(values)));
            events = Map.copyOf(immutable);
        }
    }

    private final DataSource primary;

    private JdbcLlmResourceSnapshotLoader(DataSource primary) {
        this.primary = primary;
    }

    public static JdbcLlmResourceSnapshotLoader forVerifiedStores(StoreRegistry stores) {
        var primary = JdbcCompositeSnapshotStoreDomain.verify(stores).primary();
        if (!(stores.require(LlmJobStore.class) instanceof JdbcLlmJobStore jobs)
                || !jobs.usesDataSource(primary)
                || !(stores.require(LlmFileStore.class) instanceof JdbcLlmFileStore files)
                || !files.usesDataSource(primary))
            throw new IllegalStateException("LLM resource stores must share the verified JDBC transaction domain");
        return new JdbcLlmResourceSnapshotLoader(primary);
    }

    public Snapshot load() throws SQLException {
        long startedNanos = System.nanoTime();
        try (var connection = primary.getConnection()) {
            connection.setReadOnly(true);
            int isolation = "H2".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName())
                    ? Connection.TRANSACTION_SERIALIZABLE
                    : Connection.TRANSACTION_REPEATABLE_READ;
            connection.setTransactionIsolation(isolation);
            if (connection.getTransactionIsolation() != isolation)
                throw new SQLException("Consistent snapshot isolation required");
            connection.setAutoCommit(false);
            try {
                var files = JdbcLlmFileStore.loadSnapshot(connection);
                List<LlmJobStore.Entry> entries = JdbcLlmJobStore.loadResourceSnapshot(connection);
                var jobs = new HashMap<String, LlmJobStore.Entry>();
                for (var entry : entries)
                    if (jobs.put(entry.id(), entry) != null) throw new SQLException("Duplicate job binding");
                var events = new HashMap<String, Map<String, String>>();
                try (var statement = connection.prepareStatement(
                                "SELECT job_id,public_id,native_id FROM clever_llm_job_event");
                        var rows = statement.executeQuery()) {
                    while (rows.next()) {
                        String job = rows.getString(1);
                        if (!jobs.containsKey(job)) continue;
                        var previous = events.computeIfAbsent(job, ignored -> new HashMap<>())
                                .put(rows.getString(2), rows.getString(3));
                        if (previous != null) throw new SQLException("Duplicate event cursor");
                    }
                }
                var result = new Snapshot(files, jobs, events, startedNanos);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollback) {
                    failure.addSuppressed(rollback);
                }
                throw failure;
            }
        }
    }
}

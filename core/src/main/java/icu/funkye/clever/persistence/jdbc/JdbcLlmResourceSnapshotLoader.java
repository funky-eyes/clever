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

/** Captures file ownership, job bindings and event cursors in a validated background refresh. */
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

        boolean matchesRead(Snapshot next) {
            if (!files.equals(next.files)
                    || !events.equals(next.events)
                    || !jobs.keySet().equals(next.jobs.keySet())) return false;
            for (var job : jobs.values()) {
                var current = next.jobs.get(job.id());
                if (job.equals(current)) continue;
                // Video polling changes only the versioned public state. Verify every ownership
                // and routing field, and keep strict equality for jobs with dependent outputs.
                if (!"video".equals(job.kind()) || job.snapshot().terminal() || current.revision() <= job.revision())
                    return false;
                var advanced = new LlmJobStore.Entry(
                        job.id(),
                        job.kind(),
                        job.teamId(),
                        job.callerId(),
                        job.alias(),
                        job.modelId(),
                        job.providerId(),
                        job.providerVersion(),
                        job.providerModel(),
                        job.upstreamId(),
                        job.inputs(),
                        job.createdAt(),
                        current.revision(),
                        current.snapshot());
                if (!advanced.equals(current)) return false;
            }
            return true;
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
        return JdbcSnapshotRead.load(primary, connection -> read(connection, startedNanos), Snapshot::matchesRead);
    }

    private Snapshot read(Connection connection, long startedNanos) throws SQLException {
        var files = JdbcLlmFileStore.loadSnapshot(connection);
        List<LlmJobStore.Entry> entries = JdbcLlmJobStore.loadResourceSnapshot(connection);
        var jobs = new HashMap<String, LlmJobStore.Entry>();
        for (var entry : entries)
            if (jobs.put(entry.id(), entry) != null) throw new SQLException("Duplicate job binding");
        var events = new HashMap<String, Map<String, String>>();
        try (var statement =
                        connection.prepareStatement("SELECT job_id,public_id,native_id FROM clever_llm_job_event");
                var rows = statement.executeQuery()) {
            while (rows.next()) {
                String job = rows.getString(1);
                if (!jobs.containsKey(job)) continue;
                var previous = events.computeIfAbsent(job, ignored -> new HashMap<>())
                        .put(rows.getString(2), rows.getString(3));
                if (previous != null) throw new SQLException("Duplicate event cursor");
            }
        }
        return new Snapshot(files, jobs, events, startedNanos);
    }
}

package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmFileStore;
import icu.funkye.clever.llm.LlmJobStore;
import icu.funkye.clever.llm.LlmUsageObjectEvents;
import icu.funkye.clever.persistence.StableKeyHash;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;

public final class JdbcLlmJobStore implements LlmJobStore {
    private final DataSource db;
    private final LlmUsageObjectEvents objectEvents;

    public JdbcLlmJobStore(DataSource db) {
        this(db, new LlmUsageObjectEvents());
    }

    public JdbcLlmJobStore(DataSource db, LlmUsageObjectEvents objectEvents) {
        this.db = db;
        this.objectEvents = java.util.Objects.requireNonNull(objectEvents);
    }

    boolean usesDataSource(DataSource candidate) {
        return db == candidate;
    }

    static List<Entry> loadVideoSnapshot(Connection connection) throws SQLException {
        try (var statement =
                connection.prepareStatement(withInputs("SELECT j.* FROM clever_llm_job j WHERE j.kind='video'"))) {
            return read(statement);
        }
    }

    static List<Entry> loadResourceSnapshot(Connection connection) throws SQLException {
        try (var statement = connection.prepareStatement(withInputs("SELECT j.* FROM clever_llm_job j"))) {
            return read(statement);
        }
    }

    @Override
    public boolean hasVideoBinding(String providerId, String upstreamId) throws SQLException {
        try (var connection = db.getConnection();
                var statement = connection.prepareStatement(
                        "SELECT id FROM clever_llm_job WHERE provider_id=? AND kind='video' AND upstream_id_hash=?")) {
            statement.setString(1, providerId);
            statement.setString(2, StableKeyHash.sha256(upstreamId));
            try (var rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    @Override
    public boolean hasJobBinding(String kind, String providerId, String upstreamId) throws SQLException {
        try (var connection = db.getConnection();
                var statement = connection.prepareStatement(
                        "SELECT id FROM clever_llm_job WHERE provider_id=? AND kind=? AND upstream_id_hash=?")) {
            statement.setString(1, providerId);
            statement.setString(2, kind);
            statement.setString(3, StableKeyHash.sha256(upstreamId));
            try (var rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    @Override
    public void insert(Entry job, List<LlmFileStore.Entry> outputs) throws SQLException {
        try (var c = db.getConnection()) {
            c.setAutoCommit(false);
            try (var s = c.prepareStatement(
                            """
                    INSERT INTO clever_llm_job (id,kind,team_id,caller_id,alias_name,model_id,provider_id,provider_version,
                      provider_model,upstream_id,upstream_id_hash,created_at,revision,public_snapshot,job_status,terminal,
                      input_tokens,output_tokens,trained_tokens,trained_model)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,0,?,?,?,?,?,?,?)
                    """);
                    var input = c.prepareStatement(
                            """
                            INSERT INTO clever_llm_job_input (job_id,field_name,public_id,upstream_id,alias_name,model_id)
                            VALUES (?,?,?,?,?,?)
                            """)) {
                s.setString(1, job.id());
                s.setString(2, job.kind());
                s.setString(3, job.teamId());
                s.setString(4, job.callerId());
                s.setString(5, job.alias());
                s.setString(6, job.modelId());
                s.setString(7, job.providerId());
                s.setLong(8, job.providerVersion());
                s.setString(9, job.providerModel());
                s.setString(10, job.upstreamId());
                s.setString(11, StableKeyHash.sha256(job.upstreamId()));
                s.setLong(12, job.createdAt());
                bindSnapshot(s, 13, job.snapshot());
                s.executeUpdate();
                for (var item : job.inputs().entrySet()) {
                    input.setString(1, job.id());
                    input.setString(2, item.getKey());
                    input.setString(3, item.getValue().publicId());
                    input.setString(4, item.getValue().upstreamId());
                    input.setString(5, item.getValue().alias());
                    input.setString(6, item.getValue().modelId());
                    input.addBatch();
                }
                input.executeBatch();
                bindOutputs(c, job, outputs);
                c.commit();
            } catch (SQLException | RuntimeException failure) {
                c.rollback();
                throw failure;
            }
        }
        objectEvents.jobTerminal(job.kind(), job.snapshot());
    }

    private static void bindOutputs(Connection c, Entry job, List<LlmFileStore.Entry> outputs) throws SQLException {
        for (var file : outputs) {
            if (!file.teamId().equals(job.teamId())
                    || !file.providerId().equals(job.providerId())
                    || file.providerVersion() != job.providerVersion()
                    || job.inputs().values().stream()
                            .noneMatch(input -> input.modelId().equals(file.modelId())
                                    && input.alias().equals(file.alias())))
                throw new SQLException("Generated file does not match job ownership");
            JdbcLlmFileStore.bindGenerated(c, job.id(), file);
        }
    }

    private static void bindSnapshot(PreparedStatement s, int start, Snapshot snapshot) throws SQLException {
        s.setString(start++, snapshot.json());
        s.setString(start++, snapshot.status());
        s.setBoolean(start++, snapshot.terminal());
        s.setObject(start++, snapshot.inputTokens(), Types.BIGINT);
        s.setObject(start++, snapshot.outputTokens(), Types.BIGINT);
        s.setObject(start++, snapshot.trainedTokens(), Types.BIGINT);
        s.setString(start, snapshot.trainedModel());
    }

    @Override
    public Entry update(Entry observed, Snapshot value, List<LlmFileStore.Entry> outputs) throws SQLException {
        boolean changed;
        Entry winner;
        try (var c = db.getConnection()) {
            c.setAutoCommit(false);
            try (var s = c.prepareStatement(
                    """
                    UPDATE clever_llm_job SET public_snapshot=?,job_status=?,terminal=?,input_tokens=?,output_tokens=?,
                      trained_tokens=?,trained_model=?,revision=revision+1
                    WHERE id=? AND team_id=? AND kind=? AND terminal=FALSE
                    """
                            + (value.terminal() ? "" : " AND revision=?"))) {
                bindSnapshot(s, 1, value);
                s.setString(8, observed.id());
                s.setString(9, observed.teamId());
                s.setString(10, observed.kind());
                if (!value.terminal()) s.setLong(11, observed.revision());
                changed = s.executeUpdate() == 1;
                if (changed) bindOutputs(c, observed, outputs);
                winner = findBound(c, observed.teamId(), observed.kind(), observed.id())
                        .orElseThrow();
                c.commit();
            } catch (SQLException | RuntimeException failure) {
                c.rollback();
                throw failure;
            }
        }
        // A stale poll also returns the committed winner. Only the writer that changed the row may notify.
        if (changed) objectEvents.jobTerminal(winner.kind(), winner.snapshot());
        return winner;
    }

    @Override
    public boolean knowsOutput(String teamId, String jobId, String publicId, String upstreamId) throws SQLException {
        try (var c = db.getConnection();
                var s = c.prepareStatement(
                        "SELECT team_id,source_job_id,id,upstream_id FROM clever_llm_file WHERE id=? AND team_id=? AND source_job_id=?")) {
            s.setString(1, publicId);
            s.setString(2, teamId);
            s.setString(3, jobId);
            try (var row = s.executeQuery()) {
                return row.next()
                        && teamId.equals(row.getString(1))
                        && jobId.equals(row.getString(2))
                        && publicId.equals(row.getString(3))
                        && upstreamId.equals(row.getString(4));
            }
        }
    }

    @Override
    public void rememberEvents(String teamId, String jobId, Map<String, String> publicToNative) throws SQLException {
        if (publicToNative.size() > 100) throw new IllegalArgumentException("Too many job events");
        if (publicToNative.isEmpty()) return;
        try (var c = db.getConnection()) {
            c.setAutoCommit(false);
            // Serialize event registration for one job so readers on other replicas see the same cursors.
            try (var lock = c.prepareStatement(
                    "SELECT id,team_id FROM clever_llm_job WHERE id=? AND team_id=? AND kind='fine_tuning' FOR UPDATE")) {
                lock.setString(1, jobId);
                lock.setString(2, teamId);
                try (var row = lock.executeQuery()) {
                    if (!row.next() || !jobId.equals(row.getString(1)) || !teamId.equals(row.getString(2)))
                        throw new NoSuchElementException();
                }
                var missing = new HashMap<>(publicToNative);
                String slots = String.join(",", Collections.nCopies(publicToNative.size(), "?"));
                try (var existing = c.prepareStatement(
                        "SELECT public_id,native_id FROM clever_llm_job_event WHERE job_id=? AND public_id IN (" + slots
                                + ")")) {
                    existing.setString(1, jobId);
                    int index = 2;
                    for (var id : publicToNative.keySet()) existing.setString(index++, id);
                    try (var rows = existing.executeQuery()) {
                        while (rows.next()) {
                            String expected = missing.remove(rows.getString(1));
                            if (!rows.getString(2).equals(expected))
                                throw new SQLException("Conflicting job event binding");
                        }
                    }
                }
                if (!missing.isEmpty()) {
                    try (var insert = c.prepareStatement(
                            "INSERT INTO clever_llm_job_event(job_id,public_id,native_id) VALUES(?,?,?)")) {
                        for (var event : missing.entrySet()) {
                            insert.setString(1, jobId);
                            insert.setString(2, event.getKey());
                            insert.setString(3, event.getValue());
                            insert.addBatch();
                        }
                        insert.executeBatch();
                    }
                }
                c.commit();
            } catch (SQLException | RuntimeException failure) {
                c.rollback();
                throw failure;
            }
        }
    }

    @Override
    public Optional<String> eventCursor(String teamId, String jobId, String publicId) throws SQLException {
        try (var c = db.getConnection();
                var s = c.prepareStatement(
                        """
                SELECT j.team_id,j.id,e.public_id,e.native_id FROM clever_llm_job j
                JOIN clever_llm_job_event e ON e.job_id=j.id WHERE j.team_id=? AND j.id=? AND j.kind='fine_tuning' AND e.public_id=?
                """)) {
            s.setString(1, teamId);
            s.setString(2, jobId);
            s.setString(3, publicId);
            try (var r = s.executeQuery()) {
                if (r.next()
                        && teamId.equals(r.getString(1))
                        && jobId.equals(r.getString(2))
                        && publicId.equals(r.getString(3))) return Optional.of(r.getString(4));
                return Optional.empty();
            }
        }
    }

    @Override
    public Optional<Entry> findBound(String teamId, String kind, String id) throws SQLException {
        try (var c = db.getConnection()) {
            return findBound(c, teamId, kind, id);
        }
    }

    private static Optional<Entry> findBound(Connection c, String teamId, String kind, String id) throws SQLException {
        try (var s = c.prepareStatement(
                withInputs("SELECT j.* FROM clever_llm_job j WHERE j.team_id=? AND j.kind=? AND j.id=?"))) {
            s.setString(1, teamId);
            s.setString(2, kind);
            s.setString(3, id);
            return read(s).stream()
                    .filter(j -> j.id().equals(id)
                            && j.teamId().equals(teamId)
                            && j.kind().equals(kind))
                    .findFirst();
        }
    }

    private static String withInputs(String jobs) {
        return "SELECT j.*, i.field_name, i.public_id, i.upstream_id AS file_native, i.alias_name AS file_alias, "
                + "i.model_id AS file_model FROM (" + jobs + ") j LEFT JOIN clever_llm_job_input i ON i.job_id=j.id "
                + "WHERE (i.job_id IS NOT NULL OR j.kind='video') "
                + "ORDER BY j.created_at DESC,j.id DESC";
    }

    static String visible(Connection c, boolean fileOrigin) throws SQLException {
        String scope = fileOrigin ? "j.id=f.source_job_id AND j.team_id=f.team_id" : "j.team_id=? AND j.kind=?";
        boolean mysql = "MySQL".equals(c.getMetaData().getDatabaseProductName());
        // All grants, including those of the source files, are applied before resolving the cursor and page size.
        return """
                SELECT j.* FROM clever_llm_job j
                JOIN clever_llm_model m ON m.team_id=j.team_id AND m.id=j.model_id
                LEFT JOIN clever_llm_model s ON s.id=m.catalog_model_id
                JOIN clever_llm_provider p ON p.team_id=COALESCE(s.team_id,m.team_id)
                  AND p.id=COALESCE(s.provider_id,m.provider_id) AND p.id=j.provider_id AND p.version=j.provider_version
                JOIN clever_llm_token_model g ON g.team_id=m.team_id AND g.model_id=m.id
                JOIN clever_api_token t ON t.jti=g.token_id
                WHERE %s AND g.token_id=? AND t.revoked_at IS NULL AND t.suspended=FALSE AND t.expires_at>?
                  AND m.enabled=TRUE AND (s.id IS NULL OR s.enabled=TRUE) AND p.enabled=TRUE AND p.secret_enc IS NOT NULL
                  AND ((j.kind='video' AND p.adapter IN ('zhipuai','runwayml','alibaba','volcengine'))
                    OR (j.kind<>'video' AND p.adapter IN ('openai','azure-openai')))
                  AND COALESCE(s.capability,m.capability)=j.kind AND
                """
                        .formatted(scope)
                + exact(mysql, "m.name", "j.alias_name") + " AND "
                + exact(mysql, "COALESCE(s.provider_model,m.provider_model)", "j.provider_model") + " "
                + """
                  AND NOT EXISTS (
                    SELECT 1 FROM clever_llm_job_input i WHERE i.job_id=j.id AND NOT EXISTS (
                      SELECT 1 FROM clever_llm_model f
                      LEFT JOIN clever_llm_model fs ON fs.id=f.catalog_model_id
                      JOIN clever_llm_token_model fg ON fg.team_id=f.team_id AND fg.model_id=f.id
                      WHERE fg.token_id=g.token_id AND f.id=i.model_id AND f.team_id=j.team_id AND f.enabled=TRUE
                        AND (fs.id IS NULL OR fs.enabled=TRUE) AND COALESCE(fs.capability,f.capability)='files'
                        AND COALESCE(fs.provider_id,f.provider_id)=p.id AND
                  """
                + exact(mysql, "f.name", "i.alias_name") + "))";
    }

    private static String exact(boolean mysql, String left, String right) {
        return mysql ? "CAST(" + left + " AS BINARY)=CAST(" + right + " AS BINARY)" : left + "=" + right;
    }

    @Override
    public Optional<Entry> find(String teamId, String callerId, String kind, String id) throws SQLException {
        try (var c = db.getConnection()) {
            return findVisible(c, visible(c, false), teamId, callerId, kind, id);
        }
    }

    private static Optional<Entry> findVisible(
            Connection c, String visible, String teamId, String callerId, String kind, String id) throws SQLException {
        try (var s = c.prepareStatement(withInputs(visible + " AND j.id=?"))) {
            bindVisible(s, teamId, callerId, kind);
            s.setString(5, id);
            return read(s).stream()
                    .filter(j -> j.id().equals(id)
                            && j.teamId().equals(teamId)
                            && j.kind().equals(kind))
                    .findFirst();
        }
    }

    @Override
    public Page list(String teamId, String callerId, String kind, String after, int limit) throws SQLException {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("Invalid job page size");
        try (var c = db.getConnection()) {
            String visible = visible(c, false);
            Entry cursor = after == null
                    ? null
                    : findVisible(c, visible, teamId, callerId, kind, after).orElseThrow();
            String boundary = cursor == null ? "" : " AND (j.created_at<? OR (j.created_at=? AND j.id<?))";
            try (var s = c.prepareStatement(
                    withInputs(visible + boundary + " ORDER BY j.created_at DESC,j.id DESC LIMIT ?"))) {
                bindVisible(s, teamId, callerId, kind);
                int next = 5;
                if (cursor != null) {
                    s.setLong(next++, cursor.createdAt());
                    s.setLong(next++, cursor.createdAt());
                    s.setString(next++, cursor.id());
                }
                s.setInt(next, limit + 1);
                var entries = read(s);
                boolean more = entries.size() > limit;
                return new Page(more ? entries.subList(0, limit) : entries, more);
            }
        }
    }

    private static void bindVisible(PreparedStatement s, String teamId, String callerId, String kind)
            throws SQLException {
        s.setString(1, teamId);
        s.setString(2, kind);
        s.setString(3, callerId);
        s.setLong(4, Instant.now().getEpochSecond());
    }

    private static List<Entry> read(PreparedStatement s) throws SQLException {
        var jobs = new LinkedHashMap<String, Entry>();
        var inputs = new LinkedHashMap<String, Input>();
        try (var row = s.executeQuery()) {
            while (row.next()) {
                String id = row.getString("id");
                if (!jobs.containsKey(id)) inputs.clear();
                String field = row.getString("field_name");
                if (field != null)
                    inputs.put(
                            field,
                            new Input(
                                    row.getString("public_id"),
                                    row.getString("file_native"),
                                    row.getString("file_alias"),
                                    row.getString("file_model")));
                var snapshot = new Snapshot(
                        row.getString("public_snapshot"),
                        row.getString("job_status"),
                        row.getBoolean("terminal"),
                        row.getObject("input_tokens", Long.class),
                        row.getObject("output_tokens", Long.class),
                        row.getObject("trained_tokens", Long.class),
                        row.getString("trained_model"));
                jobs.put(
                        id,
                        new Entry(
                                id,
                                row.getString("kind"),
                                row.getString("team_id"),
                                row.getString("caller_id"),
                                row.getString("alias_name"),
                                row.getString("model_id"),
                                row.getString("provider_id"),
                                row.getLong("provider_version"),
                                row.getString("provider_model"),
                                row.getString("upstream_id"),
                                inputs,
                                row.getLong("created_at"),
                                row.getLong("revision"),
                                snapshot));
            }
        }
        return List.copyOf(jobs.values());
    }
}

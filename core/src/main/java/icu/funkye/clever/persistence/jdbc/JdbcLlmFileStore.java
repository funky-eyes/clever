package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmFileStore;
import icu.funkye.clever.persistence.StableKeyHash;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.NoSuchElementException;
import java.util.Optional;

public final class JdbcLlmFileStore implements LlmFileStore {
    private static final String COLUMNS =
            """
            SELECT f.id,f.team_id,f.alias_name,f.model_id,f.provider_id,f.provider_version,
                   f.upstream_id,f.filename,f.purpose,f.size_bytes,f.created_at,f.file_status,f.expires_at FROM clever_llm_file f
            """;
    private static final String VISIBLE = COLUMNS
            + """
             JOIN clever_llm_model m ON m.team_id=f.team_id AND m.id=f.model_id
             LEFT JOIN clever_llm_model s ON s.id=m.catalog_model_id
             JOIN clever_llm_provider p ON p.team_id=COALESCE(s.team_id,m.team_id)
                AND p.id=COALESCE(s.provider_id,m.provider_id) AND p.id=f.provider_id AND p.version=f.provider_version
             JOIN clever_llm_token_model g ON g.team_id=m.team_id AND g.model_id=m.id
             JOIN clever_api_token t ON t.jti=g.token_id
             WHERE f.team_id=? AND g.token_id=? AND t.revoked_at IS NULL AND t.suspended=FALSE AND t.expires_at>?
               AND (f.expires_at IS NULL OR f.expires_at>?)
               AND m.enabled=TRUE AND (s.id IS NULL OR s.enabled=TRUE) AND p.enabled=TRUE AND p.secret_enc IS NOT NULL
               AND p.adapter='openai' AND COALESCE(s.capability,m.capability)='files'
            """;
    private final DataSource db;

    public JdbcLlmFileStore(DataSource db) {
        this.db = db;
    }

    @Override
    public void insert(Entry file) throws SQLException {
        try (var c = db.getConnection();
                var s = c.prepareStatement(
                        """
                        INSERT INTO clever_llm_file
                        (id,team_id,alias_name,model_id,provider_id,provider_version,upstream_id,filename,purpose,
                         size_bytes,created_at,file_status,expires_at,upstream_id_hash) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """)) {
            s.setString(1, file.id());
            s.setString(2, file.teamId());
            s.setString(3, file.alias());
            s.setString(4, file.modelId());
            s.setString(5, file.providerId());
            s.setLong(6, file.providerVersion());
            s.setString(7, file.upstreamId());
            s.setString(8, file.filename());
            s.setString(9, file.purpose());
            s.setLong(10, file.bytes());
            s.setLong(11, file.createdAt());
            s.setString(12, file.status());
            s.setObject(13, file.expiresAt(), java.sql.Types.BIGINT);
            s.setString(14, StableKeyHash.sha256(file.upstreamId()));
            s.executeUpdate();
        }
    }

    @Override
    public Optional<Entry> find(String teamId, String id) throws SQLException {
        try (var c = db.getConnection();
                var s = c.prepareStatement(COLUMNS + " WHERE f.team_id=? AND f.id=?")) {
            s.setString(1, teamId);
            s.setString(2, id);
            try (var rows = s.executeQuery()) {
                if (!rows.next()) return Optional.empty();
                var file = read(rows);
                return id.equals(file.id()) && teamId.equals(file.teamId()) ? Optional.of(file) : Optional.empty();
            }
        }
    }

    @Override
    public Page list(String teamId, String callerId, String purpose, String after, boolean ascending, int limit)
            throws SQLException {
        if (limit < 1 || limit > 10_000) throw new IllegalArgumentException("Invalid file page size");
        String direction = ascending ? " ASC" : " DESC";
        String compare = ascending ? ">" : "<";
        try (var c = db.getConnection()) {
            // MySQL normally compares VARCHAR values without distinguishing case.
            String sameAlias = "MySQL".equals(c.getMetaData().getDatabaseProductName())
                    ? " AND CAST(m.name AS BINARY)=CAST(f.alias_name AS BINARY)"
                    : " AND m.name=f.alias_name";
            String visible = VISIBLE + sameAlias + (purpose == null ? "" : " AND f.purpose=?");
            Entry cursor = after == null ? null : cursor(c, visible, teamId, callerId, purpose, after);
            String boundary = cursor == null
                    ? ""
                    : " AND (f.created_at" + compare + "? OR (f.created_at=? AND f.id" + compare + "?))";
            try (var page = c.prepareStatement(
                    visible + boundary + " ORDER BY f.created_at" + direction + ",f.id" + direction + " LIMIT ?")) {
                int next = bindVisible(page, teamId, callerId, purpose);
                if (cursor != null) {
                    page.setLong(next++, cursor.createdAt());
                    page.setLong(next++, cursor.createdAt());
                    page.setString(next++, cursor.id());
                }
                page.setInt(next, limit + 1);
                var data = new ArrayList<Entry>();
                try (var rows = page.executeQuery()) {
                    while (rows.next()) {
                        if (data.size() == limit) return new Page(data, true);
                        data.add(read(rows));
                    }
                }
                return new Page(data, false);
            }
        }
    }

    private static Entry cursor(Connection c, String visible, String teamId, String callerId, String purpose, String id)
            throws SQLException {
        try (var s = c.prepareStatement(visible + " AND f.id=?")) {
            s.setString(bindVisible(s, teamId, callerId, purpose), id);
            try (var rows = s.executeQuery()) {
                if (!rows.next()) throw new NoSuchElementException();
                var file = read(rows);
                if (!id.equals(file.id())) throw new NoSuchElementException();
                return file;
            }
        }
    }

    private static int bindVisible(PreparedStatement s, String teamId, String callerId, String purpose)
            throws SQLException {
        s.setString(1, teamId);
        s.setString(2, callerId);
        long now = Instant.now().getEpochSecond();
        s.setLong(3, now);
        s.setLong(4, now);
        if (purpose == null) return 5;
        s.setString(5, purpose);
        return 6;
    }

    private static Entry read(ResultSet rows) throws SQLException {
        return new Entry(
                rows.getString(1),
                rows.getString(2),
                rows.getString(3),
                rows.getString(4),
                rows.getString(5),
                rows.getLong(6),
                rows.getString(7),
                rows.getString(8),
                rows.getString(9),
                rows.getLong(10),
                rows.getLong(11),
                rows.getString(12),
                rows.getObject(13, Long.class));
    }

    @Override
    public boolean remove(String teamId, String id) throws SQLException {
        try (var c = db.getConnection();
                var s = c.prepareStatement("DELETE FROM clever_llm_file WHERE team_id=? AND id=?")) {
            s.setString(1, teamId);
            s.setString(2, id);
            return s.executeUpdate() == 1;
        }
    }
}

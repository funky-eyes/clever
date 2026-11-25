package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.WorkloadKind;
import icu.funkye.clever.auth.WorkloadRecord;
import icu.funkye.clever.auth.WorkloadStore;
import icu.funkye.clever.persistence.StableKeyHash;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/** Portable JDBC implementation of the authoritative workload/agent catalog. */
public final class JdbcWorkloadStore implements WorkloadStore {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final TypeReference<Set<String>> STRING_SET = new TypeReference<>() {};
    private final DataSource dataSource;

    public JdbcWorkloadStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    boolean usesDataSource(DataSource candidate) {
        return dataSource == candidate;
    }

    @Override
    public WorkloadRecord create(WorkloadRecord record) throws Exception {
        String sql =
                "INSERT INTO clever_workload (id,kind,name,name_hash,permissions_json,teams_json,servers_json,enabled,created_by,created_at,updated_at,version) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)";
        try (Connection c = dataSource.getConnection()) {
            boolean autoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                bindMutable(ps, record, 1);
                ps.setString(9, record.createdBy());
                ps.setLong(10, record.createdAt());
                ps.setLong(11, record.updatedAt());
                ps.setLong(12, record.version());
                ps.executeUpdate();
                replaceServerReferences(c, record.id(), record.serverIds());
                c.commit();
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcWorkloadStore.java:54", e);
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(autoCommit);
            }
        }
        return record;
    }

    @Override
    public Optional<WorkloadRecord> get(String id) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT * FROM clever_workload WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    @Override
    public Optional<WorkloadRecord> findByName(String name) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT * FROM clever_workload WHERE name_hash=?")) {
            ps.setString(1, nameHash(name));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    @Override
    public List<WorkloadRecord> list(boolean includeDisabled) throws Exception {
        String sql = includeDisabled
                ? "SELECT * FROM clever_workload ORDER BY name,id"
                : "SELECT * FROM clever_workload WHERE enabled=TRUE ORDER BY name,id";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql);
                ResultSet rs = ps.executeQuery()) {
            List<WorkloadRecord> result = new ArrayList<>();
            while (rs.next()) result.add(read(rs));
            return List.copyOf(result);
        }
    }

    @Override
    public WorkloadRecord update(WorkloadRecord record, long expectedVersion) throws Exception {
        String sql =
                "UPDATE clever_workload SET kind=?,name=?,name_hash=?,permissions_json=?,teams_json=?,servers_json=?,enabled=?,updated_at=?,version=version+1 WHERE id=? AND version=?";
        try (Connection c = dataSource.getConnection()) {
            boolean autoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setString(1, record.kind().name());
                ps.setString(2, record.name());
                ps.setString(3, nameHash(record.name()));
                ps.setString(4, JSON.writeValueAsString(record.permissions()));
                if (record.teams() == null) ps.setNull(5, Types.VARCHAR);
                else ps.setString(5, JSON.writeValueAsString(record.teams()));
                if (record.serverIds() == null) ps.setNull(6, Types.VARCHAR);
                else ps.setString(6, JSON.writeValueAsString(record.serverIds()));
                ps.setBoolean(7, record.enabled());
                ps.setLong(8, record.updatedAt());
                ps.setString(9, record.id());
                ps.setLong(10, expectedVersion);
                if (ps.executeUpdate() != 1) {
                    throw new IllegalStateException("workload version conflict or missing record");
                }
                replaceServerReferences(c, record.id(), record.serverIds());
                c.commit();
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcWorkloadStore.java:127", e);
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(autoCommit);
            }
        }
        return get(record.id()).orElseThrow(() -> new IllegalStateException("workload disappeared after update"));
    }

    @Override
    public boolean delete(String id) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("DELETE FROM clever_workload WHERE id=?")) {
            ps.setString(1, id);
            return ps.executeUpdate() == 1;
        }
    }

    @Override
    public void validateServerScope(Set<String> serverIds) throws Exception {
        if (serverIds == null || serverIds.isEmpty()) return;
        List<String> ordered = serverIds.stream().sorted().toList();
        String placeholders = String.join(",", java.util.Collections.nCopies(ordered.size(), "?"));
        String sql = "SELECT id FROM clever_server WHERE id IN (" + placeholders + ")";
        HashSet<String> found = new HashSet<>();
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < ordered.size(); i++) ps.setString(i + 1, ordered.get(i));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) found.add(rs.getString(1));
            }
        }
        for (String serverId : ordered) {
            if (!found.contains(serverId)) throw new IllegalArgumentException("Unknown Virtual Server: " + serverId);
        }
    }

    @Override
    public boolean referencesServer(String serverId) throws Exception {
        if (serverId == null || serverId.isBlank()) return false;
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT 1 FROM clever_workload_server WHERE server_id=?")) {
            ps.setString(1, serverId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static void replaceServerReferences(Connection c, String workloadId, Set<String> serverIds)
            throws Exception {
        try (PreparedStatement delete = c.prepareStatement("DELETE FROM clever_workload_server WHERE workload_id=?")) {
            delete.setString(1, workloadId);
            delete.executeUpdate();
        }
        if (serverIds == null || serverIds.isEmpty()) return;
        try (PreparedStatement insert =
                c.prepareStatement("INSERT INTO clever_workload_server(workload_id,server_id) VALUES (?,?)")) {
            for (String serverId : serverIds.stream().sorted().toList()) {
                insert.setString(1, workloadId);
                insert.setString(2, serverId);
                insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    private static int bindMutable(PreparedStatement ps, WorkloadRecord record, int start) throws Exception {
        int i = start;
        ps.setString(i++, record.id());
        ps.setString(i++, record.kind().name());
        ps.setString(i++, record.name());
        ps.setString(i++, nameHash(record.name()));
        ps.setString(i++, JSON.writeValueAsString(record.permissions()));
        if (record.teams() == null) ps.setNull(i++, Types.VARCHAR);
        else ps.setString(i++, JSON.writeValueAsString(record.teams()));
        if (record.serverIds() == null) ps.setNull(i++, Types.VARCHAR);
        else ps.setString(i++, JSON.writeValueAsString(record.serverIds()));
        ps.setBoolean(i++, record.enabled());
        return i;
    }

    static WorkloadRecord read(ResultSet rs) throws Exception {
        String teamsJson = rs.getString("teams_json");
        Set<String> teams = teamsJson == null ? null : JSON.readValue(teamsJson, STRING_SET);
        String serversJson = rs.getString("servers_json");
        Set<String> serverIds = serversJson == null ? null : JSON.readValue(serversJson, STRING_SET);
        return new WorkloadRecord(
                rs.getString("id"),
                WorkloadKind.valueOf(rs.getString("kind")),
                rs.getString("name"),
                JSON.readValue(rs.getString("permissions_json"), STRING_SET),
                teams,
                serverIds,
                rs.getBoolean("enabled"),
                rs.getString("created_by"),
                rs.getLong("created_at"),
                rs.getLong("updated_at"),
                rs.getLong("version"));
    }

    private static String nameHash(String name) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("workload name is required");
        return StableKeyHash.sha256(name.trim().toLowerCase(Locale.ROOT));
    }
}

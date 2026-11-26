package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.plugins.PluginMode;
import icu.funkye.clever.plugins.ToolPluginBindingStore;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Portable JDBC implementation with transactional upsert and stale-tool pruning semantics. */
public final class JdbcToolPluginBindingStore implements ToolPluginBindingStore {
    private static final Pattern REFERENCE = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_.-]*$");
    private final DataSource dataSource;

    boolean usesDataSource(DataSource expected) {
        return dataSource == expected;
    }

    public JdbcToolPluginBindingStore(DataSource dataSource) {
        this.dataSource = java.util.Objects.requireNonNull(dataSource, "dataSource");
    }

    @Override
    public List<Binding> upsert(List<Seed> rawSeeds, List<PruneScope> rawPruneScopes, String rawActor)
            throws Exception {
        List<Seed> seeds = normalizeSeeds(rawSeeds);
        List<PruneScope> pruneScopes = normalizePruneScopes(rawPruneScopes);
        String actor = required(rawActor, "actor", 255);
        if (seeds.size() > 10_000)
            throw new IllegalArgumentException("at most 10000 plugin bindings may be upserted at once");

        try (Connection connection = dataSource.getConnection()) {
            boolean oldAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                for (PruneScope scope : pruneScopes) prune(connection, scope);
                List<Binding> saved = new ArrayList<>(seeds.size());
                for (Seed seed : seeds) saved.add(upsertOne(connection, seed, actor));
                connection.commit();
                return List.copyOf(saved);
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcToolPluginBindingStore.java:51", e);
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(oldAutoCommit);
            }
        }
    }

    @Override
    public List<Binding> list(String rawTeamId, String rawReference) throws Exception {
        String teamId = optional(rawTeamId, "team id", 128);
        String reference = normalizeReference(rawReference);
        StringBuilder sql = new StringBuilder(
                "SELECT id,team_id,tool_name,plugin_id,mode,priority,config_json,binding_reference_id,created_at,created_by,updated_at,updated_by,version FROM clever_tool_plugin_binding WHERE 1=1");
        List<String> args = new ArrayList<>();
        if (teamId != null) {
            sql.append(" AND team_id=?");
            args.add(teamId);
        }
        if (reference != null) {
            sql.append(" AND binding_reference_id=?");
            args.add(reference);
        }
        sql.append(" ORDER BY team_id,priority,tool_name,plugin_id,id");
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            for (int i = 0; i < args.size(); i++) statement.setString(i + 1, args.get(i));
            try (ResultSet rows = statement.executeQuery()) {
                return readAll(rows);
            }
        }
    }

    @Override
    public List<Binding> resolve(Set<String> rawTeamIds, String rawToolName) throws Exception {
        String toolName = required(rawToolName, "tool name", 512);
        LinkedHashSet<String> teams = new LinkedHashSet<>();
        if (rawTeamIds != null) {
            for (String value : rawTeamIds) teams.add(required(value, "team id", 128));
        }
        if (teams.isEmpty()) return List.of();
        if (teams.size() > 256)
            throw new IllegalArgumentException("at most 256 teams may participate in plugin binding resolution");

        String placeholders = String.join(",", java.util.Collections.nCopies(teams.size(), "?"));
        String sql =
                "SELECT id,team_id,tool_name,plugin_id,mode,priority,config_json,binding_reference_id,created_at,created_by,updated_at,updated_by,version "
                        + "FROM clever_tool_plugin_binding WHERE team_id IN (" + placeholders + ") "
                        + "AND (tool_name=? OR tool_name='*') ORDER BY priority, CASE WHEN tool_name=? THEN 0 ELSE 1 END, plugin_id,id";
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            int index = 1;
            for (String team : teams) statement.setString(index++, team);
            statement.setString(index++, toolName);
            statement.setString(index, toolName);
            try (ResultSet rows = statement.executeQuery()) {
                return readAll(rows);
            }
        }
    }

    @Override
    public Optional<Binding> deleteById(String rawId) throws Exception {
        String id = required(rawId, "binding id", 64);
        try (Connection connection = dataSource.getConnection()) {
            boolean oldAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                Binding current = readById(connection, id, true);
                if (current == null) {
                    connection.commit();
                    return Optional.empty();
                }
                try (PreparedStatement statement =
                        connection.prepareStatement("DELETE FROM clever_tool_plugin_binding WHERE id=?")) {
                    statement.setString(1, id);
                    statement.executeUpdate();
                }
                connection.commit();
                return Optional.of(current);
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcToolPluginBindingStore.java:134", e);
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(oldAutoCommit);
            }
        }
    }

    @Override
    public List<Binding> deleteByReference(String rawReference) throws Exception {
        String reference = normalizeReference(rawReference);
        if (reference == null) throw new IllegalArgumentException("binding_reference_id is required");
        try (Connection connection = dataSource.getConnection()) {
            boolean oldAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                List<Binding> current = new ArrayList<>();
                try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT id,team_id,tool_name,plugin_id,mode,priority,config_json,binding_reference_id,created_at,created_by,updated_at,updated_by,version FROM clever_tool_plugin_binding WHERE binding_reference_id=? FOR UPDATE")) {
                    statement.setString(1, reference);
                    try (ResultSet rows = statement.executeQuery()) {
                        current.addAll(readAll(rows));
                    }
                }
                try (PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM clever_tool_plugin_binding WHERE binding_reference_id=?")) {
                    statement.setString(1, reference);
                    statement.executeUpdate();
                }
                connection.commit();
                return List.copyOf(current);
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcToolPluginBindingStore.java:168", e);
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(oldAutoCommit);
            }
        }
    }

    private static Binding upsertOne(Connection connection, Seed seed, String actor) throws SQLException {
        Binding current = readByIdentity(connection, seed.teamId(), seed.toolName(), seed.pluginId(), true);
        long now = System.currentTimeMillis();
        if (current == null) {
            Binding created = new Binding(
                    bindingId(seed.teamId(), seed.toolName(), seed.pluginId()),
                    seed.teamId(),
                    seed.toolName(),
                    seed.pluginId(),
                    seed.mode(),
                    seed.priority(),
                    seed.configJson(),
                    seed.bindingReferenceId(),
                    now,
                    actor,
                    now,
                    actor,
                    1L);
            try (PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO clever_tool_plugin_binding
                      (id,team_id,tool_name,plugin_id,mode,priority,config_json,binding_reference_id,
                       created_at,created_by,updated_at,updated_by,version)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """)) {
                bind(statement, created);
                statement.executeUpdate();
            }
            return created;
        }
        Binding updated = new Binding(
                current.id(),
                seed.teamId(),
                seed.toolName(),
                seed.pluginId(),
                seed.mode(),
                seed.priority(),
                seed.configJson(),
                seed.bindingReferenceId(),
                current.createdAt(),
                current.createdBy(),
                now,
                actor,
                current.version() + 1L);
        try (PreparedStatement statement = connection.prepareStatement(
                """
                UPDATE clever_tool_plugin_binding SET mode=?,priority=?,config_json=?,binding_reference_id=?,
                  updated_at=?,updated_by=?,version=? WHERE id=? AND version=?
                """)) {
            statement.setString(1, updated.mode().wireName());
            statement.setInt(2, updated.priority());
            statement.setString(3, updated.configJson());
            if (updated.bindingReferenceId() == null) statement.setNull(4, java.sql.Types.VARCHAR);
            else statement.setString(4, updated.bindingReferenceId());
            statement.setLong(5, updated.updatedAt());
            statement.setString(6, updated.updatedBy());
            statement.setLong(7, updated.version());
            statement.setString(8, updated.id());
            statement.setLong(9, current.version());
            if (statement.executeUpdate() != 1) throw new SQLException("plugin binding was modified concurrently");
        }
        return updated;
    }

    private static void prune(Connection connection, PruneScope scope) throws SQLException {
        List<String> stale = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT id,tool_name FROM clever_tool_plugin_binding WHERE team_id=? AND plugin_id=? AND binding_reference_id=? FOR UPDATE")) {
            statement.setString(1, scope.teamId());
            statement.setString(2, scope.pluginId());
            statement.setString(3, scope.bindingReferenceId());
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    if (!scope.retainedToolNames().contains(rows.getString("tool_name")))
                        stale.add(rows.getString("id"));
                }
            }
        }
        try (PreparedStatement statement =
                connection.prepareStatement("DELETE FROM clever_tool_plugin_binding WHERE id=?")) {
            for (String id : stale) {
                statement.setString(1, id);
                statement.addBatch();
            }
            if (!stale.isEmpty()) statement.executeBatch();
        }
    }

    private static String bindingId(String teamId, String toolName, String pluginId) {
        return StableKeyHash.composite(StableKeyHash.composite(teamId, toolName), pluginId);
    }

    private static Binding readByIdentity(
            Connection connection, String teamId, String toolName, String pluginId, boolean lock) throws SQLException {
        String sql =
                "SELECT id,team_id,tool_name,plugin_id,mode,priority,config_json,binding_reference_id,created_at,created_by,updated_at,updated_by,version "
                        + "FROM clever_tool_plugin_binding WHERE team_id=? AND tool_name=? AND plugin_id=?"
                        + (lock ? " FOR UPDATE" : "");
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, teamId);
            statement.setString(2, toolName);
            statement.setString(3, pluginId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? read(rows) : null;
            }
        }
    }

    private static Binding readById(Connection connection, String id, boolean lock) throws SQLException {
        String sql =
                "SELECT id,team_id,tool_name,plugin_id,mode,priority,config_json,binding_reference_id,created_at,created_by,updated_at,updated_by,version "
                        + "FROM clever_tool_plugin_binding WHERE id=?" + (lock ? " FOR UPDATE" : "");
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, id);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? read(rows) : null;
            }
        }
    }

    private static List<Binding> readAll(ResultSet rows) throws SQLException {
        List<Binding> out = new ArrayList<>();
        while (rows.next()) out.add(read(rows));
        return List.copyOf(out);
    }

    static Binding read(ResultSet row) throws SQLException {
        return new Binding(
                row.getString("id"),
                row.getString("team_id"),
                row.getString("tool_name"),
                row.getString("plugin_id"),
                PluginMode.parse(row.getString("mode")),
                row.getInt("priority"),
                row.getString("config_json"),
                row.getString("binding_reference_id"),
                row.getLong("created_at"),
                row.getString("created_by"),
                row.getLong("updated_at"),
                row.getString("updated_by"),
                row.getLong("version"));
    }

    private static void bind(PreparedStatement statement, Binding value) throws SQLException {
        statement.setString(1, value.id());
        statement.setString(2, value.teamId());
        statement.setString(3, value.toolName());
        statement.setString(4, value.pluginId());
        statement.setString(5, value.mode().wireName());
        statement.setInt(6, value.priority());
        statement.setString(7, value.configJson());
        if (value.bindingReferenceId() == null) statement.setNull(8, java.sql.Types.VARCHAR);
        else statement.setString(8, value.bindingReferenceId());
        statement.setLong(9, value.createdAt());
        statement.setString(10, value.createdBy());
        statement.setLong(11, value.updatedAt());
        statement.setString(12, value.updatedBy());
        statement.setLong(13, value.version());
    }

    private static List<Seed> normalizeSeeds(List<Seed> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        List<Seed> out = new ArrayList<>(raw.size());
        Set<String> identities = new java.util.HashSet<>();
        for (Seed seed : raw) {
            if (seed == null) throw new IllegalArgumentException("plugin binding seed must not be null");
            String team = required(seed.teamId(), "team id", 128);
            String tool = required(seed.toolName(), "tool name", 512);
            String plugin = required(seed.pluginId(), "plugin id", 255);
            PluginMode mode = seed.mode() == null ? PluginMode.ENFORCE : seed.mode();
            if (priority(seed.priority()) != seed.priority())
                throw new IllegalArgumentException("priority must be between 1 and 1000");
            String config = seed.configJson() == null || seed.configJson().isBlank() ? "{}" : seed.configJson();
            if (config.length() > 65_000) throw new IllegalArgumentException("plugin config exceeds 65000 characters");
            String reference = normalizeReference(seed.bindingReferenceId());
            String identity = team + '\u0000' + tool + '\u0000' + plugin.toLowerCase(Locale.ROOT);
            if (!identities.add(identity))
                throw new IllegalArgumentException("duplicate plugin binding in one upsert request");
            out.add(new Seed(team, tool, plugin, mode, seed.priority(), config, reference));
        }
        return List.copyOf(out);
    }

    private static List<PruneScope> normalizePruneScopes(List<PruneScope> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        List<PruneScope> out = new ArrayList<>();
        for (PruneScope scope : raw) {
            if (scope == null || scope.bindingReferenceId() == null) continue;
            LinkedHashSet<String> tools = new LinkedHashSet<>();
            for (String tool : scope.retainedToolNames()) tools.add(required(tool, "tool name", 512));
            out.add(new PruneScope(
                    required(scope.teamId(), "team id", 128),
                    required(scope.pluginId(), "plugin id", 255),
                    normalizeReference(scope.bindingReferenceId()),
                    tools));
        }
        return List.copyOf(out);
    }

    private static int priority(int value) {
        if (value < 1 || value > 1000) throw new IllegalArgumentException("priority must be between 1 and 1000");
        return value;
    }

    private static String normalizeReference(String value) {
        String normalized = optional(value, "binding_reference_id", 255);
        if (normalized == null) return null;
        if (!REFERENCE.matcher(normalized).matches())
            throw new IllegalArgumentException("invalid binding_reference_id");
        return normalized;
    }

    private static String required(String value, String field, int max) {
        String normalized = optional(value, field, max);
        if (normalized == null) throw new IllegalArgumentException(field + " is required");
        return normalized;
    }

    private static String optional(String value, String field, int max) {
        if (value == null || value.isBlank()) return null;
        String normalized = value.trim();
        if (normalized.length() > max) throw new IllegalArgumentException(field + " exceeds " + max + " characters");
        return normalized;
    }
}

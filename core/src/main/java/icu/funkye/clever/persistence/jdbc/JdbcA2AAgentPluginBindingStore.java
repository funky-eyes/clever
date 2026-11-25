package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.plugins.A2AAgentPluginBindingStore;
import icu.funkye.clever.plugins.PluginMode;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/** Portable JDBC A2A binding store with exact-over-wildcard resolution. */
public final class JdbcA2AAgentPluginBindingStore implements A2AAgentPluginBindingStore {
    private static final Pattern REFERENCE = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_.-]*$");
    private final DataSource dataSource;

    boolean usesDataSource(DataSource expected) {
        return dataSource == expected;
    }

    public JdbcA2AAgentPluginBindingStore(DataSource dataSource) {
        this.dataSource = java.util.Objects.requireNonNull(dataSource, "dataSource");
    }

    @Override
    public Binding upsert(Seed raw, String rawActor) throws Exception {
        Seed seed = normalize(raw);
        String actor = required(rawActor, "actor", 255);
        try (Connection connection = dataSource.getConnection()) {
            boolean oldAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                Binding current = readByIdentity(connection, seed.teamId(), seed.agentName(), seed.pluginId(), true);
                long now = System.currentTimeMillis();
                Binding saved;
                if (current == null) {
                    saved = new Binding(
                            bindingId(seed.teamId(), seed.agentName(), seed.pluginId()),
                            seed.teamId(),
                            seed.agentName(),
                            seed.pluginId(),
                            seed.mode(),
                            seed.priority(),
                            seed.configJson(),
                            seed.onError(),
                            seed.bindingReferenceId(),
                            now,
                            actor,
                            now,
                            actor,
                            1L);
                    try (PreparedStatement statement = connection.prepareStatement(
                            """
                            INSERT INTO clever_a2a_agent_plugin_binding
                              (id,team_id,agent_name,plugin_id,mode,priority,config_json,on_error,binding_reference_id,
                               created_at,created_by,updated_at,updated_by,version)
                            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                            """)) {
                        bind(statement, saved);
                        statement.executeUpdate();
                    }
                } else {
                    saved = new Binding(
                            current.id(),
                            seed.teamId(),
                            seed.agentName(),
                            seed.pluginId(),
                            seed.mode(),
                            seed.priority(),
                            seed.configJson(),
                            seed.onError(),
                            seed.bindingReferenceId(),
                            current.createdAt(),
                            current.createdBy(),
                            now,
                            actor,
                            current.version() + 1L);
                    try (PreparedStatement statement = connection.prepareStatement(
                            """
                            UPDATE clever_a2a_agent_plugin_binding SET mode=?,priority=?,config_json=?,on_error=?,
                              binding_reference_id=?,updated_at=?,updated_by=?,version=? WHERE id=? AND version=?
                            """)) {
                        statement.setString(1, saved.mode().wireName());
                        statement.setInt(2, saved.priority());
                        statement.setString(3, saved.configJson());
                        statement.setString(4, saved.onError());
                        nullable(statement, 5, saved.bindingReferenceId());
                        statement.setLong(6, saved.updatedAt());
                        statement.setString(7, saved.updatedBy());
                        statement.setLong(8, saved.version());
                        statement.setString(9, saved.id());
                        statement.setLong(10, current.version());
                        if (statement.executeUpdate() != 1)
                            throw new SQLException("A2A plugin binding was modified concurrently");
                    }
                }
                connection.commit();
                return saved;
            } catch (Exception failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcA2AAgentPluginBindingStore.java:106",
                        failure);
                connection.rollback();
                throw failure;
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
                "SELECT id,team_id,agent_name,plugin_id,mode,priority,config_json,on_error,binding_reference_id,created_at,created_by,updated_at,updated_by,version FROM clever_a2a_agent_plugin_binding WHERE 1=1");
        List<String> args = new ArrayList<>();
        if (teamId != null) {
            sql.append(" AND team_id=?");
            args.add(teamId);
        }
        if (reference != null) {
            sql.append(" AND binding_reference_id=?");
            args.add(reference);
        }
        sql.append(" ORDER BY team_id,priority,agent_name,plugin_id,id");
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            for (int i = 0; i < args.size(); i++) statement.setString(i + 1, args.get(i));
            try (ResultSet rows = statement.executeQuery()) {
                return readAll(rows);
            }
        }
    }

    @Override
    public List<Binding> resolve(String rawTeamId, String rawAgentName) throws Exception {
        String teamId = required(rawTeamId, "team id", 128);
        String agentName = required(rawAgentName, "agent name", 512);
        String sql =
                "SELECT id,team_id,agent_name,plugin_id,mode,priority,config_json,on_error,binding_reference_id,created_at,created_by,updated_at,updated_by,version "
                        + "FROM clever_a2a_agent_plugin_binding WHERE team_id=? AND (agent_name='*' OR agent_name=?) "
                        + "ORDER BY priority, CASE WHEN agent_name=? THEN 0 ELSE 1 END, plugin_id,id";
        LinkedHashMap<String, Binding> wildcard = new LinkedHashMap<>();
        LinkedHashMap<String, Binding> exact = new LinkedHashMap<>();
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, teamId);
            statement.setString(2, agentName);
            statement.setString(3, agentName);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    Binding binding = read(rows);
                    String key = binding.pluginId().toLowerCase(Locale.ROOT);
                    if (binding.agentName().equals(agentName)) exact.put(key, binding);
                    else wildcard.put(key, binding);
                }
            }
        }
        wildcard.putAll(exact);
        return wildcard.values().stream()
                .sorted(java.util.Comparator.comparingInt(Binding::priority).thenComparing(Binding::pluginId))
                .toList();
    }

    @Override
    public Optional<Binding> findById(String rawId) throws Exception {
        String id = required(rawId, "binding id", 64);
        try (Connection connection = dataSource.getConnection()) {
            return Optional.ofNullable(readById(connection, id, false));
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
                        connection.prepareStatement("DELETE FROM clever_a2a_agent_plugin_binding WHERE id=?")) {
                    statement.setString(1, id);
                    statement.executeUpdate();
                }
                connection.commit();
                return Optional.of(current);
            } catch (Exception failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcA2AAgentPluginBindingStore.java:200",
                        failure);
                connection.rollback();
                throw failure;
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
                List<Binding> current;
                try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT id,team_id,agent_name,plugin_id,mode,priority,config_json,on_error,binding_reference_id,created_at,created_by,updated_at,updated_by,version FROM clever_a2a_agent_plugin_binding WHERE binding_reference_id=? FOR UPDATE")) {
                    statement.setString(1, reference);
                    try (ResultSet rows = statement.executeQuery()) {
                        current = readAll(rows);
                    }
                }
                try (PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM clever_a2a_agent_plugin_binding WHERE binding_reference_id=?")) {
                    statement.setString(1, reference);
                    statement.executeUpdate();
                }
                connection.commit();
                return current;
            } catch (Exception failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcA2AAgentPluginBindingStore.java:235",
                        failure);
                connection.rollback();
                throw failure;
            } finally {
                connection.setAutoCommit(oldAutoCommit);
            }
        }
    }

    @Override
    public Optional<Binding> disableById(String rawId, String rawActor) throws Exception {
        String id = required(rawId, "binding id", 64);
        String actor = required(rawActor, "actor", 255);
        try (Connection connection = dataSource.getConnection()) {
            boolean oldAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                Binding current = readById(connection, id, true);
                if (current == null) {
                    connection.commit();
                    return Optional.empty();
                }
                long now = System.currentTimeMillis();
                Binding disabled = new Binding(
                        current.id(),
                        current.teamId(),
                        current.agentName(),
                        current.pluginId(),
                        PluginMode.DISABLED,
                        current.priority(),
                        current.configJson(),
                        current.onError(),
                        current.bindingReferenceId(),
                        current.createdAt(),
                        current.createdBy(),
                        now,
                        actor,
                        current.version() + 1L);
                try (PreparedStatement statement = connection.prepareStatement(
                        "UPDATE clever_a2a_agent_plugin_binding SET mode=?,updated_at=?,updated_by=?,version=? WHERE id=? AND version=?")) {
                    statement.setString(1, PluginMode.DISABLED.wireName());
                    statement.setLong(2, now);
                    statement.setString(3, actor);
                    statement.setLong(4, disabled.version());
                    statement.setString(5, id);
                    statement.setLong(6, current.version());
                    if (statement.executeUpdate() != 1)
                        throw new SQLException("A2A plugin binding was modified concurrently");
                }
                connection.commit();
                return Optional.of(disabled);
            } catch (Exception failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcA2AAgentPluginBindingStore.java:289",
                        failure);
                connection.rollback();
                throw failure;
            } finally {
                connection.setAutoCommit(oldAutoCommit);
            }
        }
    }

    private static String bindingId(String teamId, String agentName, String pluginId) {
        return StableKeyHash.composite(StableKeyHash.composite(teamId, agentName), pluginId);
    }

    private static Binding readByIdentity(
            Connection connection, String teamId, String agentName, String pluginId, boolean lock) throws SQLException {
        String sql =
                "SELECT id,team_id,agent_name,plugin_id,mode,priority,config_json,on_error,binding_reference_id,created_at,created_by,updated_at,updated_by,version "
                        + "FROM clever_a2a_agent_plugin_binding WHERE team_id=? AND agent_name=? AND plugin_id=?"
                        + (lock ? " FOR UPDATE" : "");
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, teamId);
            statement.setString(2, agentName);
            statement.setString(3, pluginId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? read(rows) : null;
            }
        }
    }

    private static Binding readById(Connection connection, String id, boolean lock) throws SQLException {
        String sql =
                "SELECT id,team_id,agent_name,plugin_id,mode,priority,config_json,on_error,binding_reference_id,created_at,created_by,updated_at,updated_by,version "
                        + "FROM clever_a2a_agent_plugin_binding WHERE id=?" + (lock ? " FOR UPDATE" : "");
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, id);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? read(rows) : null;
            }
        }
    }

    private static List<Binding> readAll(ResultSet rows) throws SQLException {
        List<Binding> values = new ArrayList<>();
        while (rows.next()) values.add(read(rows));
        return List.copyOf(values);
    }

    static Binding read(ResultSet row) throws SQLException {
        return new Binding(
                row.getString("id"),
                row.getString("team_id"),
                row.getString("agent_name"),
                row.getString("plugin_id"),
                PluginMode.parse(row.getString("mode")),
                row.getInt("priority"),
                row.getString("config_json"),
                row.getString("on_error"),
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
        statement.setString(3, value.agentName());
        statement.setString(4, value.pluginId());
        statement.setString(5, value.mode().wireName());
        statement.setInt(6, value.priority());
        statement.setString(7, value.configJson());
        statement.setString(8, value.onError());
        nullable(statement, 9, value.bindingReferenceId());
        statement.setLong(10, value.createdAt());
        statement.setString(11, value.createdBy());
        statement.setLong(12, value.updatedAt());
        statement.setString(13, value.updatedBy());
        statement.setLong(14, value.version());
    }

    private static Seed normalize(Seed seed) {
        if (seed == null) throw new IllegalArgumentException("A2A plugin binding seed is required");
        String team = required(seed.teamId(), "team id", 128);
        String agent = required(seed.agentName(), "agent name", 512);
        String plugin = required(seed.pluginId(), "plugin id", 255);
        PluginMode mode = seed.mode() == null ? PluginMode.ENFORCE : seed.mode();
        if (seed.priority() < 1 || seed.priority() > 1000)
            throw new IllegalArgumentException("priority must be between 1 and 1000");
        String config = seed.configJson() == null || seed.configJson().isBlank() ? "{}" : seed.configJson();
        if (config.length() > 65_000) throw new IllegalArgumentException("plugin config exceeds 65000 characters");
        String onError = normalizeOnError(seed.onError());
        return new Seed(
                team,
                agent,
                plugin,
                mode,
                seed.priority(),
                config,
                onError,
                normalizeReference(seed.bindingReferenceId()));
    }

    private static String normalizeOnError(String value) {
        String normalized =
                value == null || value.isBlank() ? "fail" : value.trim().toLowerCase(Locale.ROOT);
        if (!normalized.equals("fail") && !normalized.equals("ignore") && !normalized.equals("disable")) {
            throw new IllegalArgumentException("on_error must be fail, ignore, or disable");
        }
        return normalized;
    }

    private static String normalizeReference(String value) {
        String normalized = optional(value, "binding_reference_id", 255);
        if (normalized == null) return null;
        if (!REFERENCE.matcher(normalized).matches())
            throw new IllegalArgumentException("invalid binding_reference_id");
        return normalized;
    }

    private static void nullable(PreparedStatement statement, int index, String value) throws SQLException {
        if (value == null) statement.setNull(index, java.sql.Types.VARCHAR);
        else statement.setString(index, value);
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

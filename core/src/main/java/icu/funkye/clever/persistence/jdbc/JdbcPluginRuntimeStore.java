package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.plugins.PluginMode;
import icu.funkye.clever.plugins.PluginRuntimeStore;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** JDBC-backed authoritative runtime plugin state; every snapshot is shared by all Clever replicas. */
public final class JdbcPluginRuntimeStore implements PluginRuntimeStore {
    private static final String GLOBAL_KEY = "global";
    private final DataSource dataSource;

    boolean usesDataSource(DataSource expected) {
        return dataSource == expected;
    }

    public JdbcPluginRuntimeStore(DataSource dataSource) {
        this.dataSource = java.util.Objects.requireNonNull(dataSource, "dataSource");
    }

    @Override
    public Snapshot snapshot() throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            boolean old = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                Snapshot snapshot = snapshot(connection);
                connection.commit();
                return snapshot;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcPluginRuntimeStore.java:38", e);
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(old);
            }
        }
    }

    @Override
    public Snapshot setGloballyEnabled(boolean enabled, String actor) throws Exception {
        return mutate(connection -> upsertGlobal(connection, enabled, actor));
    }

    @Override
    public Snapshot setPluginMode(String pluginName, PluginMode mode, String actor) throws Exception {
        String name = plugin(pluginName);
        java.util.Objects.requireNonNull(mode, "plugin mode");
        return mutate(connection -> upsertMode(connection, name, mode, actor));
    }

    @Override
    public Snapshot clearPluginMode(String pluginName, String actor) throws Exception {
        String name = plugin(pluginName);
        return mutate(connection -> {
            try (PreparedStatement statement =
                    connection.prepareStatement("DELETE FROM clever_plugin_runtime_mode WHERE LOWER(plugin_name)=?")) {
                statement.setString(1, name.toLowerCase(Locale.ROOT));
                statement.executeUpdate();
            }
        });
    }

    private Snapshot mutate(SqlMutation mutation) throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            boolean old = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                mutation.apply(connection);
                Snapshot snapshot = snapshot(connection);
                connection.commit();
                return snapshot;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcPluginRuntimeStore.java:82", e);
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(old);
            }
        }
    }

    static Snapshot snapshot(Connection connection) throws SQLException {
        Boolean global = null;
        long version = 0L;
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT globally_enabled,updated_at FROM clever_plugin_runtime_global WHERE runtime_key=?")) {
            statement.setString(1, GLOBAL_KEY);
            try (ResultSet rows = statement.executeQuery()) {
                if (rows.next()) {
                    global = rows.getBoolean(1);
                    version = Math.max(version, rows.getLong(2));
                }
            }
        }
        Map<String, PluginMode> modes = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT plugin_name,mode,updated_at FROM clever_plugin_runtime_mode ORDER BY plugin_name");
                ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                modes.put(rows.getString(1).toLowerCase(Locale.ROOT), PluginMode.parse(rows.getString(2)));
                version = Math.max(version, rows.getLong(3));
            }
        }
        return new Snapshot(global, modes, version);
    }

    private static void upsertGlobal(Connection connection, boolean enabled, String actor) throws SQLException {
        long now = System.currentTimeMillis();
        try (PreparedStatement update = connection.prepareStatement(
                """
                UPDATE clever_plugin_runtime_global
                   SET globally_enabled=?,updated_at=?,updated_by=? WHERE runtime_key=?
                """)) {
            update.setBoolean(1, enabled);
            update.setLong(2, now);
            update.setString(3, actor(actor));
            update.setString(4, GLOBAL_KEY);
            if (update.executeUpdate() == 1) return;
        }
        Savepoint savepoint = connection.setSavepoint();
        try (PreparedStatement insert = connection.prepareStatement(
                """
                INSERT INTO clever_plugin_runtime_global(runtime_key,globally_enabled,updated_at,updated_by)
                VALUES (?,?,?,?)
                """)) {
            insert.setString(1, GLOBAL_KEY);
            insert.setBoolean(2, enabled);
            insert.setLong(3, now);
            insert.setString(4, actor(actor));
            insert.executeUpdate();
        } catch (SQLException race) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcPluginRuntimeStore.java:142", race);
            connection.rollback(savepoint);
            try (PreparedStatement update = connection.prepareStatement(
                    """
                    UPDATE clever_plugin_runtime_global
                       SET globally_enabled=?,updated_at=?,updated_by=? WHERE runtime_key=?
                    """)) {
                update.setBoolean(1, enabled);
                update.setLong(2, now);
                update.setString(3, actor(actor));
                update.setString(4, GLOBAL_KEY);
                if (update.executeUpdate() != 1) throw race;
            }
        }
    }

    private static void upsertMode(Connection connection, String pluginName, PluginMode mode, String actor)
            throws SQLException {
        long now = System.currentTimeMillis();
        try (PreparedStatement update = connection.prepareStatement(
                """
                UPDATE clever_plugin_runtime_mode SET mode=?,updated_at=?,updated_by=?
                 WHERE LOWER(plugin_name)=?
                """)) {
            update.setString(1, mode.wireName());
            update.setLong(2, now);
            update.setString(3, actor(actor));
            update.setString(4, pluginName.toLowerCase(Locale.ROOT));
            if (update.executeUpdate() == 1) return;
        }
        Savepoint savepoint = connection.setSavepoint();
        try (PreparedStatement insert = connection.prepareStatement(
                """
                INSERT INTO clever_plugin_runtime_mode(plugin_name,mode,updated_at,updated_by) VALUES (?,?,?,?)
                """)) {
            insert.setString(1, pluginName);
            insert.setString(2, mode.wireName());
            insert.setLong(3, now);
            insert.setString(4, actor(actor));
            insert.executeUpdate();
        } catch (SQLException race) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcPluginRuntimeStore.java:184", race);
            connection.rollback(savepoint);
            try (PreparedStatement update = connection.prepareStatement(
                    """
                    UPDATE clever_plugin_runtime_mode SET mode=?,updated_at=?,updated_by=?
                     WHERE LOWER(plugin_name)=?
                    """)) {
                update.setString(1, mode.wireName());
                update.setLong(2, now);
                update.setString(3, actor(actor));
                update.setString(4, pluginName.toLowerCase(Locale.ROOT));
                if (update.executeUpdate() != 1) throw race;
            }
        }
    }

    private static String plugin(String value) {
        if (value == null || value.isBlank() || value.trim().length() > 255) {
            throw new IllegalArgumentException("plugin name is invalid");
        }
        return value.trim();
    }

    private static String actor(String value) {
        if (value == null || value.isBlank()) return "unknown";
        String actor = value.trim();
        return actor.length() <= 255 ? actor : actor.substring(0, 255);
    }

    @FunctionalInterface
    private interface SqlMutation {
        void apply(Connection connection) throws Exception;
    }
}

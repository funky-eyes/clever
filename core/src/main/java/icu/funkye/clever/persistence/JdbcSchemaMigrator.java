package icu.funkye.clever.persistence;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Idempotent JDBC schema bootstrap kept behind the JDBC adapter.
 *
 * <p>DDL deliberately avoids vendor-only CREATE INDEX IF NOT EXISTS / ALTER COLUMN IF NOT EXISTS syntax.
 * Metadata checks make the same migration path usable on PostgreSQL, MySQL/MariaDB and H2.</p>
 */
public final class JdbcSchemaMigrator {
    private final DataSource dataSource;
    private final DatabaseDialect dialect;
    private final List<JdbcMigrationModule> configuredExtensionModules;

    public JdbcSchemaMigrator(DataSource dataSource, DatabaseDialect dialect) {
        this(dataSource, dialect, null);
    }

    JdbcSchemaMigrator(DataSource dataSource, DatabaseDialect dialect, Iterable<JdbcMigrationModule> extensionModules) {
        this.dataSource = dataSource;
        this.dialect = dialect;
        if (extensionModules == null) {
            this.configuredExtensionModules = null;
        } else {
            ArrayList<JdbcMigrationModule> copy = new ArrayList<>();
            extensionModules.forEach(copy::add);
            this.configuredExtensionModules = List.copyOf(copy);
        }
    }

    // H2 embedded databases are owned by one JVM. Serialize H2 callers in this
    // process; server-mode, multi-process H2 is not a supported HA backend.
    private static final ReentrantLock H2_MIGRATION_LOCK = new ReentrantLock();

    public void migrate() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            // Tests and supported deployments can use H2 compatibility modes
            // with a SQL dialect other than the actual database engine.
            String product = connection.getMetaData().getDatabaseProductName();
            if ("H2".equalsIgnoreCase(product)) {
                H2_MIGRATION_LOCK.lock();
                try {
                    migrateOnConnection(connection);
                } finally {
                    H2_MIGRATION_LOCK.unlock();
                }
            } else {
                try (MigrationLock ignored = MigrationLock.acquire(connection, dialect.id(), dataSource)) {
                    migrateOnConnection(connection);
                }
            }
        }
    }

    private void migrateOnConnection(Connection connection) throws SQLException {
        ensureSchemaHistory(connection);
        ensureModuleSchemaHistory(connection);
        // Fail before performing ANY module's new DDL on a database touched by a
        // newer Clever binary. Without this preflight, old servers can silently
        // start against a schema version whose constraints they do not understand.
        ArrayList<MigrationPlan> plans = new ArrayList<>();
        Set<String> loadedModuleIds = new HashSet<>();
        for (JdbcMigrationModule module : migrationModules()) {
            String moduleId = normalizeModuleId(module.id());
            List<JdbcMigration> migrations = normalizedMigrations(module);
            rejectUnsupportedMigrationHistory(connection, moduleId, migrations);
            plans.add(new MigrationPlan(moduleId, migrations));
            loadedModuleIds.add(moduleId);
        }
        // A missing ServiceLoader module is not a supported downgrade path.
        // Its historical schema could still be present and unsafe for this binary.
        rejectUnloadedMigrationModules(connection, loadedModuleIds);
        for (MigrationPlan plan : plans) {
            for (JdbcMigration migration : plan.migrations()) {
                if (migrationApplied(connection, plan.moduleId(), migration.version())) continue;
                runMigration(connection, plan.moduleId(), migration);
            }
        }
    }

    /**
     * Session locks survive migration commits and MySQL's implicit DDL commits.
     * Use the same physical session for the lock and the migrations. Unknown
     * extension dialects retain their existing behavior.
     */
    private static final class MigrationLock implements AutoCloseable {
        private static final long POSTGRES_KEY = 0x434c455645524cL;
        private static final String MYSQL_NAME = "clever.schema.migration.v1";
        private final Connection connection;
        private final String dialect;
        private final DataSource source;

        private MigrationLock(Connection connection, String dialect, DataSource source) {
            this.connection = connection;
            this.dialect = dialect;
            this.source = source;
        }

        static MigrationLock acquire(Connection connection, String dialect, DataSource source) throws SQLException {
            MigrationLock guard = new MigrationLock(connection, dialect, source);
            if (!"postgresql".equals(dialect) && !"mysql".equals(dialect)) return guard;
            String sql = "postgresql".equals(dialect) ? "SELECT pg_advisory_lock(?)" : "SELECT GET_LOCK(?, 60)";
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setQueryTimeout(65);
                if ("postgresql".equals(dialect)) ps.setLong(1, POSTGRES_KEY);
                else ps.setString(1, MYSQL_NAME);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next() || ("mysql".equals(dialect) && rs.getInt(1) != 1)) {
                        throw new SQLException("Could not acquire the Clever schema migration lock");
                    }
                }
            } catch (SQLException | RuntimeException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/JdbcSchemaMigrator.java:125", e);
                // A timeout or network error can leave acquisition uncertain.
                // Request physical termination and evict built-in pooled sessions.
                discard(connection, source, e);
                throw e;
            }
            return guard;
        }

        @Override
        public void close() throws SQLException {
            if (!"postgresql".equals(dialect) && !"mysql".equals(dialect)) return;
            String sql = "postgresql".equals(dialect) ? "SELECT pg_advisory_unlock(?)" : "SELECT RELEASE_LOCK(?)";
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setQueryTimeout(10);
                if ("postgresql".equals(dialect)) ps.setLong(1, POSTGRES_KEY);
                else ps.setString(1, MYSQL_NAME);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next() || !rs.getBoolean(1) || rs.wasNull()) {
                        throw new SQLException("Could not release the Clever schema migration lock");
                    }
                }
            } catch (SQLException | RuntimeException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/JdbcSchemaMigrator.java:149", e);
                discard(connection, source, e);
                throw e;
            }
        }

        private static void discard(Connection connection, DataSource source, Throwable failure) {
            // Hikari must evict while the proxy is still open: aborting first
            // makes isClosed() true and can leave an unusable entry in the pool.
            if (source instanceof com.zaxxer.hikari.HikariDataSource pool) {
                try {
                    pool.evictConnection(connection);
                    return;
                } catch (RuntimeException evictionFailure) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/JdbcSchemaMigrator.java:164",
                            evictionFailure);
                    failure.addSuppressed(evictionFailure);
                }
            }
            try {
                connection.abort(Runnable::run);
            } catch (SQLException | RuntimeException abortFailure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/JdbcSchemaMigrator.java:173", abortFailure);
                failure.addSuppressed(abortFailure);
            }
        }
    }

    private record MigrationPlan(String moduleId, List<JdbcMigration> migrations) {}

    private static void rejectUnloadedMigrationModules(Connection connection, Set<String> loadedModuleIds)
            throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery("SELECT DISTINCT module_id FROM clever_schema_migration")) {
            while (rs.next()) {
                String recordedId = rs.getString(1);
                if (!loadedModuleIds.contains(recordedId)) {
                    throw new SQLException("Database schema contains migration history for unloaded module '"
                            + recordedId + "'; refusing to start without its migration implementation");
                }
            }
        }
    }

    private static void rejectUnsupportedMigrationHistory(
            Connection connection, String moduleId, List<JdbcMigration> supported) throws SQLException {
        Set<Integer> versions = new HashSet<>();
        for (JdbcMigration migration : supported) versions.add(migration.version());
        // The module history is authoritative for independently versioned extensions.
        try (PreparedStatement ps =
                connection.prepareStatement("SELECT version FROM clever_schema_migration WHERE module_id=?")) {
            ps.setString(1, moduleId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) rejectUnsupportedVersion(moduleId, rs.getInt(1), versions);
            }
        }
        // Older Clever releases used an unscoped core-only migration history.
        // That table must be checked as well, even if the bridge is not needed
        // for any of the declared migration steps in this release.
        if ("core".equals(moduleId)) {
            try (Statement statement = connection.createStatement();
                    ResultSet rs = statement.executeQuery("SELECT version FROM clever_schema_version")) {
                while (rs.next()) rejectUnsupportedVersion(moduleId, rs.getInt(1), versions);
            }
        }
    }

    private static void rejectUnsupportedVersion(String moduleId, int version, Set<Integer> supported)
            throws SQLException {
        if (!supported.contains(version)) {
            throw new SQLException("Database schema for module '" + moduleId
                    + "' contains unsupported migration version " + version
                    + "; refusing to start an incompatible or downgraded Clever binary");
        }
    }

    private List<JdbcMigrationModule> migrationModules() {
        LinkedHashMap<String, JdbcMigrationModule> modules = new LinkedHashMap<>();
        registerModule(modules, coreMigrationModule());
        if (configuredExtensionModules == null) {
            for (JdbcMigrationModule module : ServiceLoader.load(JdbcMigrationModule.class))
                registerModule(modules, module);
        } else {
            for (JdbcMigrationModule module : configuredExtensionModules) registerModule(modules, module);
        }
        return List.copyOf(modules.values());
    }

    private JdbcMigrationModule coreMigrationModule() {
        return new JdbcMigrationModule() {
            @Override
            public String id() {
                return "core";
            }

            @Override
            public List<JdbcMigration> migrations(DatabaseDialect ignored) {
                return List.of(
                        new JdbcMigration(1, "portable JDBC base tables", JdbcSchemaMigrator.this::createTables),
                        new JdbcMigration(2, "portable JDBC hashes, indexes and foreign keys", connection -> {
                            addCompatibilityColumns(connection);
                            backfillPortableHashes(connection);
                            createIndexes(connection);
                            ensureForeignKeys(connection);
                        }),
                        new JdbcMigration(3, "case-stable MCP protocol identifier keys", connection -> {
                            addProtocolIdentifierHashColumns(connection);
                            backfillProtocolIdentifierHashes(connection);
                            createProtocolIdentifierIndexes(connection);
                        }),
                        new JdbcMigration(
                                4,
                                "provider-neutral virtual server associations",
                                JdbcSchemaMigrator.this::migrateProviderNeutralServerAssociations),
                        new JdbcMigration(
                                5,
                                "durable audit archive receipts",
                                JdbcSchemaMigrator.this::createAuditArchiveReceiptTable),
                        new JdbcMigration(
                                6,
                                "provider-aware task bindings",
                                connection -> ensureColumn(
                                        connection,
                                        "clever_task_binding",
                                        "provider_type",
                                        "VARCHAR(32) NOT NULL DEFAULT 'mcp_gateway'")),
                        new JdbcMigration(
                                7,
                                "provider-neutral task routing",
                                JdbcSchemaMigrator.this::createProviderTaskBindingTable),
                        new JdbcMigration(
                                8,
                                "durable MCP Apps AppBridge sessions",
                                JdbcSchemaMigrator.this::createAppBridgeSessionTable),
                        new JdbcMigration(
                                9,
                                "MCP Apps AppBridge expiry index",
                                connection -> ensureIndex(
                                        connection,
                                        "idx_clever_appbridge_expiry",
                                        "clever_appbridge_session",
                                        false,
                                        "expires_at")),
                        new JdbcMigration(10, "expired Task cleanup indexes", connection -> {
                            ensureIndex(
                                    connection,
                                    "idx_clever_provider_task_expiry",
                                    "clever_provider_task_binding",
                                    false,
                                    "expires_at",
                                    "id");
                            ensureIndex(
                                    connection,
                                    "idx_clever_task_expiry",
                                    "clever_task_binding",
                                    false,
                                    "expires_at",
                                    "id");
                        }),
                        new JdbcMigration(11, "complete federated MCP catalog descriptors", connection -> {
                            ensureColumn(connection, "clever_tool", "descriptor_json", dialect.largeTextType());
                            ensureColumn(connection, "clever_resource", "descriptor_json", dialect.largeTextType());
                            ensureColumn(connection, "clever_prompt", "descriptor_json", dialect.largeTextType());
                        }),
                        new JdbcMigration(
                                12,
                                "MySQL federated MCP catalog large JSON payloads",
                                JdbcSchemaMigrator.this::widenFederatedCatalogJsonColumns),
                        new JdbcMigration(13, "pin asynchronous task source entity versions", connection -> {
                            ensureColumn(connection, "clever_task_binding", "source_entity_version", "BIGINT");
                            ensureColumn(connection, "clever_provider_task_binding", "source_entity_version", "BIGINT");
                        }),
                        new JdbcMigration(
                                14,
                                "serialize notification journal publication",
                                JdbcSchemaMigrator::createNotificationPublishFenceTable),
                        new JdbcMigration(
                                15,
                                "transactional notification outbox",
                                JdbcSchemaMigrator.this::createNotificationOutboxTable),
                        new JdbcMigration(16, "journal retention tracks publication time", connection -> {
                            ensureColumn(
                                    connection,
                                    "clever_notification_event",
                                    "published_at",
                                    "BIGINT NOT NULL DEFAULT 0");
                            try (PreparedStatement ps = connection.prepareStatement(
                                    "UPDATE clever_notification_event SET published_at=created_at WHERE published_at=0")) {
                                ps.executeUpdate();
                            }
                            ensureIndex(
                                    connection,
                                    "idx_clever_notification_published",
                                    "clever_notification_event",
                                    false,
                                    "published_at");
                        }),
                        new JdbcMigration(17, "defer poison notification outbox rows", connection -> {
                            ensureColumn(
                                    connection,
                                    "clever_notification_outbox",
                                    "dispatch_attempts",
                                    "INTEGER NOT NULL DEFAULT 0");
                            ensureColumn(
                                    connection,
                                    "clever_notification_outbox",
                                    "next_attempt_at",
                                    "BIGINT NOT NULL DEFAULT 0");
                            ensureColumn(connection, "clever_notification_outbox", "last_error", "VARCHAR(1024)");
                            try (PreparedStatement ps = connection.prepareStatement("UPDATE clever_notification_outbox "
                                    + "SET next_attempt_at=created_at WHERE next_attempt_at=0")) {
                                ps.executeUpdate();
                            }
                            ensureIndex(
                                    connection,
                                    "idx_clever_notification_outbox_due",
                                    "clever_notification_outbox",
                                    false,
                                    "next_attempt_at",
                                    "id");
                        }),
                        new JdbcMigration(
                                18,
                                "optimize notification journal retention batches",
                                connection -> ensureIndex(
                                        connection,
                                        "idx_clever_notification_retention_due",
                                        "clever_notification_event",
                                        false,
                                        "published_at",
                                        "sequence")),
                        new JdbcMigration(19, "redact historical notification poison details", connection -> {
                            try (PreparedStatement ps = connection.prepareStatement("UPDATE clever_notification_outbox "
                                    + "SET last_error='redacted' "
                                    + "WHERE last_error IS NOT NULL AND last_error<>''")) {
                                ps.executeUpdate();
                            }
                        }),
                        new JdbcMigration(20, "fence asynchronous task runtime snapshots", connection -> {
                            ensureColumn(connection, "clever_task_binding", "upstream_updated_at", "BIGINT");
                            ensureColumn(connection, "clever_provider_task_binding", "upstream_updated_at", "BIGINT");
                        }),
                        new JdbcMigration(21, "preserve asynchronous task runtime version precision", connection -> {
                            addTaskRuntimeVersionPrecision(connection, "clever_task_binding");
                            addTaskRuntimeVersionPrecision(connection, "clever_provider_task_binding");
                        }),
                        new JdbcMigration(
                                22,
                                "persist Gateway catalog versus direct-proxy mode",
                                connection -> ensureColumn(
                                        connection,
                                        "clever_gateway",
                                        "gateway_mode",
                                        "VARCHAR(32) NOT NULL DEFAULT 'catalog'")),
                        new JdbcMigration(
                                23,
                                "encrypted one-use Direct Proxy MRTR continuations",
                                JdbcSchemaMigrator.this::createDirectMrtrBindingTable),
                        new JdbcMigration(
                                24,
                                "fence Server safe deletion against ID reuse",
                                JdbcSchemaMigrator.this::createServerIncarnations),
                        new JdbcMigration(25, "Versioned caller token lifecycle", connection -> {
                            ensureColumn(connection, "clever_api_token", "suspended", "BOOLEAN NOT NULL DEFAULT FALSE");
                            ensureColumn(connection, "clever_api_token", "llm_version", "BIGINT NOT NULL DEFAULT 0");
                        }));
            }
        };
    }

    private void createServerIncarnations(Connection connection) throws SQLException {
        execute(
                connection,
                """
                CREATE TABLE IF NOT EXISTS clever_server_incarnation (
                  server_id VARCHAR(36) PRIMARY KEY,
                  incarnation VARCHAR(36) NOT NULL,
                  FOREIGN KEY (server_id) REFERENCES clever_server(id) ON DELETE CASCADE
                )
                """);
        try (PreparedStatement select = connection.prepareStatement(
                        "SELECT s.id FROM clever_server s LEFT JOIN clever_server_incarnation i ON i.server_id=s.id WHERE i.server_id IS NULL");
                ResultSet rows = select.executeQuery();
                PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO clever_server_incarnation(server_id,incarnation) VALUES (?,?)")) {
            while (rows.next()) {
                insert.setString(1, rows.getString(1));
                insert.setString(2, java.util.UUID.randomUUID().toString());
                insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    private List<JdbcMigration> normalizedMigrations(JdbcMigrationModule module) {
        List<JdbcMigration> supplied = module.migrations(dialect);
        if (supplied == null)
            throw new IllegalStateException("JDBC migration module '" + module.id() + "' returned null migrations");
        ArrayList<JdbcMigration> sorted = new ArrayList<>(supplied);
        sorted.sort(java.util.Comparator.comparingInt(JdbcMigration::version));
        int previous = -1;
        for (JdbcMigration migration : sorted) {
            if (migration.version() == previous) {
                throw new IllegalStateException(
                        "Duplicate JDBC migration version " + migration.version() + " in module '" + module.id() + "'");
            }
            previous = migration.version();
        }
        return List.copyOf(sorted);
    }

    private static void registerModule(Map<String, JdbcMigrationModule> modules, JdbcMigrationModule module) {
        if (module == null) throw new IllegalStateException("JDBC migration module must not be null");
        String id = normalizeModuleId(module.id());
        JdbcMigrationModule previous = modules.putIfAbsent(id, module);
        if (previous != null && previous.getClass() != module.getClass()) {
            throw new IllegalStateException("Duplicate JDBC migration module id '" + id + "': "
                    + previous.getClass().getName() + " and "
                    + module.getClass().getName());
        }
    }

    private static String normalizeModuleId(String value) {
        String id = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        if (id.isBlank() || id.length() > 128 || !id.matches("[a-z0-9][a-z0-9._-]*")) {
            throw new IllegalStateException("Invalid JDBC migration module id: " + value);
        }
        return id;
    }

    private static void runMigration(Connection connection, String moduleId, JdbcMigration migration)
            throws SQLException {
        boolean oldAutoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try {
            migration.step().apply(connection);
            recordModuleMigration(connection, moduleId, migration.version(), migration.description());
            if ("core".equals(moduleId))
                recordLegacyCoreMigration(connection, migration.version(), migration.description());
            connection.commit();
        } catch (SQLException | RuntimeException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/JdbcSchemaMigrator.java:489", e);
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(oldAutoCommit);
        }
    }

    private static void ensureSchemaHistory(Connection connection) throws SQLException {
        // Legacy core history retained for backward compatibility with 0.4.0 and earlier checkpoints.
        execute(
                connection,
                """
                CREATE TABLE IF NOT EXISTS clever_schema_version (
                  version INTEGER PRIMARY KEY,
                  description VARCHAR(512) NOT NULL,
                  applied_at BIGINT NOT NULL
                )
                """);
    }

    private static void ensureModuleSchemaHistory(Connection connection) throws SQLException {
        execute(
                connection,
                """
                CREATE TABLE IF NOT EXISTS clever_schema_migration (
                  module_id VARCHAR(128) NOT NULL,
                  version INTEGER NOT NULL,
                  description VARCHAR(512) NOT NULL,
                  applied_at BIGINT NOT NULL,
                  PRIMARY KEY(module_id,version)
                )
                """);
    }

    private static boolean migrationApplied(Connection connection, String moduleId, int version) throws SQLException {
        if (moduleMigrationApplied(connection, moduleId, version)) return true;
        if ("core".equals(moduleId) && legacyCoreMigrationApplied(connection, version)) {
            // Bridge an existing pre-module schema history without re-running already applied DDL.
            recordModuleMigration(connection, moduleId, version, "bridged legacy core migration");
            return true;
        }
        return false;
    }

    private static boolean moduleMigrationApplied(Connection connection, String moduleId, int version)
            throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT version FROM clever_schema_migration WHERE module_id=? AND version=?")) {
            ps.setString(1, moduleId);
            ps.setInt(2, version);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static boolean legacyCoreMigrationApplied(Connection connection, int version) throws SQLException {
        try (PreparedStatement ps =
                connection.prepareStatement("SELECT version FROM clever_schema_version WHERE version=?")) {
            ps.setInt(1, version);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static void recordModuleMigration(Connection connection, String moduleId, int version, String description)
            throws SQLException {
        if (moduleMigrationApplied(connection, moduleId, version)) return;
        insertHistoryRow(
                connection,
                "INSERT INTO clever_schema_migration(module_id,version,description,applied_at) VALUES (?,?,?,?)",
                ps -> {
                    ps.setString(1, moduleId);
                    ps.setInt(2, version);
                    ps.setString(3, description);
                    ps.setLong(4, System.currentTimeMillis());
                },
                () -> moduleMigrationApplied(connection, moduleId, version));
    }

    private static void recordLegacyCoreMigration(Connection connection, int version, String description)
            throws SQLException {
        if (legacyCoreMigrationApplied(connection, version)) return;
        insertHistoryRow(
                connection,
                "INSERT INTO clever_schema_version(version,description,applied_at) VALUES (?,?,?)",
                ps -> {
                    ps.setInt(1, version);
                    ps.setString(2, description);
                    ps.setLong(3, System.currentTimeMillis());
                },
                () -> legacyCoreMigrationApplied(connection, version));
    }

    private static void insertHistoryRow(
            Connection connection, String sql, PreparedStatementBinder binder, SqlBooleanSupplier alreadyExists)
            throws SQLException {
        Savepoint savepoint = connection.getAutoCommit() ? null : connection.setSavepoint();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            binder.bind(ps);
            try {
                ps.executeUpdate();
            } catch (SQLException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/JdbcSchemaMigrator.java:595", e);
                // In an explicit PostgreSQL transaction a constraint violation poisons the transaction until rollback.
                // In auto-commit mode the failed statement is already isolated and no savepoint is legal/required.
                if (savepoint != null) connection.rollback(savepoint);
                if (!alreadyExists.getAsBoolean()) throw e;
            }
        }
    }

    private static void createNotificationPublishFenceTable(Connection connection) throws SQLException {
        execute(
                connection,
                """
                CREATE TABLE IF NOT EXISTS clever_notification_publish_fence (
                  id INTEGER PRIMARY KEY
                )
                """);
        insertHistoryRow(
                connection,
                "INSERT INTO clever_notification_publish_fence(id) VALUES (?)",
                ps -> ps.setInt(1, 1),
                () -> notificationPublishFenceExists(connection));
    }

    private static boolean notificationPublishFenceExists(Connection connection) throws SQLException {
        try (PreparedStatement ps =
                        connection.prepareStatement("SELECT id FROM clever_notification_publish_fence WHERE id=1");
                ResultSet rs = ps.executeQuery()) {
            return rs.next();
        }
    }

    private void createNotificationOutboxTable(Connection connection) throws SQLException {
        execute(
                connection,
                ("""
                CREATE TABLE IF NOT EXISTS clever_notification_outbox (
                  id %s,
                  event_type VARCHAR(64) NOT NULL,
                  required_permission VARCHAR(128) NOT NULL,
                  visibility VARCHAR(16) NOT NULL,
                  team_id VARCHAR(64),
                  owner_id VARCHAR(64),
                  subject_id VARCHAR(512),
                  gateway_id VARCHAR(36),
                  entity_id VARCHAR(64),
                  entity_key_enc TEXT,
                  server_ids_json TEXT NOT NULL,
                  payload_enc TEXT,
                  created_at BIGINT NOT NULL
                )
                """)
                        .formatted(dialect.generatedBigintPrimaryKey()));
    }

    /**
     * MRTR continuations are deliberately independent of cached Tool rows and
     * are never made usable by schema presence alone. The request dispatcher
     * must separately authorize current Gateway version, principal and Tool
     * before allowing one-use state consumption.
     */
    private void createDirectMrtrBindingTable(Connection connection) throws SQLException {
        execute(
                connection,
                """
                CREATE TABLE IF NOT EXISTS clever_direct_mrtr_binding (
                  id VARCHAR(36) PRIMARY KEY,
                  gateway_id VARCHAR(36) NOT NULL,
                  gateway_version BIGINT NOT NULL,
                  tool_name VARCHAR(1024) NOT NULL,
                  arguments_fingerprint VARCHAR(66) NOT NULL,
                  creator_subject VARCHAR(512) NOT NULL,
                  credential_type VARCHAR(32) NOT NULL,
                  creator_workload_id VARCHAR(64),
                  upstream_state_enc TEXT NOT NULL,
                  input_requests_enc TEXT,
                  created_at BIGINT NOT NULL,
                  expires_at BIGINT NOT NULL,
                  consumed_at BIGINT
                )
                """);
        ensureIndex(
                connection, "idx_clever_direct_mrtr_expiry", "clever_direct_mrtr_binding", false, "expires_at", "id");
    }

    private void createAppBridgeSessionTable(Connection connection) throws SQLException {
        execute(
                connection,
                """
                CREATE TABLE IF NOT EXISTS clever_appbridge_session (
                  id VARCHAR(64) PRIMARY KEY,
                  principal_subject VARCHAR(512) NOT NULL,
                  mcp_session_id VARCHAR(512) NOT NULL,
                  server_id VARCHAR(36) NOT NULL,
                  resource_uri VARCHAR(2048) NOT NULL,
                  created_at BIGINT NOT NULL,
                  expires_at BIGINT NOT NULL
                )
                """);
    }

    private void createTables(Connection connection) throws SQLException {
        for (String sql : tableDdls()) execute(connection, sql);
    }

    /**
     * Decouple Virtual Server associations from the concrete federated-registry tables.
     *
     * <p>The old clever_server_tool/resource/prompt tables have child foreign keys and therefore cannot
     * reference entities supplied by another catalog module (for example locally authored tools). The
     * provider-neutral table keeps only the Server FK; entity existence and authorization are enforced by
     * the service-layer catalog resolver. The copy is deliberately row-by-row/idempotent because MySQL DDL
     * auto-commits and a failed migration must be safely retryable.</p>
     */
    private void migrateProviderNeutralServerAssociations(Connection connection) throws SQLException {
        execute(
                connection,
                """
                CREATE TABLE IF NOT EXISTS clever_server_entity (
                  server_id VARCHAR(36) NOT NULL,
                  entity_type VARCHAR(16) NOT NULL,
                  entity_id VARCHAR(255) NOT NULL,
                  PRIMARY KEY(server_id,entity_type,entity_id),
                  FOREIGN KEY(server_id) REFERENCES clever_server(id) ON DELETE CASCADE
                )
                """);
        copyLegacyServerAssociations(connection, "clever_server_tool", "tool_id", "tool");
        copyLegacyServerAssociations(connection, "clever_server_resource", "resource_id", "resource");
        copyLegacyServerAssociations(connection, "clever_server_prompt", "prompt_id", "prompt");
        ensureIndex(connection, "idx_server_entity_lookup", "clever_server_entity", false, "entity_type", "entity_id");
    }

    private static void copyLegacyServerAssociations(Connection connection, String table, String column, String type)
            throws SQLException {
        if (!tableExists(connection, table)) return;
        String selectSql = "SELECT server_id," + column + " FROM " + table;
        try (PreparedStatement select = connection.prepareStatement(selectSql);
                ResultSet rows = select.executeQuery();
                PreparedStatement exists = connection.prepareStatement(
                        "SELECT 1 FROM clever_server_entity WHERE server_id=? AND entity_type=? AND entity_id=?");
                PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO clever_server_entity(server_id,entity_type,entity_id) VALUES (?,?,?)")) {
            while (rows.next()) {
                String serverId = rows.getString(1);
                String entityId = rows.getString(2);
                exists.setString(1, serverId);
                exists.setString(2, type);
                exists.setString(3, entityId);
                try (ResultSet found = exists.executeQuery()) {
                    if (found.next()) continue;
                }
                insert.setString(1, serverId);
                insert.setString(2, type);
                insert.setString(3, entityId);
                insert.executeUpdate();
            }
        }
    }

    List<String> tableDdls() {
        List<String> sql = new ArrayList<>();
        sql.add(
                """
                CREATE TABLE IF NOT EXISTS clever_gateway (
                  id VARCHAR(36) PRIMARY KEY,
                  name VARCHAR(255) NOT NULL UNIQUE,
                  url VARCHAR(2048) NOT NULL,
                  transport VARCHAR(64) NOT NULL,
                  auth_type VARCHAR(64) NOT NULL DEFAULT 'open',
                  gateway_mode VARCHAR(32) NOT NULL DEFAULT 'catalog',
                  oauth_config_enc TEXT,
                  enabled BOOLEAN NOT NULL,
                  visibility VARCHAR(16) NOT NULL,
                  team_id VARCHAR(64),
                  owner_id VARCHAR(64),
                  add_headers_enc TEXT,
                  remove_headers_json TEXT NOT NULL,
                  created_at BIGINT NOT NULL,
                  updated_at BIGINT NOT NULL,
                  version BIGINT NOT NULL
                )
                """);
        sql.add(
                ("""
                CREATE TABLE IF NOT EXISTS clever_tool (
                  id VARCHAR(36) PRIMARY KEY,
                  gateway_id VARCHAR(36) NOT NULL,
                  name VARCHAR(512) NOT NULL,
                  name_hash CHAR(64) NOT NULL,
                  description TEXT,
                  input_schema %s NOT NULL,
                  output_schema %s,
                  annotations %s,
                  meta %s,
                  descriptor_json %s,
                  enabled BOOLEAN NOT NULL,
                  visibility VARCHAR(16) NOT NULL,
                  team_id VARCHAR(64),
                  owner_id VARCHAR(64),
                  created_at BIGINT NOT NULL,
                  updated_at BIGINT NOT NULL,
                  version BIGINT NOT NULL,
                  FOREIGN KEY(gateway_id) REFERENCES clever_gateway(id) ON DELETE CASCADE
                )
                """)
                        .formatted(
                                dialect.largeTextType(),
                                dialect.largeTextType(),
                                dialect.largeTextType(),
                                dialect.largeTextType(),
                                dialect.largeTextType()));
        sql.add(
                ("""
                CREATE TABLE IF NOT EXISTS clever_resource (
                  id VARCHAR(36) PRIMARY KEY,
                  gateway_id VARCHAR(36) NOT NULL,
                  uri TEXT NOT NULL,
                  uri_hash CHAR(64) NOT NULL,
                  name VARCHAR(512),
                  description TEXT,
                  mime_type VARCHAR(255),
                  meta %s,
                  descriptor_json %s,
                  enabled BOOLEAN NOT NULL,
                  visibility VARCHAR(16) NOT NULL,
                  team_id VARCHAR(64),
                  owner_id VARCHAR(64),
                  created_at BIGINT NOT NULL,
                  updated_at BIGINT NOT NULL,
                  version BIGINT NOT NULL,
                  FOREIGN KEY(gateway_id) REFERENCES clever_gateway(id) ON DELETE CASCADE
                )
                """)
                        .formatted(dialect.largeTextType(), dialect.largeTextType()));
        sql.add(
                ("""
                CREATE TABLE IF NOT EXISTS clever_prompt (
                  id VARCHAR(36) PRIMARY KEY,
                  gateway_id VARCHAR(36) NOT NULL,
                  name VARCHAR(512) NOT NULL,
                  name_hash CHAR(64) NOT NULL,
                  description TEXT,
                  arguments_json %s NOT NULL,
                  meta %s,
                  descriptor_json %s,
                  enabled BOOLEAN NOT NULL,
                  visibility VARCHAR(16) NOT NULL,
                  team_id VARCHAR(64),
                  owner_id VARCHAR(64),
                  created_at BIGINT NOT NULL,
                  updated_at BIGINT NOT NULL,
                  version BIGINT NOT NULL,
                  FOREIGN KEY(gateway_id) REFERENCES clever_gateway(id) ON DELETE CASCADE
                )
                """)
                        .formatted(dialect.largeTextType(), dialect.largeTextType(), dialect.largeTextType()));
        sql.add(
                """
                CREATE TABLE IF NOT EXISTS clever_server (
                  id VARCHAR(36) PRIMARY KEY,
                  name VARCHAR(255) NOT NULL,
                  description TEXT,
                  icon VARCHAR(2048),
                  tags_json TEXT NOT NULL,
                  enabled BOOLEAN NOT NULL,
                  visibility VARCHAR(16) NOT NULL,
                  team_id VARCHAR(64),
                  owner_id VARCHAR(64),
                  created_at BIGINT NOT NULL,
                  updated_at BIGINT NOT NULL,
                  version BIGINT NOT NULL
                )
                """);
        sql.add(
                """
                CREATE TABLE IF NOT EXISTS clever_server_tool (
                  server_id VARCHAR(36) NOT NULL,
                  tool_id VARCHAR(36) NOT NULL,
                  PRIMARY KEY(server_id,tool_id),
                  FOREIGN KEY(server_id) REFERENCES clever_server(id) ON DELETE CASCADE,
                  FOREIGN KEY(tool_id) REFERENCES clever_tool(id) ON DELETE CASCADE
                )
                """);
        sql.add(
                """
                CREATE TABLE IF NOT EXISTS clever_server_resource (
                  server_id VARCHAR(36) NOT NULL,
                  resource_id VARCHAR(36) NOT NULL,
                  PRIMARY KEY(server_id,resource_id),
                  FOREIGN KEY(server_id) REFERENCES clever_server(id) ON DELETE CASCADE,
                  FOREIGN KEY(resource_id) REFERENCES clever_resource(id) ON DELETE CASCADE
                )
                """);
        sql.add(
                """
                CREATE TABLE IF NOT EXISTS clever_server_prompt (
                  server_id VARCHAR(36) NOT NULL,
                  prompt_id VARCHAR(36) NOT NULL,
                  PRIMARY KEY(server_id,prompt_id),
                  FOREIGN KEY(server_id) REFERENCES clever_server(id) ON DELETE CASCADE,
                  FOREIGN KEY(prompt_id) REFERENCES clever_prompt(id) ON DELETE CASCADE
                )
                """);
        sql.add(
                """
                CREATE TABLE IF NOT EXISTS clever_user (
                  id VARCHAR(36) PRIMARY KEY,
                  username VARCHAR(255) NOT NULL UNIQUE,
                  email VARCHAR(512) UNIQUE,
                  display_name VARCHAR(512),
                  password_hash TEXT,
                  enabled BOOLEAN NOT NULL,
                  is_admin BOOLEAN NOT NULL,
                  created_at BIGINT NOT NULL,
                  updated_at BIGINT NOT NULL,
                  version BIGINT NOT NULL
                )
                """);
        sql.add(
                """
                CREATE TABLE IF NOT EXISTS clever_external_identity (
                  identity_hash CHAR(64) PRIMARY KEY,
                  issuer TEXT NOT NULL,
                  subject TEXT NOT NULL,
                  user_id VARCHAR(36) NOT NULL,
                  created_at BIGINT NOT NULL,
                  FOREIGN KEY(user_id) REFERENCES clever_user(id) ON DELETE CASCADE
                )
                """);
        sql.add(
                """
                CREATE TABLE IF NOT EXISTS clever_team (
                  id VARCHAR(36) PRIMARY KEY,
                  name VARCHAR(255) NOT NULL UNIQUE,
                  description TEXT,
                  created_at BIGINT NOT NULL,
                  updated_at BIGINT NOT NULL,
                  version BIGINT NOT NULL
                )
                """);
        sql.add(
                """
                CREATE TABLE IF NOT EXISTS clever_team_member (
                  team_id VARCHAR(36) NOT NULL,
                  user_id VARCHAR(36) NOT NULL,
                  created_at BIGINT NOT NULL,
                  PRIMARY KEY(team_id,user_id),
                  FOREIGN KEY(team_id) REFERENCES clever_team(id) ON DELETE CASCADE,
                  FOREIGN KEY(user_id) REFERENCES clever_user(id) ON DELETE CASCADE
                )
                """);
        sql.add(
                """
                CREATE TABLE IF NOT EXISTS clever_role (
                  name VARCHAR(64) PRIMARY KEY,
                  scope_type VARCHAR(16) NOT NULL,
                  built_in BOOLEAN NOT NULL,
                  version BIGINT NOT NULL
                )
                """);
        sql.add(
                """
                CREATE TABLE IF NOT EXISTS clever_role_permission (
                  role_name VARCHAR(64) NOT NULL,
                  permission VARCHAR(128) NOT NULL,
                  PRIMARY KEY(role_name,permission),
                  FOREIGN KEY(role_name) REFERENCES clever_role(name) ON DELETE CASCADE
                )
                """);
        sql.add(
                """
                CREATE TABLE IF NOT EXISTS clever_user_role (
                  id VARCHAR(36) PRIMARY KEY,
                  user_id VARCHAR(36) NOT NULL,
                  role_name VARCHAR(64) NOT NULL,
                  scope_type VARCHAR(16) NOT NULL,
                  scope_id VARCHAR(64) NOT NULL,
                  granted_at BIGINT NOT NULL,
                  UNIQUE(user_id,role_name,scope_type,scope_id),
                  FOREIGN KEY(user_id) REFERENCES clever_user(id) ON DELETE CASCADE,
                  FOREIGN KEY(role_name) REFERENCES clever_role(name) ON DELETE CASCADE
                )
                """);
        sql.add(
                """
                CREATE TABLE IF NOT EXISTS clever_api_token (
                  jti VARCHAR(64) PRIMARY KEY,
                  subject VARCHAR(512) NOT NULL,
                  name VARCHAR(255) NOT NULL,
                  subject_name_hash CHAR(64) NOT NULL,
                  permissions_json TEXT NOT NULL,
                  teams_json TEXT,
                  is_admin BOOLEAN NOT NULL,
                  issued_at BIGINT NOT NULL,
                  expires_at BIGINT NOT NULL,
                  revoked_at BIGINT
                )
                """);
        sql.add(
                """
                CREATE TABLE IF NOT EXISTS clever_task_binding (
                  id VARCHAR(36) PRIMARY KEY,
                  provider_type VARCHAR(32) NOT NULL DEFAULT 'mcp_gateway',
                  gateway_id VARCHAR(36) NOT NULL,
                  upstream_task_id_enc TEXT NOT NULL,
                  creator_subject VARCHAR(512),
                  source_method VARCHAR(128) NOT NULL,
                  source_name VARCHAR(512),
                  source_entity_id VARCHAR(36),
                  source_entity_version BIGINT,
                  required_permission VARCHAR(128) NOT NULL,
                  visibility VARCHAR(16) NOT NULL,
                  team_id VARCHAR(64),
                  owner_id VARCHAR(64),
                  server_id VARCHAR(36),
                  created_at BIGINT NOT NULL,
                  expires_at BIGINT,
                  updated_at BIGINT NOT NULL,
                  upstream_updated_at BIGINT,
                  upstream_updated_at_seconds BIGINT,
                  upstream_updated_at_nanos INTEGER,
                  poll_interval_ms BIGINT,
                  next_poll_at BIGINT,
                  status_fingerprint VARCHAR(128),
                  poll_lease_owner VARCHAR(128),
                  poll_lease_until BIGINT,
                  FOREIGN KEY(gateway_id) REFERENCES clever_gateway(id) ON DELETE CASCADE,
                  FOREIGN KEY(server_id) REFERENCES clever_server(id) ON DELETE CASCADE
                )
                """);
        sql.add(
                """
                CREATE TABLE IF NOT EXISTS clever_import_status (
                  import_id VARCHAR(36) PRIMARY KEY,
                  subject_id VARCHAR(512) NOT NULL,
                  status VARCHAR(32) NOT NULL,
                  dry_run BOOLEAN NOT NULL,
                  conflict_strategy VARCHAR(16) NOT NULL,
                  total INTEGER NOT NULL,
                  processed INTEGER NOT NULL,
                  created_count INTEGER NOT NULL,
                  updated_count INTEGER NOT NULL,
                  skipped_count INTEGER NOT NULL,
                  failed_count INTEGER NOT NULL,
                  errors_json TEXT NOT NULL,
                  warnings_json TEXT NOT NULL,
                  started_at BIGINT NOT NULL,
                  updated_at BIGINT NOT NULL,
                  completed_at BIGINT
                )
                """);
        sql.add(
                """
                CREATE TABLE IF NOT EXISTS clever_audit_trail (
                  id VARCHAR(36) PRIMARY KEY,
                  timestamp BIGINT NOT NULL,
                  correlation_id VARCHAR(128) NOT NULL,
                  action VARCHAR(32) NOT NULL,
                  resource_type VARCHAR(64) NOT NULL,
                  resource_id VARCHAR(512),
                  resource_name VARCHAR(512),
                  user_id VARCHAR(512),
                  user_email VARCHAR(512),
                  team_id VARCHAR(64),
                  client_ip VARCHAR(255),
                  user_agent TEXT,
                  request_path VARCHAR(2048),
                  request_method VARCHAR(16),
                  auth_method VARCHAR(64),
                  data_classification VARCHAR(32),
                  requires_review BOOLEAN NOT NULL,
                  success BOOLEAN NOT NULL,
                  error_message TEXT,
                  context_json TEXT
                )
                """);
        sql.add(
                ("""
                CREATE TABLE IF NOT EXISTS clever_notification_event (
                  sequence %s,
                  event_type VARCHAR(64) NOT NULL,
                  required_permission VARCHAR(128) NOT NULL,
                  visibility VARCHAR(16) NOT NULL,
                  team_id VARCHAR(64),
                  owner_id VARCHAR(64),
                  subject_id VARCHAR(512),
                  gateway_id VARCHAR(36),
                  entity_id VARCHAR(64),
                  entity_key_enc TEXT,
                  server_ids_json TEXT NOT NULL,
                  payload_enc TEXT,
                  created_at BIGINT NOT NULL
                )
                """)
                        .formatted(dialect.generatedBigintPrimaryKey()));
        return List.copyOf(sql);
    }

    private static void addTaskRuntimeVersionPrecision(Connection connection, String table) throws SQLException {
        ensureColumn(connection, table, "upstream_updated_at_seconds", "BIGINT");
        ensureColumn(connection, table, "upstream_updated_at_nanos", "INTEGER");

        ArrayList<String> ids = new ArrayList<>();
        ArrayList<Long> millisValues = new ArrayList<>();
        try (PreparedStatement select = connection.prepareStatement("SELECT id,upstream_updated_at FROM " + table
                        + " WHERE upstream_updated_at IS NOT NULL"
                        + " AND (upstream_updated_at_seconds IS NULL OR upstream_updated_at_nanos IS NULL)");
                ResultSet rows = select.executeQuery()) {
            while (rows.next()) {
                ids.add(rows.getString("id"));
                millisValues.add(rows.getLong("upstream_updated_at"));
            }
        }

        try (PreparedStatement update = connection.prepareStatement("UPDATE " + table
                + " SET upstream_updated_at_seconds=?,upstream_updated_at_nanos=?"
                + " WHERE id=?"
                + " AND (upstream_updated_at_seconds IS NULL OR upstream_updated_at_nanos IS NULL)")) {
            for (int i = 0; i < ids.size(); i++) {
                long millis = millisValues.get(i);
                update.setLong(1, Math.floorDiv(millis, 1_000L));
                update.setInt(2, (int) (Math.floorMod(millis, 1_000L) * 1_000_000L));
                update.setString(3, ids.get(i));
                update.addBatch();
            }
            update.executeBatch();
        }
    }

    private void widenFederatedCatalogJsonColumns(Connection connection) throws SQLException {
        // PostgreSQL TEXT is already an unbounded large-value type for Clever's bounded payload sizes.
        // H2's TEXT is also large enough for development/test use. MySQL TEXT is limited to 64 KiB, while
        // CLEVER_UPSTREAM_MAX_RESPONSE_BYTES defaults to 16 MiB, so the federated JSON columns must be LONGTEXT.
        if (!"mysql".equalsIgnoreCase(dialect.id())) return;
        String large = dialect.largeTextType();
        alterMysqlColumn(connection, "clever_tool", "input_schema", large, false);
        alterMysqlColumn(connection, "clever_tool", "output_schema", large, true);
        alterMysqlColumn(connection, "clever_tool", "annotations", large, true);
        alterMysqlColumn(connection, "clever_tool", "meta", large, true);
        alterMysqlColumn(connection, "clever_tool", "descriptor_json", large, true);
        alterMysqlColumn(connection, "clever_resource", "meta", large, true);
        alterMysqlColumn(connection, "clever_resource", "descriptor_json", large, true);
        alterMysqlColumn(connection, "clever_prompt", "arguments_json", large, false);
        alterMysqlColumn(connection, "clever_prompt", "meta", large, true);
        alterMysqlColumn(connection, "clever_prompt", "descriptor_json", large, true);
    }

    private static void alterMysqlColumn(
            Connection connection, String table, String column, String type, boolean nullable) throws SQLException {
        execute(
                connection,
                "ALTER TABLE " + table + " MODIFY COLUMN " + column + " " + type + (nullable ? "" : " NOT NULL"));
    }

    private void createProviderTaskBindingTable(Connection connection) throws SQLException {
        execute(
                connection,
                """
                CREATE TABLE IF NOT EXISTS clever_provider_task_binding (
                  id VARCHAR(36) PRIMARY KEY,
                  provider_type VARCHAR(32) NOT NULL,
                  provider_id VARCHAR(512) NOT NULL,
                  provider_task_id_enc TEXT NOT NULL,
                  creator_subject VARCHAR(512),
                  source_method VARCHAR(128) NOT NULL,
                  source_name VARCHAR(1024),
                  source_entity_id VARCHAR(128),
                  source_entity_version BIGINT,
                  required_permission VARCHAR(128) NOT NULL,
                  visibility VARCHAR(16) NOT NULL,
                  team_id VARCHAR(64),
                  owner_id VARCHAR(64),
                  server_id VARCHAR(36),
                  created_at BIGINT NOT NULL,
                  expires_at BIGINT,
                  updated_at BIGINT NOT NULL,
                  upstream_updated_at BIGINT,
                  upstream_updated_at_seconds BIGINT,
                  upstream_updated_at_nanos INTEGER,
                  poll_interval_ms BIGINT,
                  next_poll_at BIGINT,
                  status_fingerprint VARCHAR(128),
                  poll_lease_owner VARCHAR(128),
                  poll_lease_until BIGINT,
                  FOREIGN KEY(server_id) REFERENCES clever_server(id) ON DELETE CASCADE
                )
                """);
        ensureIndex(
                connection,
                "idx_clever_provider_task_poll",
                "clever_provider_task_binding",
                false,
                "next_poll_at",
                "poll_lease_until");
        ensureIndex(
                connection,
                "idx_clever_provider_task_owner",
                "clever_provider_task_binding",
                false,
                "provider_type",
                "provider_id");
    }

    private void createAuditArchiveReceiptTable(Connection connection) throws SQLException {
        // Receipt rows are durable archive evidence and intentionally outlive source audit retention.
        // The acknowledgement API validates source-row existence/content before inserting a receipt; a
        // database FK would erase that evidence through cascade when the source row is later retained.
        execute(
                connection,
                """
                CREATE TABLE IF NOT EXISTS clever_audit_archive_receipt (
                  destination VARCHAR(128) NOT NULL,
                  audit_id VARCHAR(36) NOT NULL,
                  content_sha256 CHAR(64) NOT NULL,
                  archive_ref VARCHAR(2048),
                  archived_at BIGINT NOT NULL,
                  acknowledged_by VARCHAR(512) NOT NULL,
                  PRIMARY KEY(destination,audit_id)
                )
                """);
        ensureIndex(
                connection,
                "idx_clever_audit_archive_receipt_audit",
                "clever_audit_archive_receipt",
                false,
                "audit_id");
    }

    private void addCompatibilityColumns(Connection connection) throws SQLException {
        ensureColumn(connection, "clever_gateway", "auth_type", "VARCHAR(64) NOT NULL DEFAULT 'open'");
        ensureColumn(connection, "clever_gateway", "oauth_config_enc", "TEXT");
        ensureColumn(connection, "clever_resource", "uri_hash", "CHAR(64)");
        ensureColumn(connection, "clever_external_identity", "identity_hash", "CHAR(64)");
        ensureColumn(connection, "clever_api_token", "subject_name_hash", "CHAR(64)");
        ensureColumn(connection, "clever_task_binding", "server_id", "VARCHAR(36)");
        ensureColumn(connection, "clever_task_binding", "poll_interval_ms", "BIGINT");
        ensureColumn(connection, "clever_task_binding", "next_poll_at", "BIGINT");
        ensureColumn(connection, "clever_task_binding", "status_fingerprint", "VARCHAR(128)");
        ensureColumn(connection, "clever_task_binding", "poll_lease_owner", "VARCHAR(128)");
        ensureColumn(connection, "clever_task_binding", "poll_lease_until", "BIGINT");
    }

    private static void addProtocolIdentifierHashColumns(Connection connection) throws SQLException {
        ensureColumn(connection, "clever_tool", "name_hash", "CHAR(64)");
        ensureColumn(connection, "clever_prompt", "name_hash", "CHAR(64)");
    }

    private void backfillPortableHashes(Connection connection) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement(
                        "SELECT id,uri FROM clever_resource WHERE uri_hash IS NULL OR uri_hash=''");
                ResultSet rs = select.executeQuery();
                PreparedStatement update =
                        connection.prepareStatement("UPDATE clever_resource SET uri_hash=? WHERE id=?")) {
            while (rs.next()) {
                update.setString(1, StableKeyHash.sha256(rs.getString("uri")));
                update.setString(2, rs.getString("id"));
                update.addBatch();
            }
            update.executeBatch();
        }

        try (PreparedStatement select = connection.prepareStatement(
                        "SELECT issuer,subject FROM clever_external_identity WHERE identity_hash IS NULL OR identity_hash=''");
                ResultSet rs = select.executeQuery();
                PreparedStatement update = connection.prepareStatement(
                        "UPDATE clever_external_identity SET identity_hash=? WHERE issuer=? AND subject=?")) {
            while (rs.next()) {
                String issuer = rs.getString("issuer");
                String subject = rs.getString("subject");
                update.setString(1, StableKeyHash.composite(issuer, subject));
                update.setString(2, issuer);
                update.setString(3, subject);
                update.addBatch();
            }
            update.executeBatch();
        }

        try (PreparedStatement select = connection.prepareStatement(
                        "SELECT jti,subject,name FROM clever_api_token WHERE subject_name_hash IS NULL OR subject_name_hash=''");
                ResultSet rs = select.executeQuery();
                PreparedStatement update =
                        connection.prepareStatement("UPDATE clever_api_token SET subject_name_hash=? WHERE jti=?")) {
            while (rs.next()) {
                update.setString(1, StableKeyHash.composite(rs.getString("subject"), rs.getString("name")));
                update.setString(2, rs.getString("jti"));
                update.addBatch();
            }
            update.executeBatch();
        }
    }

    private static void backfillProtocolIdentifierHashes(Connection connection) throws SQLException {
        backfillTextHash(connection, "clever_tool", "name", "name_hash");
        backfillTextHash(connection, "clever_prompt", "name", "name_hash");
    }

    private static void backfillTextHash(Connection connection, String table, String sourceColumn, String hashColumn)
            throws SQLException {
        String selectSql = "SELECT id," + sourceColumn + " FROM " + table + " WHERE " + hashColumn + " IS NULL OR "
                + hashColumn + "=''";
        String updateSql = "UPDATE " + table + " SET " + hashColumn + "=? WHERE id=?";
        try (PreparedStatement select = connection.prepareStatement(selectSql);
                ResultSet rs = select.executeQuery();
                PreparedStatement update = connection.prepareStatement(updateSql)) {
            while (rs.next()) {
                update.setString(1, StableKeyHash.sha256(rs.getString(sourceColumn)));
                update.setString(2, rs.getString("id"));
                update.addBatch();
            }
            update.executeBatch();
        }
    }

    private void createIndexes(Connection connection) throws SQLException {
        ensureIndex(connection, "idx_clever_tool_gateway", "clever_tool", false, "gateway_id");
        ensureIndex(connection, "idx_clever_resource_gateway", "clever_resource", false, "gateway_id");
        ensureIndex(
                connection, "uq_clever_resource_gateway_uri_hash", "clever_resource", true, "gateway_id", "uri_hash");
        ensureIndex(connection, "idx_clever_prompt_gateway", "clever_prompt", false, "gateway_id");
        ensureIndex(connection, "uq_clever_external_identity_hash", "clever_external_identity", true, "identity_hash");
        ensureIndex(connection, "uq_clever_api_token_subject_name_hash", "clever_api_token", true, "subject_name_hash");
        ensureIndex(
                connection,
                "idx_clever_import_subject_updated",
                "clever_import_status",
                false,
                "subject_id",
                "updated_at");
        ensureIndex(connection, "idx_clever_import_completed", "clever_import_status", false, "completed_at");
        ensureIndex(connection, "idx_clever_audit_timestamp", "clever_audit_trail", false, "timestamp");
        ensureIndex(connection, "idx_clever_audit_actor", "clever_audit_trail", false, "user_id", "timestamp");
        ensureIndex(
                connection,
                "idx_clever_audit_resource",
                "clever_audit_trail",
                false,
                "resource_type",
                "resource_id",
                "timestamp");
        ensureIndex(connection, "idx_clever_audit_action", "clever_audit_trail", false, "action", "timestamp");
        ensureIndex(
                connection, "idx_clever_task_poll", "clever_task_binding", false, "next_poll_at", "poll_lease_until");
        ensureIndex(connection, "idx_clever_notification_created", "clever_notification_event", false, "created_at");
        ensureIndex(
                connection,
                "idx_clever_notification_scope",
                "clever_notification_event",
                false,
                "event_type",
                "visibility",
                "team_id");
    }

    private static void createProtocolIdentifierIndexes(Connection connection) throws SQLException {
        ensureIndex(connection, "uq_clever_tool_gateway_name_hash", "clever_tool", true, "gateway_id", "name_hash");
        ensureIndex(connection, "uq_clever_prompt_gateway_name_hash", "clever_prompt", true, "gateway_id", "name_hash");
    }

    private static void ensureForeignKeys(Connection connection) throws SQLException {
        ensureForeignKey(
                connection,
                "fk_clever_task_server",
                "clever_task_binding",
                "server_id",
                "clever_server",
                "id",
                "CASCADE");
    }

    private static void ensureForeignKey(
            Connection connection,
            String constraint,
            String table,
            String column,
            String referencedTable,
            String referencedColumn,
            String deleteRule)
            throws SQLException {
        if (foreignKeyExists(connection, table, column, referencedTable)) return;
        String sql = "ALTER TABLE " + table + " ADD CONSTRAINT " + constraint + " FOREIGN KEY(" + column
                + ") REFERENCES " + referencedTable + "(" + referencedColumn + ") ON DELETE " + deleteRule;
        try {
            execute(connection, sql);
        } catch (SQLException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/JdbcSchemaMigrator.java:1380", e);
            if (!foreignKeyExists(connection, table, column, referencedTable)) throw e;
        }
    }

    private static boolean foreignKeyExists(Connection connection, String table, String column, String referencedTable)
            throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String schema = metadataSchema(connection, metadata);
        for (String tableName : candidates(table)) {
            try (ResultSet rs = metadata.getImportedKeys(connection.getCatalog(), schema, tableName)) {
                while (rs.next()) {
                    if (column.equalsIgnoreCase(rs.getString("FKCOLUMN_NAME"))
                            && referencedTable.equalsIgnoreCase(rs.getString("PKTABLE_NAME"))) return true;
                }
            }
        }
        return false;
    }

    static void ensureColumn(Connection connection, String table, String column, String definition)
            throws SQLException {
        if (columnExists(connection, table, column)) return;
        String sql = "ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition;
        try {
            execute(connection, sql);
        } catch (SQLException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/JdbcSchemaMigrator.java:1408", e);
            if (!columnExists(connection, table, column)) throw e;
        }
    }

    static void ensureIndex(Connection connection, String index, String table, boolean unique, String... columns)
            throws SQLException {
        if (indexExists(connection, table, index)) return;
        String sql = "CREATE " + (unique ? "UNIQUE " : "") + "INDEX " + index + " ON " + table + "("
                + String.join(",", columns) + ")";
        try {
            execute(connection, sql);
        } catch (SQLException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/JdbcSchemaMigrator.java:1422", e);
            if (!indexExists(connection, table, index)) throw e;
        }
    }

    private static boolean tableExists(Connection connection, String table) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String schema = metadataSchema(connection, metadata);
        for (String tableName : candidates(table)) {
            try (ResultSet rs =
                    metadata.getTables(connection.getCatalog(), schema, tableName, new String[] {"TABLE"})) {
                while (rs.next()) {
                    String found = rs.getString("TABLE_NAME");
                    if (found != null && table.equalsIgnoreCase(found)) return true;
                }
            }
        }
        return false;
    }

    private static boolean columnExists(Connection connection, String table, String column) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String schema = metadataSchema(connection, metadata);
        for (String tableName : candidates(table)) {
            try (ResultSet rs = metadata.getColumns(connection.getCatalog(), schema, tableName, null)) {
                while (rs.next()) {
                    if (column.equalsIgnoreCase(rs.getString("COLUMN_NAME"))) return true;
                }
            }
        }
        return false;
    }

    private static boolean indexExists(Connection connection, String table, String index) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        String schema = metadataSchema(connection, metadata);
        for (String tableName : candidates(table)) {
            try (ResultSet rs = metadata.getIndexInfo(connection.getCatalog(), schema, tableName, false, false)) {
                while (rs.next()) {
                    String found = rs.getString("INDEX_NAME");
                    if (found != null && index.equalsIgnoreCase(found)) return true;
                }
            }
        }
        return false;
    }

    private static String metadataSchema(Connection connection, DatabaseMetaData metadata) throws SQLException {
        // MySQL models a database as a JDBC catalog and reports no useful schema. PostgreSQL/H2 use schemas;
        // constraining metadata to the active schema avoids falsely matching an identically named table elsewhere.
        if (!metadata.supportsSchemasInTableDefinitions()) return null;
        String schema = connection.getSchema();
        return schema == null || schema.isBlank() ? null : schema;
    }

    private static List<String> candidates(String identifier) {
        return List.of(identifier, identifier.toUpperCase(Locale.ROOT), identifier.toLowerCase(Locale.ROOT));
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    @FunctionalInterface
    private interface PreparedStatementBinder {
        void bind(PreparedStatement statement) throws SQLException;
    }

    @FunctionalInterface
    private interface SqlBooleanSupplier {
        boolean getAsBoolean() throws SQLException;
    }
}

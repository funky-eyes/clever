package icu.funkye.clever.persistence;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.SQLExceptionOverride;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.security.SecretCipher;

import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ServiceLoader;

/** JDBC/Hikari adapter for the storage backend SPI. */
public final class JdbcStorageBackend implements StorageBackend {
    private static final Object TRANSACTION_AUTHORITY = new Object();
    private final HikariDataSource dataSource;
    private final DatabaseDialect dialect;
    private final StoreRegistry stores;

    public JdbcStorageBackend(CleverConfig config, SecretCipher secretCipher) throws Exception {
        this(config, secretCipher, PlatformRuntimeMetrics.disabled());
    }

    public JdbcStorageBackend(CleverConfig config, SecretCipher secretCipher, PlatformRuntimeMetrics metrics)
            throws Exception {
        PlatformRuntimeMetrics runtimeMetrics = metrics == null ? PlatformRuntimeMetrics.disabled() : metrics;
        HikariConfig hikari = new HikariConfig();
        hikari.setPoolName("clever-jdbc");
        hikari.setJdbcUrl(config.databaseUrl());
        hikari.setUsername(config.databaseUser());
        hikari.setPassword(config.databasePassword());
        hikari.setMaximumPoolSize(config.databaseMaxPoolSize());
        hikari.setMinimumIdle(Math.min(2, config.databaseMaxPoolSize()));
        hikari.setAutoCommit(true);
        hikari.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
        hikari.setConnectionTimeout(10_000);
        hikari.setValidationTimeout(5_000);
        hikari.setExceptionOverride(new SQLExceptionOverride() {
            @java.lang.Override
            public SQLExceptionOverride.Override adjudicate(java.sql.SQLException error) {
                String state = error.getSQLState();
                // H2 uses vendor SQL states for a closed database and broken connection. Hikari's
                // default SQLState classes do not evict them, so a restarted H2 server can otherwise
                // leave the pool repeatedly handing out dead connections.
                return "90067".equals(state) || "90121".equals(state)
                        ? SQLExceptionOverride.Override.MUST_EVICT
                        : SQLExceptionOverride.Override.CONTINUE_EVICT;
            }
        });
        this.dataSource = new HikariDataSource(hikari);
        try {
            try (Connection connection = dataSource.getConnection()) {
                this.dialect = DatabaseDialectResolver.resolve(connection, config.databaseDialect());
            }
            new JdbcSchemaMigrator(dataSource, dialect).migrate();
            runtimeMetrics.registerJdbcPoolSnapshotSupplier(() -> {
                var pool = dataSource.getHikariPoolMXBean();
                if (pool == null) return null;
                return new PlatformRuntimeMetrics.JdbcPoolSnapshot(
                        pool.getActiveConnections(),
                        pool.getIdleConnections(),
                        pool.getTotalConnections(),
                        pool.getThreadsAwaitingConnection());
            });
            JdbcStoreContext context = new JdbcStoreContext(
                    new JdbcMetricsDataSource(dataSource, runtimeMetrics, TRANSACTION_AUTHORITY),
                    dialect,
                    secretCipher);
            StoreRegistry.Builder builder = StoreRegistry.builder();
            for (JdbcStoreModule module : storeModules()) module.register(builder, context);
            this.stores = builder.build();
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/persistence/JdbcStorageBackend.java:62", e);
            dataSource.close();
            throw e;
        }
    }

    /** Only a DataSource created by this factory is trusted for cross-store transactional fences. */
    public static boolean isAuthoritativeTransactionDomain(javax.sql.DataSource source) {
        return source instanceof JdbcMetricsDataSource managed && managed.hasAuthority(TRANSACTION_AUTHORITY);
    }

    private static List<JdbcStoreModule> storeModules() {
        LinkedHashMap<String, JdbcStoreModule> modules = new LinkedHashMap<>();
        registerModule(modules, new CoreJdbcStoreModule());
        for (JdbcStoreModule module : ServiceLoader.load(JdbcStoreModule.class)) registerModule(modules, module);
        return List.copyOf(modules.values());
    }

    static void registerModule(Map<String, JdbcStoreModule> modules, JdbcStoreModule module) {
        if (module == null) throw new IllegalStateException("JDBC store module must not be null");
        String raw = module.id();
        String id = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (id.isBlank() || id.length() > 128 || !id.matches("[a-z0-9][a-z0-9._-]*")) {
            throw new IllegalStateException("Invalid JDBC store module id: " + raw);
        }
        JdbcStoreModule previous = modules.putIfAbsent(id, module);
        if (previous != null && previous.getClass() != module.getClass()) {
            throw new IllegalStateException("Duplicate JDBC store module id '" + id + "': "
                    + previous.getClass().getName() + " and "
                    + module.getClass().getName());
        }
    }

    @Override
    public String backendType() {
        return "jdbc";
    }

    @Override
    public String dialect() {
        return dialect.id();
    }

    @Override
    public StoreRegistry stores() {
        return stores;
    }

    @Override
    public void close() {
        dataSource.close();
    }
}

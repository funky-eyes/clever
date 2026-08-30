from pathlib import Path

BASE = "55b1d005f8a6bfb0fe278005677b7c9b5d10e55a"

def read(path):
    return Path(path).read_text()

def write(path, content):
    p = Path(path)
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(content)

def replace(path, old, new):
    text = read(path)
    if old not in text:
        raise SystemExit(f"anchor not found in {path}: {old[:120]!r}")
    if text.count(old) != 1:
        raise SystemExit(f"anchor not unique in {path}: count={text.count(old)}")
    write(path, text.replace(old, new))

write("core/src/main/java/icu/funkye/clever/mcpapps/McpAppsSettings.java", r'''package icu.funkye.clever.mcpapps;

import java.time.Duration;

/** Environment-backed MCP Apps settings kept out of the core gateway configuration surface. */
public record McpAppsSettings(
        boolean enabled,
        Duration sessionTtl,
        Duration cleanupInterval,
        int cleanupBatchSize,
        int cleanupMaxBatchesPerRun) {

    private static final Duration MAX_SESSION_TTL = Duration.ofMinutes(30);

    public McpAppsSettings {
        if (sessionTtl == null || sessionTtl.isZero() || sessionTtl.isNegative()
                || sessionTtl.compareTo(MAX_SESSION_TTL) > 0) {
            throw new IllegalArgumentException("MCP Apps session TTL must be > 0 and <= 30 minutes");
        }
        if (cleanupInterval == null || cleanupInterval.isZero() || cleanupInterval.isNegative()) {
            throw new IllegalArgumentException("MCP Apps cleanup interval must be positive");
        }
        if (cleanupBatchSize <= 0 || cleanupBatchSize > 10_000) {
            throw new IllegalArgumentException("MCP Apps cleanup batch size must be between 1 and 10000");
        }
        if (cleanupMaxBatchesPerRun <= 0 || cleanupMaxBatchesPerRun > 100) {
            throw new IllegalArgumentException("MCP Apps cleanup max batches must be between 1 and 100");
        }
    }

    public static McpAppsSettings fromSystem() {
        return new McpAppsSettings(
                bool("CLEVER_MCP_APPS_ENABLED", false),
                Duration.ofSeconds(integer("CLEVER_MCP_APPS_SESSION_TTL_SECONDS", 900)),
                Duration.ofSeconds(integer("CLEVER_MCP_APPS_SESSION_CLEANUP_INTERVAL_SECONDS", 300)),
                integer("CLEVER_MCP_APPS_SESSION_CLEANUP_BATCH_SIZE", 1000),
                integer("CLEVER_MCP_APPS_SESSION_CLEANUP_MAX_BATCHES", 10));
    }

    private static boolean bool(String name, boolean fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : Boolean.parseBoolean(value.trim());
    }

    private static int integer(String name, int fallback) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) return fallback;
        try { return Integer.parseInt(value.trim()); }
        catch (NumberFormatException e) { throw new IllegalArgumentException(name + " must be an integer", e); }
    }
}
''')

write("core/src/main/java/icu/funkye/clever/persistence/McpAppsJdbcModule.java", r'''package icu.funkye.clever.persistence;

import icu.funkye.clever.mcpapps.AppBridgeSessionStore;
import icu.funkye.clever.mcpapps.JdbcAppBridgeSessionStore;

/** Runtime store registration for MCP Apps. The historical AppBridge table remains a core migration. */
public final class McpAppsJdbcModule implements JdbcStoreModule {
    @Override public String id() { return "mcp_apps"; }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        stores.add(AppBridgeSessionStore.class, new JdbcAppBridgeSessionStore(context.dataSource()));
    }
}
''')

replace(
    "core/src/main/resources/META-INF/services/icu.funkye.clever.persistence.JdbcStoreModule",
    "icu.funkye.clever.persistence.GrpcJdbcModule\n\nicu.funkye.clever.persistence.OAuthJdbcModule\n",
    "icu.funkye.clever.persistence.GrpcJdbcModule\nicu.funkye.clever.persistence.McpAppsJdbcModule\n\nicu.funkye.clever.persistence.OAuthJdbcModule\n")

replace(
    "core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeSessionStore.java",
    "    boolean deleteOwned(String id, String principalSubject) throws Exception;\n",
    "    boolean deleteOwned(String id, String principalSubject) throws Exception;\n\n"
    "    /** Delete at most {@code limit} immutable sessions whose expiry is not later than {@code now}. */\n"
    "    int deleteExpired(long now, int limit) throws Exception;\n")

replace(
    "core/src/main/java/icu/funkye/clever/mcpapps/JdbcAppBridgeSessionStore.java",
    "import java.sql.ResultSet;\nimport java.util.Optional;\n",
    "import java.sql.ResultSet;\nimport java.util.ArrayList;\nimport java.util.List;\nimport java.util.Optional;\n")

replace(
    "core/src/main/java/icu/funkye/clever/mcpapps/JdbcAppBridgeSessionStore.java",
    "    private static AppBridgeSession read(ResultSet rs) throws Exception {\n",
    r'''    @Override
    public int deleteExpired(long now, int limit) throws Exception {
        if (limit <= 0 || limit > 10_000) throw new IllegalArgumentException("limit must be between 1 and 10000");
        try (var connection = dataSource.getConnection()) {
            boolean oldAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                List<String> ids = new ArrayList<>();
                try (PreparedStatement select = connection.prepareStatement(
                        "SELECT id FROM clever_appbridge_session WHERE expires_at<=? ORDER BY expires_at,id LIMIT ?")) {
                    select.setLong(1, now);
                    select.setInt(2, limit);
                    try (ResultSet rs = select.executeQuery()) {
                        while (rs.next()) ids.add(rs.getString(1));
                    }
                }
                if (ids.isEmpty()) {
                    connection.commit();
                    return 0;
                }
                String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
                int deleted;
                try (PreparedStatement delete = connection.prepareStatement(
                        "DELETE FROM clever_appbridge_session WHERE id IN (" + placeholders + ") AND expires_at<=?")) {
                    int index = 1;
                    for (String id : ids) delete.setString(index++, id);
                    delete.setLong(index, now);
                    deleted = delete.executeUpdate();
                }
                connection.commit();
                return deleted;
            } catch (Exception e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(oldAutoCommit);
            }
        }
    }

    private static AppBridgeSession read(ResultSet rs) throws Exception {
''')

write("core/src/main/java/icu/funkye/clever/mcpapps/AppBridgeSessionCleanupService.java", r'''package icu.funkye.clever.mcpapps;

import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Bounded, replica-safe cleanup of expired immutable AppBridge session rows. */
public final class AppBridgeSessionCleanupService implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(AppBridgeSessionCleanupService.class);

    private final AppBridgeSessionStore store;
    private final McpAppsSettings settings;
    private final LongSupplier clock;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean started = new AtomicBoolean();

    public AppBridgeSessionCleanupService(AppBridgeSessionStore store, McpAppsSettings settings) {
        this(store, settings, System::currentTimeMillis);
    }

    AppBridgeSessionCleanupService(AppBridgeSessionStore store, McpAppsSettings settings, LongSupplier clock) {
        this.store = Objects.requireNonNull(store, "store");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.scheduler = settings.enabled()
                ? Executors.newSingleThreadScheduledExecutor(task -> Thread.ofPlatform()
                        .daemon(true).name("clever-mcp-apps-cleanup").unstarted(task))
                : null;
    }

    public void start() {
        if (!settings.enabled() || !started.compareAndSet(false, true)) return;
        long delay = settings.cleanupInterval().toMillis();
        scheduler.scheduleWithFixedDelay(this::runSafely, delay, delay, TimeUnit.MILLISECONDS);
        LOG.info("MCP Apps session cleanup enabled: ttl={}, interval={}, batchSize={}, maxBatchesPerRun={}",
                settings.sessionTtl(), settings.cleanupInterval(), settings.cleanupBatchSize(),
                settings.cleanupMaxBatchesPerRun());
    }

    int runOnce() throws Exception {
        if (!settings.enabled()) return 0;
        long now = clock.getAsLong();
        int total = 0;
        for (int batch = 0; batch < settings.cleanupMaxBatchesPerRun(); batch++) {
            int deleted = store.deleteExpired(now, settings.cleanupBatchSize());
            if (deleted < 0 || deleted > settings.cleanupBatchSize()) {
                throw new IllegalStateException("AppBridge store returned invalid cleanup count: " + deleted);
            }
            total += deleted;
            if (deleted < settings.cleanupBatchSize()) break;
        }
        return total;
    }

    private void runSafely() {
        try {
            int deleted = runOnce();
            if (deleted > 0) LOG.info("Deleted {} expired MCP Apps AppBridge sessions", deleted);
        } catch (Exception e) {
            LOG.warn("MCP Apps session cleanup failed; the next scheduled run will retry", e);
        }
    }

    @Override
    public void close() {
        if (scheduler == null) return;
        scheduler.shutdownNow();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warn("MCP Apps cleanup worker did not stop within 5 seconds");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warn("Interrupted while waiting for the MCP Apps cleanup worker to stop");
        }
    }
}
''')

replace(
    "core/src/main/java/icu/funkye/clever/persistence/JdbcSchemaMigrator.java",
    "                        new JdbcMigration(8, \"durable MCP Apps AppBridge sessions\",\n                                JdbcSchemaMigrator.this::createAppBridgeSessionTable));",
    "                        new JdbcMigration(8, \"durable MCP Apps AppBridge sessions\",\n                                JdbcSchemaMigrator.this::createAppBridgeSessionTable),\n"
    "                        new JdbcMigration(9, \"MCP Apps AppBridge expiry index\", connection ->\n"
    "                                ensureIndex(connection, \"idx_clever_appbridge_expiry\",\n"
    "                                        \"clever_appbridge_session\", false, \"expires_at\")));" )

# Keep schema-history regression tests aligned with the intentional core migration advancement.
p = "core/src/test/java/icu/funkye/clever/persistence/JdbcSchemaMigratorTest.java"
text = read(p)
text = text.replace("isEqualTo(8)", "isEqualTo(9)")
text = text.replace("containsExactly(1, 2, 3, 4, 5, 6, 7, 8)", "containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9)")
write(p, text)

# Add cleanup behavior to the existing JDBC integration test.
p = "core/src/test/java/icu/funkye/clever/mcpapps/JdbcAppBridgeSessionStoreTest.java"
text = read(p)
anchor = "    @Test\n    void serviceIsDisabledByDefaultAndCreatesOpaqueBoundSessionsOnlyWhenEnabled() throws Exception {"
if anchor not in text:
    raise SystemExit("JDBC AppBridge test anchor missing")
extra = r'''    @Test
    void expiredCleanupIsBoundedAndNeverDeletesActiveRows() throws Exception {
        store.create(new AppBridgeSession("expired-1", "u", "h", "s", "ui://one", 1, 10));
        store.create(new AppBridgeSession("expired-2", "u", "h", "s", "ui://two", 1, 20));
        store.create(new AppBridgeSession("active", "u", "h", "s", "ui://active", 1, 100));

        assertThat(store.deleteExpired(50, 1)).isEqualTo(1);
        assertThat(store.findActive("active", "u", "h", 50)).isPresent();
        assertThat(store.deleteExpired(50, 10)).isEqualTo(1);
        assertThat(store.findActive("active", "u", "h", 50)).isPresent();
        assertThat(store.deleteExpired(50, 10)).isZero();
    }

'''
text = text.replace(anchor, extra + anchor)
write(p, text)

write("core/src/test/java/icu/funkye/clever/mcpapps/AppBridgeSessionCleanupServiceTest.java", r'''package icu.funkye.clever.mcpapps;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class AppBridgeSessionCleanupServiceTest {
    @Test
    void cleanupIsDisabledWithTheFeatureAndBoundedWhenEnabled() throws Exception {
        RecordingStore store = new RecordingStore(3, 3, 1);
        McpAppsSettings disabled = new McpAppsSettings(false, Duration.ofMinutes(15), Duration.ofMinutes(5), 3, 4);
        try (AppBridgeSessionCleanupService service = new AppBridgeSessionCleanupService(store, disabled, () -> 100L)) {
            assertThat(service.runOnce()).isZero();
            assertThat(store.calls).isZero();
        }

        McpAppsSettings enabled = new McpAppsSettings(true, Duration.ofMinutes(15), Duration.ofMinutes(5), 3, 4);
        try (AppBridgeSessionCleanupService service = new AppBridgeSessionCleanupService(store, enabled, () -> 1234L)) {
            assertThat(service.runOnce()).isEqualTo(7);
            assertThat(store.calls).isEqualTo(3);
            assertThat(store.lastNow).isEqualTo(1234L);
        }
    }

    private static final class RecordingStore implements AppBridgeSessionStore {
        private final ArrayDeque<Integer> results = new ArrayDeque<>();
        private int calls;
        private long lastNow;
        private RecordingStore(Integer... values) { java.util.Collections.addAll(results, values); }
        @Override public AppBridgeSession create(AppBridgeSession session) { return session; }
        @Override public Optional<AppBridgeSession> findActive(String id, String subject, String host, long now) { return Optional.empty(); }
        @Override public boolean deleteOwned(String id, String subject) { return false; }
        @Override public int deleteExpired(long now, int limit) {
            calls++;
            lastNow = now;
            return results.isEmpty() ? 0 : results.removeFirst();
        }
    }
}
''')

write("core/src/test/java/icu/funkye/clever/mcpapps/McpAppsSettingsTest.java", r'''package icu.funkye.clever.mcpapps;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class McpAppsSettingsTest {
    @Test
    void rejectsUnboundedOrInvalidOperationalSettings() {
        assertThatThrownBy(() -> new McpAppsSettings(true, Duration.ofMinutes(31), Duration.ofMinutes(5), 1000, 10))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("30 minutes");
        assertThatThrownBy(() -> new McpAppsSettings(true, Duration.ofMinutes(15), Duration.ZERO, 1000, 10))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("cleanup interval");
        assertThatThrownBy(() -> new McpAppsSettings(true, Duration.ofMinutes(15), Duration.ofMinutes(5), 10001, 10))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("batch size");
        assertThatThrownBy(() -> new McpAppsSettings(true, Duration.ofMinutes(15), Duration.ofMinutes(5), 1000, 101))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("max batches");
    }
}
''')

# Wire cleanup into application lifecycle. Policy/API wiring intentionally lands in the next isolated product slice.
p = "core/src/main/java/icu/funkye/clever/CleverApplication.java"
text = read(p)
text = text.replace(
    "import icu.funkye.clever.mcp.McpGatewayHandler;\n",
    "import icu.funkye.clever.mcp.McpGatewayHandler;\n"
    "import icu.funkye.clever.mcpapps.AppBridgeSessionCleanupService;\n"
    "import icu.funkye.clever.mcpapps.AppBridgeSessionStore;\n"
    "import icu.funkye.clever.mcpapps.McpAppsSettings;\n")
text = text.replace(
    "        PluginRegistry plugins = PluginRegistry.discoverFromSystem();\n",
    "        PluginRegistry plugins = PluginRegistry.discoverFromSystem();\n"
    "        McpAppsSettings mcpAppsSettings = McpAppsSettings.fromSystem();\n"
    "        AppBridgeSessionCleanupService appBridgeCleanup = new AppBridgeSessionCleanupService(\n"
    "                stores.require(AppBridgeSessionStore.class), mcpAppsSettings);\n")
text = text.replace(
    "            subscriptions.close();\n            auditRetention.close();\n",
    "            subscriptions.close();\n            auditRetention.close();\n            appBridgeCleanup.close();\n", 1)
text = text.replace(
    "            auditRetention.start();\n",
    "            auditRetention.start();\n            appBridgeCleanup.start();\n")
# catch block has its own close sequence.
needle = "            subscriptions.close();\n            auditRetention.close();\n            try { server.close(); } finally {"
if needle in text:
    text = text.replace(needle,
        "            subscriptions.close();\n            auditRetention.close();\n            appBridgeCleanup.close();\n            try { server.close(); } finally {", 1)
write(p, text)

print("materialized MCP Apps runtime foundation")

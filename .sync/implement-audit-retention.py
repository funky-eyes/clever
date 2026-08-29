from pathlib import Path

root = Path('.')

(root / 'core/src/main/java/icu/funkye/clever/audit/AuditRetentionSettings.java').write_text('''package icu.funkye.clever.audit;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;

/** Explicit, bounded retention policy for durable compliance audit records. */
public record AuditRetentionSettings(
        boolean enabled,
        Duration retention,
        Duration interval,
        int batchSize,
        int maxBatchesPerRun) {

    private static final Duration MAX_RETENTION = Duration.ofDays(3650);
    private static final Duration MIN_INTERVAL = Duration.ofSeconds(1);
    private static final Duration MAX_INTERVAL = Duration.ofDays(1);

    public AuditRetentionSettings {
        Objects.requireNonNull(retention, "retention");
        Objects.requireNonNull(interval, "interval");
        if (enabled) {
            if (retention.isZero() || retention.isNegative() || retention.compareTo(MAX_RETENTION) > 0) {
                throw new IllegalArgumentException("Audit retention must be between 1ms and 3650d when enabled");
            }
        } else if (!retention.isZero()) {
            throw new IllegalArgumentException("Disabled audit retention must use a zero retention period");
        }
        if (interval.compareTo(MIN_INTERVAL) < 0 || interval.compareTo(MAX_INTERVAL) > 0) {
            throw new IllegalArgumentException("Audit retention interval must be between 1s and 24h");
        }
        if (batchSize <= 0 || batchSize > 5000) {
            throw new IllegalArgumentException("Audit retention batch size must be between 1 and 5000");
        }
        if (maxBatchesPerRun <= 0 || maxBatchesPerRun > 100) {
            throw new IllegalArgumentException("Audit retention max batches must be between 1 and 100");
        }
    }

    public static AuditRetentionSettings fromSystem() {
        return from(System.getenv());
    }

    static AuditRetentionSettings from(Map<String, String> env) {
        Objects.requireNonNull(env, "env");
        String retentionDays = nonBlank(env.get("CLEVER_AUDIT_RETENTION_DAYS"));
        if (retentionDays == null) return disabled();
        int days = integer(retentionDays, "CLEVER_AUDIT_RETENTION_DAYS");
        if (days <= 0 || days > 3650) {
            throw new IllegalArgumentException("CLEVER_AUDIT_RETENTION_DAYS must be between 1 and 3650");
        }
        int intervalSeconds = integer(env, "CLEVER_AUDIT_RETENTION_INTERVAL_SECONDS", 300);
        int batchSize = integer(env, "CLEVER_AUDIT_RETENTION_BATCH_SIZE", 500);
        int maxBatches = integer(env, "CLEVER_AUDIT_RETENTION_MAX_BATCHES", 20);
        return new AuditRetentionSettings(true, Duration.ofDays(days), Duration.ofSeconds(intervalSeconds),
                batchSize, maxBatches);
    }

    public static AuditRetentionSettings disabled() {
        return new AuditRetentionSettings(false, Duration.ZERO, Duration.ofMinutes(5), 500, 20);
    }

    private static int integer(Map<String, String> env, String name, int fallback) {
        String value = nonBlank(env.get(name));
        return value == null ? fallback : integer(value, name);
    }

    private static int integer(String value, String name) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be an integer", e);
        }
    }

    private static String nonBlank(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
''')

(root / 'core/src/main/java/icu/funkye/clever/audit/AuditRetentionService.java').write_text('''package icu.funkye.clever.audit;

import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Bounded background deletion of audit records older than an explicitly configured retention window. */
public final class AuditRetentionService implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(AuditRetentionService.class);

    private final AuditTrailStore store;
    private final AuditRetentionSettings settings;
    private final LongSupplier clock;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean started = new AtomicBoolean();

    public AuditRetentionService(AuditTrailStore store, AuditRetentionSettings settings) {
        this(store, settings, System::currentTimeMillis);
    }

    AuditRetentionService(AuditTrailStore store, AuditRetentionSettings settings, LongSupplier clock) {
        this.store = Objects.requireNonNull(store, "store");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.scheduler = settings.enabled()
                ? Executors.newSingleThreadScheduledExecutor(task -> Thread.ofPlatform()
                        .daemon(true).name("clever-audit-retention").unstarted(task))
                : null;
    }

    public void start() {
        if (!settings.enabled() || !started.compareAndSet(false, true)) return;
        long delayMillis = settings.interval().toMillis();
        scheduler.scheduleWithFixedDelay(this::runSafely, delayMillis, delayMillis, TimeUnit.MILLISECONDS);
        LOG.info("Audit retention enabled: retention={}, interval={}, batchSize={}, maxBatchesPerRun={}",
                settings.retention(), settings.interval(), settings.batchSize(), settings.maxBatchesPerRun());
    }

    int runOnce() throws Exception {
        if (!settings.enabled()) return 0;
        long now = clock.getAsLong();
        long retentionMillis = settings.retention().toMillis();
        long cutoff = now <= retentionMillis ? 0L : now - retentionMillis;
        int total = 0;
        for (int batch = 0; batch < settings.maxBatchesPerRun(); batch++) {
            int deleted = store.deleteOlderThan(cutoff, settings.batchSize());
            if (deleted < 0 || deleted > settings.batchSize()) {
                throw new IllegalStateException("Audit store returned an invalid retention delete count: " + deleted);
            }
            total += deleted;
            if (deleted < settings.batchSize()) break;
        }
        return total;
    }

    private void runSafely() {
        try {
            int deleted = runOnce();
            if (deleted > 0) LOG.info("Deleted {} expired audit records", deleted);
        } catch (Throwable t) {
            LOG.warn("Audit retention cleanup failed; the next scheduled run will retry", t);
        }
    }

    @Override
    public void close() {
        if (scheduler != null) scheduler.shutdownNow();
    }
}
''')

store_path = root / 'core/src/main/java/icu/funkye/clever/audit/AuditTrailStore.java'
store = store_path.read_text()
store_needle = '    List<AuditRecord> search(AuditQuery query) throws Exception;\n'
store_addition = '''    List<AuditRecord> search(AuditQuery query) throws Exception;

    /**
     * Delete at most {@code limit} records whose timestamp is strictly older than {@code cutoffExclusive}.
     * Implementations must never delete newer records and must return a count between zero and {@code limit}.
     */
    default int deleteOlderThan(long cutoffExclusive, int limit) throws Exception {
        throw new UnsupportedOperationException("Audit retention is not supported by this store");
    }
'''
if store_needle not in store:
    raise SystemExit('AuditTrailStore insertion point not found')
store_path.write_text(store.replace(store_needle, store_addition, 1))

jdbc_path = root / 'core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcAuditTrailStore.java'
jdbc = jdbc_path.read_text()
jdbc_needle = '    private static void bind(PreparedStatement statement, int index, Object value) throws Exception {\n'
jdbc_addition = '''    @Override
    public int deleteOlderThan(long cutoffExclusive, int limit) throws Exception {
        if (cutoffExclusive < 0) throw new IllegalArgumentException("cutoffExclusive must be >= 0");
        if (limit <= 0 || limit > 5000) throw new IllegalArgumentException("limit must be between 1 and 5000");
        try (Connection connection = dataSource.getConnection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            if (originalAutoCommit) connection.setAutoCommit(false);
            try {
                List<String> ids = new ArrayList<>(limit);
                try (PreparedStatement select = connection.prepareStatement(
                        "SELECT id FROM clever_audit_trail WHERE timestamp<? ORDER BY timestamp ASC,id ASC LIMIT ?")) {
                    select.setLong(1, cutoffExclusive);
                    select.setInt(2, limit);
                    try (ResultSet rows = select.executeQuery()) {
                        while (rows.next()) ids.add(rows.getString(1));
                    }
                }
                if (ids.isEmpty()) {
                    connection.commit();
                    return 0;
                }
                String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
                String deleteSql = "DELETE FROM clever_audit_trail WHERE timestamp<? AND id IN (" + placeholders + ")";
                int deleted;
                try (PreparedStatement delete = connection.prepareStatement(deleteSql)) {
                    delete.setLong(1, cutoffExclusive);
                    for (int i = 0; i < ids.size(); i++) delete.setString(i + 2, ids.get(i));
                    deleted = delete.executeUpdate();
                }
                connection.commit();
                return deleted;
            } catch (Exception e) {
                try {
                    connection.rollback();
                } catch (Exception rollbackFailure) {
                    e.addSuppressed(rollbackFailure);
                }
                throw e;
            } finally {
                if (originalAutoCommit && !connection.getAutoCommit()) connection.setAutoCommit(true);
            }
        }
    }

'''
if jdbc_needle not in jdbc:
    raise SystemExit('JdbcAuditTrailStore insertion point not found')
jdbc_path.write_text(jdbc.replace(jdbc_needle, jdbc_addition + jdbc_needle, 1))

app_path = root / 'core/src/main/java/icu/funkye/clever/CleverApplication.java'
app = app_path.read_text()
app = app.replace('import icu.funkye.clever.audit.AuditTrailService;\n',
                  'import icu.funkye.clever.audit.AuditRetentionService;\nimport icu.funkye.clever.audit.AuditRetentionSettings;\nimport icu.funkye.clever.audit.AuditTrailService;\n', 1)
app_needle = '        AuditTrailService audit = new AuditTrailService(auditStore, identities, platformMetrics);\n'
app_addition = app_needle + '        AuditRetentionService auditRetention = new AuditRetentionService(auditStore, AuditRetentionSettings.fromSystem());\n'
if app_needle not in app:
    raise SystemExit('CleverApplication audit insertion point not found')
app = app.replace(app_needle, app_addition, 1)
shutdown = '            subscriptions.close();\n            try { server.close(); } finally {\n'
shutdown_replacement = '            subscriptions.close();\n            auditRetention.close();\n            try { server.close(); } finally {\n'
if app.count(shutdown) != 2:
    raise SystemExit(f'Expected two CleverApplication shutdown blocks, found {app.count(shutdown)}')
app = app.replace(shutdown, shutdown_replacement)
start_needle = '            server.start();\n            LOG.info("Clever started: tcpPort={}, http3Port={}, workerThreads={}, protocol={}, storage={}/{}, management={}",\n'
start_replacement = '            server.start();\n            auditRetention.start();\n            LOG.info("Clever started: tcpPort={}, http3Port={}, workerThreads={}, protocol={}, storage={}/{}, management={}",\n'
if start_needle not in app:
    raise SystemExit('CleverApplication server start insertion point not found')
app_path.write_text(app.replace(start_needle, start_replacement, 1))

(root / 'core/src/test/java/icu/funkye/clever/audit/AuditRetentionSettingsTest.java').write_text('''package icu.funkye.clever.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AuditRetentionSettingsTest {
    @Test
    void retentionIsDisabledUnlessTheRetentionWindowIsExplicitlyConfigured() {
        AuditRetentionSettings settings = AuditRetentionSettings.from(Map.of(
                "CLEVER_AUDIT_RETENTION_BATCH_SIZE", "not-an-integer"));

        assertThat(settings.enabled()).isFalse();
        assertThat(settings.retention()).isZero();
    }

    @Test
    void parsesAnExplicitBoundedRetentionPolicy() {
        AuditRetentionSettings settings = AuditRetentionSettings.from(Map.of(
                "CLEVER_AUDIT_RETENTION_DAYS", "90",
                "CLEVER_AUDIT_RETENTION_INTERVAL_SECONDS", "60",
                "CLEVER_AUDIT_RETENTION_BATCH_SIZE", "250",
                "CLEVER_AUDIT_RETENTION_MAX_BATCHES", "8"));

        assertThat(settings.enabled()).isTrue();
        assertThat(settings.retention()).isEqualTo(Duration.ofDays(90));
        assertThat(settings.interval()).isEqualTo(Duration.ofMinutes(1));
        assertThat(settings.batchSize()).isEqualTo(250);
        assertThat(settings.maxBatchesPerRun()).isEqualTo(8);
    }

    @Test
    void rejectsUnsafeRetentionAndWorkBounds() {
        assertThatThrownBy(() -> AuditRetentionSettings.from(Map.of("CLEVER_AUDIT_RETENTION_DAYS", "0")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditRetentionSettings.from(Map.of(
                "CLEVER_AUDIT_RETENTION_DAYS", "30", "CLEVER_AUDIT_RETENTION_BATCH_SIZE", "5001")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AuditRetentionSettings.from(Map.of(
                "CLEVER_AUDIT_RETENTION_DAYS", "30", "CLEVER_AUDIT_RETENTION_MAX_BATCHES", "101")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
''')

(root / 'core/src/test/java/icu/funkye/clever/audit/AuditRetentionServiceTest.java').write_text('''package icu.funkye.clever.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class AuditRetentionServiceTest {
    @Test
    void capsTheAmountOfDeletionWorkPerRun() throws Exception {
        RecordingStore store = new RecordingStore(100, 100, 100, 100);
        AuditRetentionSettings settings = new AuditRetentionSettings(
                true, Duration.ofSeconds(60), Duration.ofMinutes(5), 100, 3);
        try (AuditRetentionService service = new AuditRetentionService(store, settings, () -> 1_000_000L)) {
            assertThat(service.runOnce()).isEqualTo(300);
        }
        assertThat(store.cutoffs).containsExactly(940_000L, 940_000L, 940_000L);
        assertThat(store.limits).containsExactly(100, 100, 100);
    }

    @Test
    void stopsWhenAStoreReturnsAPartialBatch() throws Exception {
        RecordingStore store = new RecordingStore(100, 20, 100);
        AuditRetentionSettings settings = new AuditRetentionSettings(
                true, Duration.ofSeconds(60), Duration.ofMinutes(5), 100, 10);
        try (AuditRetentionService service = new AuditRetentionService(store, settings, () -> 1_000_000L)) {
            assertThat(service.runOnce()).isEqualTo(120);
        }
        assertThat(store.cutoffs).hasSize(2);
    }

    @Test
    void disabledRetentionPerformsNoStoreDeletes() throws Exception {
        RecordingStore store = new RecordingStore(100);
        try (AuditRetentionService service = new AuditRetentionService(
                store, AuditRetentionSettings.disabled(), () -> 1_000_000L)) {
            assertThat(service.runOnce()).isZero();
        }
        assertThat(store.cutoffs).isEmpty();
    }

    private static final class RecordingStore implements AuditTrailStore {
        private final int[] responses;
        private int next;
        private final List<Long> cutoffs = new ArrayList<>();
        private final List<Integer> limits = new ArrayList<>();

        private RecordingStore(int... responses) {
            this.responses = responses;
        }

        @Override public void append(AuditRecord record) {}
        @Override public Optional<AuditRecord> get(String id) { return Optional.empty(); }
        @Override public List<AuditRecord> search(AuditQuery query) { return List.of(); }

        @Override
        public int deleteOlderThan(long cutoffExclusive, int limit) {
            cutoffs.add(cutoffExclusive);
            limits.add(limit);
            return next < responses.length ? responses[next++] : 0;
        }
    }
}
''')

jdbc_test_path = root / 'core/src/test/java/icu/funkye/clever/persistence/JdbcAuditTrailStoreTest.java'
jdbc_test = jdbc_test_path.read_text()
test_needle = '    private static AuditRecord record(String id, long timestamp, AuditAction action, String type,\n'
test_addition = '''    @Test
    void deletesOnlyTheOldestBoundedAuditBatch() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:audit-retention-store;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL).migrate();
        JdbcAuditTrailStore store = new JdbcAuditTrailStore(ds);

        store.append(record("r1", 100, AuditAction.CREATE, "gateway", "g1", "u1", true));
        store.append(record("r2", 200, AuditAction.CREATE, "gateway", "g2", "u1", true));
        store.append(record("r3", 300, AuditAction.CREATE, "gateway", "g3", "u1", true));
        store.append(record("r4", 400, AuditAction.CREATE, "gateway", "g4", "u1", true));

        assertThat(store.deleteOlderThan(350, 2)).isEqualTo(2);
        assertThat(store.search(new AuditQuery(null, null, null, null, null, null, null, 10, 0)))
                .extracting(AuditRecord::id)
                .containsExactly("r4", "r3");
        assertThat(store.deleteOlderThan(350, 2)).isEqualTo(1);
        assertThat(store.search(new AuditQuery(null, null, null, null, null, null, null, 10, 0)))
                .extracting(AuditRecord::id)
                .containsExactly("r4");
    }

'''
if test_needle not in jdbc_test:
    raise SystemExit('JdbcAuditTrailStoreTest insertion point not found')
jdbc_test_path.write_text(jdbc_test.replace(test_needle, test_addition + test_needle, 1))

readme_path = root / 'README.md'
readme = readme_path.read_text()
readme_needle = 'Compliance audit records are durable in JDBC and readable through `GET /audit` and `GET /audit/{id}` behind `audit.read` (wildcard platform-admin access by default). Search supports user/action/resource/success/time filters plus bounded pagination. Management mutation audit coverage includes Gateways, Virtual Servers, Local Tools/Resources/Prompts, A2A Agents, users/roles, Teams/members, API Tokens, Roots, OAuth catalog refresh/revoke/DCR-client deletion, and configuration import/export. Audit context is recursively secret-redacted and bounded; management request bodies and one-time token values are never copied into audit context.\n'
readme_addition = readme_needle + '''\nAudit retention is disabled by default and never deletes records unless an operator explicitly configures a retention window. Cleanup is bounded per run and uses portable select-then-delete batches rather than database-specific `DELETE ... LIMIT` syntax. For example:\n\n```text\nCLEVER_AUDIT_RETENTION_DAYS=90\nCLEVER_AUDIT_RETENTION_INTERVAL_SECONDS=300\nCLEVER_AUDIT_RETENTION_BATCH_SIZE=500\nCLEVER_AUDIT_RETENTION_MAX_BATCHES=20\n```\n\nThe defaults above cap one scheduled run at 10,000 expired rows. Cleanup begins only after the server has started; failures are logged and retried on the next interval without affecting request serving.\n'''
if readme_needle not in readme:
    raise SystemExit('README audit paragraph not found')
readme_path.write_text(readme.replace(readme_needle, readme_addition, 1))

package icu.funkye.clever.llm;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.SQLException;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmUsageJournalTest {
    @TempDir
    Path temp;

    private static final String KEY = Base64.getEncoder().encodeToString(new byte[32]);

    private Path directory() throws IOException {
        return temp.toRealPath().resolve("journal");
    }

    private Map<String, String> settings() throws IOException {
        return Map.of(
                "CLEVER_LLM_USAGE_JOURNAL_DIR",
                directory().toString(),
                "CLEVER_LLM_USAGE_JOURNAL_KEY",
                KEY,
                "CLEVER_LLM_USAGE_JOURNAL_CAPACITY",
                "1",
                "CLEVER_LLM_USAGE_WRITE_RETRY_INTERVAL_MS",
                "25",
                "CLEVER_LLM_USAGE_WRITE_MAX_RETRIES",
                "0");
    }

    private static LlmUsageEvent.AttemptCompleted event() {
        return event(false);
    }

    private static LlmUsageEvent.AttemptCompleted event(boolean estimated) {
        return new LlmUsageEvent.AttemptCompleted(
                new LlmUsageStore.Key(UUID.randomUUID().toString(), 1),
                "caller-reference",
                new LlmRegistry.Model("model-a", "team-a", "chat", "provider-a", "private-model", true, 1),
                false,
                System.currentTimeMillis(),
                60_000,
                false,
                null,
                null,
                null,
                List.of(),
                List.of(),
                SUCCESS,
                new LlmUsageStore.Counts(3, 2, null, 5, null, estimated),
                null,
                41L,
                null,
                false,
                false);
    }

    private static LlmUsageJournal open(Map<String, String> settings, String backend, LlmUsageEventConsumer receiver)
            throws IOException {
        return LlmUsageJournal.open(
                settings,
                backend,
                receipt -> receiver.accept(receipt.event()),
                LlmBillingHealth.fromSystem(),
                new PlatformRuntimeMetrics());
    }

    private Path pending() throws IOException {
        try (var files = Files.list(directory())) {
            return files.filter(path -> path.toString().endsWith(".usage"))
                    .findFirst()
                    .orElseThrow();
        }
    }

    @Test
    void encryptedReceiptDistinguishesAnExcludedEstimateFromLegacyUsage() throws Exception {
        var config = new HashMap<>(settings());
        config.put("CLEVER_LLM_QUOTA_EXCLUDE_ESTIMATED_USAGE", "true");
        var delayed = new CountDownLatch(1);
        try (var journal = open(config, "db", ignored -> {
            delayed.countDown();
            throw new SQLException("temporarily offline");
        })) {
            assertThat(journal.reserve()).isTrue();
            assertThat(journal.publish(event(true))).isTrue();
            assertThat(delayed.await(4, TimeUnit.SECONDS)).isTrue();
        }
        var path = pending();
        byte[] sealed = Files.readAllBytes(path);
        try (var files = new LlmUsageJournalFiles(directory(), new byte[32], "db")) {
            var receipt = files.read(path.getFileName().toString());
            var header =
                    java.nio.ByteBuffer.wrap(LlmUsageEventCodec.encode(receipt)).getInt();
            // A reader that understands only V1/V2 must decline the entry instead of charging it.
            assertThat(header).isEqualTo(0x434c5503);
        }
        assertThat(Files.readAllBytes(path)).containsExactly(sealed);
    }

    @Test
    void exhaustedWritesRemainEncryptedAndReplayAcrossRestart() throws Exception {
        var first = event();
        var failures = new CountDownLatch(2);
        try (var journal = open(settings(), "h2:one", ignored -> {
            failures.countDown();
            throw new SQLException("private-detail");
        })) {
            assertThat(journal.reserve()).isTrue();
            assertThat(journal.reserve()).isFalse();
            assertThat(journal.publish(first)).isTrue();
            assertThat(failures.await(4, TimeUnit.SECONDS)).isTrue();
            assertThat(journal.reserve()).isFalse();
            assertThatThrownBy(() -> open(settings(), "h2:one", ignored -> {})).isInstanceOf(IOException.class);
        }
        var file = pending();
        assertThat(new String(Files.readAllBytes(file), java.nio.charset.StandardCharsets.ISO_8859_1))
                .doesNotContain(first.requestId(), "caller-reference", "private-model", KEY);
        assertThat(Files.getPosixFilePermissions(file)).isEqualTo(PosixFilePermissions.fromString("rw-------"));
        var got = new AtomicReference<LlmUsageEvent>();
        var received = new CountDownLatch(1);
        try (var journal = open(settings(), "h2:one", e -> {
            got.set(e);
            received.countDown();
        })) {
            assertThat(received.await(4, TimeUnit.SECONDS)).isTrue();
            assertThat(got.get()).isEqualTo(first);
        }
        assertThat(file).doesNotExist();
    }

    @Test
    void unrelatedAttemptsMakeProgressWhenOneCannotSettle() throws Exception {
        var bad = event();
        var good = event();
        var config = new HashMap<>(settings());
        config.put("CLEVER_LLM_USAGE_JOURNAL_CAPACITY", "2");
        var failure = new CountDownLatch(1);
        var other = new CountDownLatch(1);
        try (var journal = open(config, "backend", e -> {
            if (e.requestId().equals(bad.requestId())) {
                failure.countDown();
                throw new SQLException();
            }
            other.countDown();
        })) {
            assertThat(journal.reserve()).isTrue();
            assertThat(journal.publish(bad)).isTrue();
            assertThat(failure.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(journal.reserve()).isTrue();
            assertThat(journal.publish(good)).isTrue();
            assertThat(other.await(3, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(pending()).exists();
    }

    @Test
    void invalidConfigurationAndUnsafeFilesystemAreRefused() throws Exception {
        LlmUsageEventConsumer ignored = e -> {};
        assertThat(open(Map.of(), "db", ignored)).isNull();
        assertThatThrownBy(() ->
                        open(Map.of("CLEVER_LLM_USAGE_JOURNAL_DIR", directory().toString()), "db", ignored))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> open(Map.of("CLEVER_LLM_USAGE_JOURNAL_KEY", KEY), "db", ignored))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> open(
                        Map.of("CLEVER_LLM_USAGE_JOURNAL_DIR", "relative", "CLEVER_LLM_USAGE_JOURNAL_KEY", KEY),
                        "db",
                        ignored))
                .isInstanceOf(IOException.class);
        for (var value : List.of("-1", "0", "100001", "invalid")) {
            var config = new HashMap<>(settings());
            config.put("CLEVER_LLM_USAGE_JOURNAL_CAPACITY", value);
            assertThatThrownBy(() -> open(config, "db", ignored)).isInstanceOf(IllegalArgumentException.class);
        }
        for (var key : List.of("", "short-secret", "Zm9v")) {
            var config = new HashMap<>(settings());
            config.put("CLEVER_LLM_USAGE_JOURNAL_KEY", key);
            assertThatThrownBy(() -> open(config, "db", ignored))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasNoCause()
                    .hasMessageNotContaining("short-secret");
        }
        var actual = Files.createDirectory(temp.resolve("other"));
        Files.createSymbolicLink(directory(), actual);
        assertThatThrownBy(() -> open(settings(), "db", ignored)).isInstanceOf(IOException.class);
        Files.delete(directory());
        Files.createDirectory(directory());
        Files.setPosixFilePermissions(directory(), PosixFilePermissions.fromString("rwxr-xr-x"));
        assertThatThrownBy(() -> open(settings(), "db", ignored)).isInstanceOf(IOException.class);
        Files.setPosixFilePermissions(directory(), PosixFilePermissions.fromString("rwx------"));
        var untouched = Files.writeString(directory().resolve("existing"), "untouched");
        assertThatThrownBy(() -> open(settings(), "db", ignored)).isInstanceOf(IOException.class);
        assertThat(Files.readString(untouched)).isEqualTo("untouched");
    }

    @Test
    void authenticatesEverythingBeforeReplayAndRejectsDirectoryReuse() throws Exception {
        var config = new HashMap<>(settings());
        config.put("CLEVER_LLM_USAGE_JOURNAL_CAPACITY", "2");
        try (var journal = open(config, "db", e -> {
            throw new SQLException();
        })) {
            for (int i = 0; i < 2; i++) {
                assertThat(journal.reserve()).isTrue();
                assertThat(journal.publish(event())).isTrue();
            }
        }
        var delivered = new AtomicInteger();
        LlmUsageEventConsumer receiver = e -> delivered.incrementAndGet();
        var wrong = new HashMap<>(config);
        wrong.put(
                "CLEVER_LLM_USAGE_JOURNAL_KEY",
                Base64.getEncoder().encodeToString("X".repeat(32).getBytes()));
        assertThatThrownBy(() -> open(wrong, "db", receiver)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> open(config, "other", receiver)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> open(settings(), "db", receiver)).isInstanceOf(IOException.class);
        var file = pending();
        var original = Files.readAllBytes(file);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        assertThatThrownBy(() -> open(config, "db", receiver)).isInstanceOf(IOException.class);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        original[original.length - 1] ^= 1;
        Files.write(file, original);
        assertThatThrownBy(() -> open(config, "db", receiver)).isInstanceOf(IOException.class);
        Files.delete(file);
        Files.createSymbolicLink(file, directory().resolve(".owner"));
        assertThatThrownBy(() -> open(config, "db", receiver)).isInstanceOf(IOException.class);
        assertThat(delivered).hasValue(0);
    }

    @Test
    void hardStopAfterLocalConfirmationAndLostJdbcAcknowledgementSettleOnce() throws Exception {
        restart(
                StandardDatabaseDialect.H2,
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE",
                "sa",
                "");
    }

    @Test
    void postgres() throws Exception {
        external(StandardDatabaseDialect.POSTGRESQL, "POSTGRES");
    }

    @Test
    void mysql() throws Exception {
        external(StandardDatabaseDialect.MYSQL, "MYSQL");
    }

    private void external(StandardDatabaseDialect dialect, String name) throws Exception {
        String prefix = "CLEVER_TEST_" + name + "_";
        String url = System.getenv(prefix + "URL");
        org.junit.jupiter.api.Assumptions.assumeTrue(url != null && !url.isBlank());
        restart(dialect, url, System.getenv(prefix + "USER"), System.getenv(prefix + "PASSWORD"));
    }

    private void restart(StandardDatabaseDialect dialect, String url, String user, String password) throws Exception {
        var cfg = new HikariConfig();
        cfg.setJdbcUrl(url);
        cfg.setUsername(user);
        cfg.setPassword(password);
        try (var db = new HikariDataSource(cfg)) {
            new JdbcSchemaMigrator(db, dialect).migrate();
            var team = new JdbcIdentityStore(db)
                    .createTeam("journal-" + UUID.randomUUID(), "", null, List.of())
                    .id();
            var output = temp.resolve("fixture.log");
            var child = new ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin", "java")
                                    .toString(),
                            "-cp",
                            System.getProperty("java.class.path"),
                            CrashFixture.class.getName(),
                            directory().toString(),
                            team)
                    .redirectErrorStream(true)
                    .redirectOutput(output.toFile())
                    .start();
            try {
                assertThat(child.waitFor(15, TimeUnit.SECONDS)).isTrue();
                assertThat(child.exitValue()).as(Files.readString(output)).isEqualTo(91);
            } finally {
                if (child.isAlive()) {
                    child.destroyForcibly();
                    assertThat(child.waitFor(5, TimeUnit.SECONDS)).isTrue();
                }
            }
            var file = pending();
            var store = new JdbcLlmUsageStore(db);
            var recorded = new CountDownLatch(1);
            try (var first = open(settings(), "db", e -> {
                var attempt = (LlmUsageEvent.AttemptCompleted) e;
                store.recordDeferred(
                        attempt.key(),
                        attempt.credentialId(),
                        attempt.model(),
                        attempt.streaming(),
                        attempt.startedMillis(),
                        attempt.leaseMillis(),
                        attempt.countOnly(),
                        attempt.route(),
                        attempt.accountId(),
                        attempt.pricing(),
                        attempt.quotaScopes(),
                        attempt.rates());
                recorded.countDown();
                throw new SQLException("interrupted before settlement");
            })) {
                assertThat(recorded.await(6, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(file).exists();
            assertThat(store.aggregate(team, null, null).pending()).isOne();
            var consumer = new LlmJdbcUsageEventConsumer(store);
            var attempts = new AtomicInteger();
            var retried = new CountDownLatch(1);
            try (var journal = open(settings(), "db", e -> {
                consumer.accept(e);
                if (attempts.getAndIncrement() == 0) throw new SQLException("lost acknowledgement");
                retried.countDown();
            })) {
                assertThat(retried.await(6, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(file).doesNotExist();
            var usage = store.aggregate(team, null, null);
            assertThat(usage.attempts()).isOne();
            assertThat(usage.reported()).isOne();
            assertThat(usage.pending()).isZero();
            try (var c = db.getConnection();
                    var s = c.prepareStatement("SELECT quote_state FROM clever_llm_spend WHERE team_id=?")) {
                s.setString(1, team);
                try (var rows = s.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString(1)).isEqualTo("estimated");
                    assertThat(rows.next()).isFalse();
                }
            }
            assertThat(usage.total()).isEqualByComparingTo("5");
            assertThat(attempts).hasValue(2);
        }
    }

    public static final class CrashFixture {
        public static void main(String[] args) throws Exception {
            var journal = open(
                    Map.of("CLEVER_LLM_USAGE_JOURNAL_DIR", args[0], "CLEVER_LLM_USAGE_JOURNAL_KEY", KEY), "db", e -> {
                        throw new SQLException();
                    });
            var item = event();
            var unit = java.math.BigDecimal.ONE;
            var price = new LlmSpendStore.Pricing(
                    1, new LlmSpendStore.Price(LlmSpendStore.Currency.USD, unit, null, unit, unit));
            var completed = new LlmUsageEvent.AttemptCompleted(
                    item.key(),
                    item.credentialId(),
                    new LlmRegistry.Model("model-a", args[1], "chat", "provider-a", "private", true, 1),
                    false,
                    item.startedMillis(),
                    item.leaseMillis(),
                    false,
                    null,
                    null,
                    price,
                    List.of(),
                    List.of(),
                    SUCCESS,
                    item.counts(),
                    null,
                    41L,
                    null,
                    false,
                    false);
            if (!journal.reserve() || !journal.publish(completed)) throw new IllegalStateException();
            Runtime.getRuntime().halt(91);
        }
    }

    @Test
    void reservesBeforeDispatchAndBypassesSaturatedAuxiliaryQueue() throws Exception {
        var cfg = new HikariConfig();
        cfg.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        cfg.setUsername("sa");
        var metrics = new PlatformRuntimeMetrics();
        var health = LlmBillingHealth.fromSystem();
        var released = new CountDownLatch(1);
        var delivered = new CountDownLatch(1);
        try (var db = new HikariDataSource(cfg)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var store = new JdbcLlmUsageStore(db);
            try (var queue = new LlmUsageWriteQueue(metrics, 1, java.time.Duration.ofSeconds(2));
                    var prices = new LlmPriceSnapshot(store);
                    var async = new LlmAsyncUsageStore(
                            store,
                            queue,
                            prices,
                            null,
                            health,
                            LlmUsageJournal.open(
                                    settings(), "db", ignored -> delivered.countDown(), health, metrics))) {
                try {
                    assertThat(queue.submit(() -> waitFor(released))).isTrue();
                    var item = event();
                    long start = item.startedMillis();
                    assertThat(async.begin(item.key(), item.credentialId(), item.model(), false, start, 1))
                            .isTrue();
                    assertThat(async.begin(item.key(), item.credentialId(), item.model(), false, start))
                            .isFalse();
                    var next = event();
                    assertThatThrownBy(() -> async.beginRoutedAdmission(
                                    next.key(),
                                    item.credentialId(),
                                    item.model(),
                                    false,
                                    start,
                                    60_000,
                                    false,
                                    null,
                                    null))
                            .isInstanceOf(LlmBillingHealth.Unverified.class);
                    assertThat(async.finish(item.key(), SUCCESS, item.counts(), 41L, null))
                            .isTrue();
                    assertThat(async.finish(item.key(), SUCCESS, item.counts(), 41L, null))
                            .isFalse();
                    assertThat(delivered.await(3, TimeUnit.SECONDS)).isTrue();
                    assertThat(queue.queued()).isOne();
                } finally {
                    released.countDown();
                }
            }
        }
    }

    @Test
    void diskFailureBlocksAdmissionUntilRecoveryAndCountsOnce() throws Exception {
        var metrics = new PlatformRuntimeMetrics();
        var now = new java.util.concurrent.atomic.AtomicLong();
        var health = new LlmBillingHealth(1, now::get);
        var delivered = new CountDownLatch(1);
        var config = new HashMap<>(settings());
        config.put("CLEVER_LLM_USAGE_JOURNAL_CAPACITY", "2");
        try (var journal = LlmUsageJournal.open(config, "db", ignored -> delivered.countDown(), health, metrics)) {
            assertThat(journal.reserve()).isTrue();
            Files.setPosixFilePermissions(directory(), PosixFilePermissions.fromString("rwxr-xr-x"));
            try {
                assertThat(journal.publish(event())).isFalse();
                assertThat(journal.reserve()).isFalse();
                now.incrementAndGet();
                assertThatThrownBy(health::requireVerified).isInstanceOf(LlmBillingHealth.Unverified.class);
                assertThat(metrics.prometheus()).contains("clever_llm_usage_write_failures_total 1");
            } finally {
                Files.setPosixFilePermissions(directory(), PosixFilePermissions.fromString("rwx------"));
            }
            assertThat(delivered.await(4, TimeUnit.SECONDS)).isTrue();
        }
        health.requireVerified();
        assertThat(metrics.prometheus()).contains("clever_llm_usage_write_failures_total 1");
    }

    private static void waitFor(CountDownLatch release) throws SQLException {
        try {
            if (!release.await(12, TimeUnit.SECONDS)) throw new SQLException();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new SQLException();
        }
    }

    @Test
    void concurrentLocalConfirmationsDoNotWaitForJdbc() throws Exception {
        int count = 64;
        var config = new HashMap<>(settings());
        config.put("CLEVER_LLM_USAGE_JOURNAL_CAPACITY", Integer.toString(count));
        var block = new CountDownLatch(1);
        var all = new CountDownLatch(count);
        var ids = java.util.concurrent.ConcurrentHashMap.<String>newKeySet();
        try (var journal = open(config, "db", item -> {
                    waitFor(block);
                    ids.add(item.requestId());
                    all.countDown();
                });
                var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var results = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
                for (int i = 0; i < count; i++) {
                    assertThat(journal.reserve()).isTrue();
                    results.add(executor.submit(() -> journal.publish(event())));
                }
                for (var result : results)
                    assertThat(result.get(8, TimeUnit.SECONDS)).isTrue();
                assertThat(journal.reserve()).isFalse();
                try (var files = Files.list(directory())) {
                    assertThat(files.filter(p -> p.toString().endsWith(".usage"))
                                    .count())
                            .isEqualTo(count);
                }
            } finally {
                block.countDown();
            }
            assertThat(all.await(8, TimeUnit.SECONDS)).isTrue();
            assertThat(ids).hasSize(count);
        }
    }

    @Test
    void restartPromotesOnlyACompleteAuthenticatedTemporaryFile() throws Exception {
        var first = event();
        try (var journal = open(settings(), "db", ignored -> {
            throw new SQLException();
        })) {
            assertThat(journal.reserve()).isTrue();
            assertThat(journal.publish(first)).isTrue();
        }
        var file = pending();
        var stage = Files.move(file, file.resolveSibling(file.getFileName() + ".tmp"));
        byte[] original = Files.readAllBytes(stage);
        var count = new AtomicInteger();
        for (var size : List.of(0, 16, 256 * 1024 + 1)) {
            Files.write(stage, new byte[size]);
            assertThatThrownBy(() -> open(settings(), "db", e -> count.incrementAndGet()))
                    .isInstanceOf(IOException.class);
            assertThat(Files.size(stage)).isEqualTo(size.longValue());
        }
        assertThat(count).hasValue(0);
        Files.write(stage, original);
        Files.createLink(temp.resolve("external"), stage);
        assertThatThrownBy(() -> open(settings(), "db", e -> count.incrementAndGet()))
                .isInstanceOf(IOException.class);
        Files.delete(temp.resolve("external"));
        // Two copies could claim one sequence number after an interrupted operator restore.
        Files.copy(stage, file);
        var larger = new HashMap<>(settings());
        larger.put("CLEVER_LLM_USAGE_JOURNAL_CAPACITY", "2");
        assertThatThrownBy(() -> open(larger, "db", e -> count.incrementAndGet()))
                .isInstanceOf(IOException.class);
        assertThat(count).hasValue(0);
        Files.delete(file);
        var done = new CountDownLatch(1);
        var recovered = new AtomicReference<LlmUsageEvent>();
        try (var journal = open(settings(), "db", item -> {
            recovered.set(item);
            done.countDown();
        })) {
            assertThat(done.await(4, TimeUnit.SECONDS)).isTrue();
            assertThat(recovered.get()).isEqualTo(first);
        }
        assertThat(file).doesNotExist();
        assertThat(stage).doesNotExist();
    }

    @Test
    void largeValidTagAndQuotaProjectionFitsSealedEnvelope() throws Exception {
        var tags = new HashMap<String, String>();
        for (int i = 0; i < 32; i++) tags.put("tag" + i, "𠮷".repeat(128));
        var event = event();
        var model = new LlmRegistry.Model(
                "model",
                "team",
                "alias",
                "provider",
                "remote",
                true,
                1,
                event.model().capability(),
                null,
                null,
                tags,
                "account",
                tags,
                null);
        var rates = new java.util.ArrayList<icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot.DeferredRate>();
        for (int i = 0; i < 2 * LlmQuotaPolicy.MAX_POLICIES_PER_SCOPE; i++) {
            rates.add(new icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot.DeferredRate(
                    UUID.randomUUID().toString(), 1, "c".repeat(64), LlmQuotaPolicy.Window.DAY, 1));
        }
        var item = new LlmUsageEvent.AttemptCompleted(
                event.key(),
                event.credentialId(),
                model,
                false,
                event.startedMillis(),
                60_000,
                false,
                null,
                "account",
                null,
                List.of(),
                rates,
                SUCCESS,
                event.counts(),
                null,
                41L,
                null,
                false,
                false);
        try (var journal = open(settings(), "db", e -> {
            throw new SQLException();
        })) {
            assertThat(journal.reserve()).isTrue();
            assertThat(journal.publish(item)).isTrue();
        }
        assertThat(Files.size(pending())).isBetween(64L * 1024, 256L * 1024);
        var recovered = new AtomicReference<LlmUsageEvent>();
        var done = new CountDownLatch(1);
        try (var journal = open(settings(), "db", e -> {
            recovered.set(e);
            done.countDown();
        })) {
            assertThat(done.await(4, TimeUnit.SECONDS)).isTrue();
            assertThat(recovered.get()).isEqualTo(item);
        }
    }

    @Test
    void closeStopsAdmissionsAndBoundsAnUnresponsiveDelivery() throws Exception {
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var journal = open(settings(), "db", item -> {
            entered.countDown();
            try {
                waitFor(release);
            } catch (SQLException stop) {
                interrupted.countDown();
                throw stop;
            }
        });
        try {
            assertThat(journal.reserve()).isTrue();
            journal.cancel();
            assertThat(journal.reserve()).isTrue();
            assertThat(journal.publish(event())).isTrue();
            assertThat(entered.await(4, TimeUnit.SECONDS)).isTrue();
            journal.close();
            assertThat(interrupted.await(4, TimeUnit.SECONDS)).isTrue();
            assertThat(journal.reserve()).isFalse();
            assertThat(journal.publish(event())).isFalse();
            assertThat(pending()).exists();
        } finally {
            release.countDown();
            journal.close();
        }
    }

    @Test
    void partiallyConfiguredJournalCannotSilentlyDisableProtection() throws Exception {
        String dir = "CLEVER_LLM_USAGE_JOURNAL_DIR";
        String key = "CLEVER_LLM_USAGE_JOURNAL_KEY";
        String capacity = "CLEVER_LLM_USAGE_JOURNAL_CAPACITY";
        LlmUsageEventConsumer noop = event -> {};
        assertThat(open(Map.of(dir, " ", key, "", capacity, " "), "db", noop)).isNull();
        for (var invalid : List.of(
                Map.of(dir, " ", key, KEY),
                Map.of(capacity, "1"),
                Map.of(dir, directory().toString(), key, KEY.substring(0, KEY.length() - 1)))) {
            assertThatThrownBy(() -> open(invalid, "db", noop)).isInstanceOf(IllegalArgumentException.class);
        }
        try (var journal = open(Map.of(dir, directory().toString(), key, KEY, capacity, " "), "db", noop)) {
            assertThat(journal.reserve()).isTrue();
            journal.cancel();
        }
        try (var journal = open(Map.of(dir, directory().toString(), key, KEY), "db", noop)) {
            assertThat(journal.reserve()).isTrue();
            journal.cancel();
        }
    }

    @Test
    void retriesAfterRenameOrDirectorySyncVerifyTheOriginalAttempt() throws Exception {
        // Simulate a failed directory force, then an interrupted rename. Both retries must retain the original data.
        try (var files = new LlmUsageJournalFiles(directory(), new byte[32], "db")) {
            var first = new LlmUsageEventCodec.Receipt(event(true), LlmEstimatedQuota.CHARGE);
            var conflict = new LlmUsageEventCodec.Receipt(first.event(), LlmEstimatedQuota.EXCLUDE);
            String name = files.next();
            files.stage(name, first);
            var file = directory().resolve(name);
            byte[] original = Files.readAllBytes(file);
            assertThatThrownBy(
                            () -> files.stage(name, new LlmUsageEventCodec.Receipt(event(), LlmEstimatedQuota.CHARGE)))
                    .isInstanceOf(IOException.class);
            assertThatThrownBy(() -> files.stage(name, conflict)).isInstanceOf(IOException.class);
            files.stage(name, first);
            assertThat(Files.readAllBytes(file)).containsExactly(original);
            var tempFile = Files.move(file, directory().resolve(name + ".tmp"));
            assertThatThrownBy(() -> files.stage(name, conflict)).isInstanceOf(IOException.class);
            assertThat(tempFile).exists();
            files.stage(name, first);
            files.syncDirectory();
            assertThat(tempFile).doesNotExist();
            assertThat(Files.readAllBytes(file)).containsExactly(original);
            assertThat(files.read(name)).isEqualTo(first);
            files.acknowledge(name);
        }
    }

    @Test
    void rejectsAncestorSymlinksAndUnknownOrUnsafeEntryNames() throws Exception {
        var actual = Files.createDirectory(temp.toRealPath().resolve("backend"));
        var alias = Files.createSymbolicLink(temp.toRealPath().resolve("alias"), actual);
        var config = new HashMap<>(settings());
        for (var path : List.of(alias.resolve("journal"), actual.resolve("../journal"))) {
            config.put("CLEVER_LLM_USAGE_JOURNAL_DIR", path.toString());
            assertThatThrownBy(() -> open(config, "db", e -> {})).isInstanceOf(IOException.class);
            assertThat(actual.resolve("journal")).doesNotExist();
        }
        try (var initial = open(settings(), "db", e -> {})) {
            assertThat(initial.reserve()).isTrue();
            initial.cancel();
        }
        for (String name :
                List.of("other.db", "0000000000000000.usage", "7fffffffffffffff.usage", "ffffffffffffffff.usage")) {
            var path = Files.writeString(directory().resolve(name), "untrusted");
            assertThatThrownBy(() -> open(settings(), "db", e -> {})).isInstanceOf(IOException.class);
            assertThat(Files.readString(path)).isEqualTo("untrusted");
            Files.delete(path);
        }
        var path = Files.createDirectory(directory().resolve("0000000000000001.usage"));
        assertThatThrownBy(() -> open(settings(), "db", e -> {})).isInstanceOf(IOException.class);
        assertThat(path).isDirectory();
    }

    @Test
    void interruptedCallerCannotCancelReservedJournalWrite() throws Exception {
        var item = event();
        var delivered = new CountDownLatch(1);
        var receipt = new AtomicReference<LlmUsageEvent>();
        var clock = new java.util.concurrent.atomic.AtomicLong();
        var health = new LlmBillingHealth(100, clock::get);
        var release = new CountDownLatch(1);
        try (var journal = LlmUsageJournal.open(
                settings(),
                "db",
                e -> {
                    receipt.set(e.event());
                    delivered.countDown();
                    waitFor(release);
                },
                health,
                new PlatformRuntimeMetrics())) {
            assertThat(journal.reserve()).isTrue();
            Thread.currentThread().interrupt();
            boolean interrupted;
            try {
                // The caller can stop waiting, but ownership has already moved to the journal.
                journal.publish(item);
            } finally {
                interrupted = Thread.interrupted();
            }
            try {
                assertThat(interrupted).isTrue();
                assertThat(delivered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(receipt.get()).isEqualTo(item);
                // A caller leaving the wait does not imply a failed JDBC write.
                clock.set(200);
                health.requireVerified();
            } finally {
                release.countDown();
            }
        }
        health.requireVerified();
    }
}

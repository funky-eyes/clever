package icu.funkye.clever.llm;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;

class LlmEstimatedQuotaReplayTest {
    private static final long DAY = 86_400_000;
    private static final String EXCLUDE = "CLEVER_LLM_QUOTA_EXCLUDE_ESTIMATED_USAGE";

    @Test
    void replayOfAnExcludedEstimateCannotCreditAFutureWindowItNeverReserved(@TempDir Path temp) throws Exception {
        replay(temp, true, 1);
    }

    @Test
    void aLateExcludedEstimateCannotAffectAnUnrelatedDay(@TempDir Path temp) throws Exception {
        replay(temp, true, -1);
    }

    @Test
    void bothDecisionsSurviveRestartWithTheOppositeSetting(@TempDir Path temp) throws Exception {
        replay(temp, true, 0);
        replay(temp, false, 0);
    }

    private static void replay(Path temp, boolean exclude, int skew) throws Exception {
        var pool = new HikariConfig();
        pool.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        pool.setUsername("sa");
        try (var db = new HikariDataSource(pool)) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            String team = new JdbcIdentityStore(db)
                    .createTeam("replay", "", null, List.of())
                    .id();
            var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "provider", team, "provider", "https://example.invalid/v1", "openai", true, false, 0),
                    null);
            var model = new LlmRegistry.Model("model", team, "chat", "provider", "gpt-4o", true, 0);
            registry.createModel(model);
            new JdbcLlmQuotaStore(db)
                    .replace(
                            team,
                            LlmQuotaStore.Scope.MODEL,
                            model.id(),
                            0,
                            new LlmQuotaStore.Limits(8L, 1L, 40L, 100L));
            var durable = new JdbcLlmUsageStore(db);
            var consumer = new LlmJdbcUsageEventConsumer(durable);
            var observed = new AtomicInteger();
            var settled = new CountDownLatch(1);
            durable.observeSettledUsage(key -> {
                observed.incrementAndGet();
                settled.countDown();
            });
            var metrics = PlatformRuntimeMetrics.disabled();
            var directory = temp.toRealPath().resolve(UUID.randomUUID().toString());
            var settings = new HashMap<String, String>();
            settings.put(EXCLUDE, Boolean.toString(exclude));
            settings.put("CLEVER_LLM_USAGE_JOURNAL_DIR", directory.toString());
            settings.put("CLEVER_LLM_USAGE_JOURNAL_KEY", Base64.getEncoder().encodeToString(new byte[32]));
            var config = LlmSnapshotCallerTest.config(db.getJdbcUrl());
            var backend = config.databaseDialect() + "\0" + config.databaseUrl();
            var price = new LlmSpendStore.Pricing(
                    1,
                    new LlmSpendStore.Price(
                            LlmSpendStore.Currency.USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE));
            long start = System.currentTimeMillis() + skew * DAY;
            var event = new LlmUsageEvent.AttemptCompleted(
                    new LlmUsageStore.Key("attempt", 1),
                    "caller",
                    model,
                    false,
                    start,
                    60_000,
                    false,
                    null,
                    null,
                    price,
                    List.of(LlmQuotaStore.Scope.MODEL),
                    List.of(),
                    SUCCESS,
                    new LlmUsageStore.Counts(3, 2, null, 5, null, true),
                    null,
                    40,
                    null,
                    false,
                    false);
            // Commit the deferred insert, then fail the terminal transaction. Keep the actual encrypted receipt.
            try (var c = db.getConnection();
                    var s = c.createStatement()) {
                s.execute("ALTER TABLE clever_llm_usage ADD CONSTRAINT pause_terminal CHECK(outcome='pending')");
            }
            var failed = new CountDownLatch(1);
            try (var journal = LlmUsageJournal.open(
                    settings,
                    backend,
                    receipt -> {
                        try {
                            consumer.accept(receipt.event(), receipt.estimates());
                        } catch (SQLException unavailable) {
                            failed.countDown();
                            throw unavailable;
                        }
                    },
                    LlmBillingHealth.fromSystem(),
                    metrics)) {
                assertThat(journal.reserve()).isTrue();
                assertThat(journal.publish(event)).isTrue();
                assertThat(failed.await(5, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(observed).hasValue(0);
            assertThat(durable.aggregate(team, null, null).pending()).isOne();
            try (var entries = Files.list(directory)) {
                assertThat(entries.filter(p -> p.toString().endsWith(".usage"))).hasSize(1);
            }
            try (var c = db.getConnection();
                    var s = c.createStatement()) {
                s.execute("ALTER TABLE clever_llm_usage DROP CONSTRAINT pause_terminal");
                if (skew != 0) {
                    // Advance the DB to the gateway's day if it was ahead, or keep the current day for a stale event.
                    // An unrelated attempt already accounts for 3 tokens in the new window.
                    long later = Math.max(System.currentTimeMillis(), start);
                    assertThat(s.executeUpdate("UPDATE clever_llm_quota SET minute_slot=" + later / 60_000
                                    + ", day_slot=" + later / DAY + ", requests_used=1, minute_used=3, day_used=3"))
                            .isOne();
                }
            }
            settings.put(EXCLUDE, Boolean.toString(!exclude));
            try (var prices = new LlmPriceSnapshot(durable);
                    var queue = new LlmUsageWriteQueue(metrics);
                    var recovered =
                            LlmAsyncUsageStore.fromSettings(durable, queue, prices, config, metrics, settings)) {
                assertThat(settled.await(5, TimeUnit.SECONDS)).isTrue();
            }
            try (var entries = Files.list(directory)) {
                assertThat(entries.filter(p -> p.toString().endsWith(".usage"))).isEmpty();
            }
            // A lost acknowledgement cannot repeat a charge, a credit or a terminal export.
            consumer.accept(event, exclude ? LlmEstimatedQuota.EXCLUDE : LlmEstimatedQuota.CHARGE);
            assertThat(observed).hasValue(1);
            assertThat(durable.aggregate(team, null, null).estimates().total()).isEqualByComparingTo("5");
            assertThat(durable.spend().totals(team, null, null, null).getFirst().uncertain())
                    .isEqualByComparingTo("1");
            try (var c = db.getConnection();
                    var s = c.createStatement();
                    var rows = s.executeQuery(
                            "SELECT requests_used,minute_used,day_used,minute_slot,day_slot FROM clever_llm_quota")) {
                assertThat(rows.next()).isTrue();
                String total = skew != 0 ? "3" : exclude ? "0" : "5";
                if (skew != 0 || rows.getLong(4) == start / 60_000) {
                    assertThat(rows.getLong(1)).isOne();
                    assertThat(rows.getBigDecimal(2)).isEqualByComparingTo(total);
                }
                if (skew != 0 || rows.getLong(5) == start / DAY)
                    assertThat(rows.getBigDecimal(3)).isEqualByComparingTo(total);
            }
        }
    }
}

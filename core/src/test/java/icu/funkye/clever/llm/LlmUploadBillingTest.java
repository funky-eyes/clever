package icu.funkye.clever.llm;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmBudgetSnapshot;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static icu.funkye.clever.llm.LlmRoutingSignal.Kind.TRANSCRIPTION;
import static icu.funkye.clever.llm.LlmRoutingSignal.Kind.TRANSLATION;
import static icu.funkye.clever.llm.LlmSpendStore.Currency.USD;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmUploadBillingTest {
    private static final String METER = "CLEVER_LLM_AUDIO_REPORTED_DURATION";
    private static final long DAY = 86_400_000;

    @Test
    void h2() throws Exception {
        try (var db = database()) {
            verify(db);
        }
    }

    private static HikariDataSource database() throws Exception {
        var pool = new HikariConfig();
        pool.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        pool.setUsername("sa");
        var db = new HikariDataSource(pool);
        try {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            return db;
        } catch (Exception failure) {
            db.close();
            throw failure;
        }
    }

    private static LlmRegistry.Model register(HikariDataSource db, LlmRoutingSignal.Kind kind) throws Exception {
        var team = new JdbcIdentityStore(db)
                .createTeam("upload-" + UUID.randomUUID(), "", null, List.of())
                .id();
        var registry = new JdbcLlmRegistry(db, SecretCipher.fromBase64(Optional.empty()));
        var provider = UUID.randomUUID().toString();
        registry.createProvider(
                new LlmRegistry.Provider(
                        provider, team, "upload", "https://example.invalid/v1", "openai", true, false, 0),
                null);
        var model = new LlmRegistry.Model(
                UUID.randomUUID().toString(),
                team,
                "audio",
                provider,
                "transcript",
                true,
                0,
                kind == TRANSCRIPTION
                        ? LlmRegistry.Capability.AUDIO_TRANSCRIPTION
                        : LlmRegistry.Capability.AUDIO_TRANSLATION);
        registry.createModel(model);
        return model;
    }

    private static LlmUsageStore.Key key() {
        return new LlmUsageStore.Key(UUID.randomUUID().toString(), 1);
    }

    private static LlmSpendStore.Price rate(long dollars) {
        return new LlmSpendStore.Price(
                USD, BigDecimal.ZERO, null, BigDecimal.ZERO, BigDecimal.TEN, BigDecimal.valueOf(dollars));
    }

    static void verify(HikariDataSource db) throws Exception {
        for (var kind : List.of(TRANSCRIPTION, TRANSLATION)) {
            for (String mode : List.of("memory", "database")) verifyMode(db, kind, mode);
            verifyRepricing(db, kind);
            verifyUnpriced(db, kind);
        }
    }

    private static void verifyMode(HikariDataSource db, LlmRoutingSignal.Kind kind, String mode) throws Exception {
        var model = register(db, kind);
        String team = model.teamId();
        var limits = new LlmQuotaStore.Limits(8L, 1L, 50L, 50L);
        new JdbcLlmQuotaStore(db).replace(team, LlmQuotaStore.Scope.MODEL, model.id(), 0, limits);
        var quotaKey = new JdbcLlmQuotaSnapshot.Key(team, LlmQuotaStore.Scope.MODEL, model.id());
        var quotas = new JdbcLlmQuotaSnapshot(
                Map.of(quotaKey, new JdbcLlmQuotaSnapshot.Window(1, limits, 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO)),
                Map.of(),
                Map.of());
        var durable = new JdbcLlmUsageStore(db);
        var spend = durable.spend();
        spend.replacePricing(model.providerId(), model.providerModel(), 0, rate(2));
        var timezone =
                java.time.LocalTime.now(java.time.ZoneOffset.UTC).getHour() < 12 ? "Asia/Tokyo" : "America/Los_Angeles";
        var budget = spend.replaceBudget(
                team, new LlmSpendStore.Budget(0, USD, BigDecimal.valueOf(25), LlmSpendStore.Period.DAY, timezone));
        var route = new LlmRoutingSignal.Attempt(kind, 1, 60_000, null)
                .withQuotas(quotas)
                .withBudgets(new JdbcLlmBudgetSnapshot(Map.of(team, budget), Map.of(), Map.of()));
        var notices = new LinkedBlockingQueue<LlmUsageStore.Key>();
        durable.observeSettledUsage(notices::add);
        var metrics = PlatformRuntimeMetrics.disabled();
        var first = key();
        var second = key();
        long start = System.currentTimeMillis();
        var settings = Map.of(
                "CLEVER_LLM_ACCOUNTING_MODE", mode, METER, "true", "CLEVER_LLM_QUOTA_EXCLUDE_ESTIMATED_USAGE", "true");
        try (var prices = new LlmPriceSnapshot(durable);
                var queue = new LlmUsageWriteQueue(metrics);
                var store = LlmAsyncUsageStore.fromSettings(
                        durable, queue, prices, CleverConfig.fromSystem(), metrics, settings)) {
            assertThat(store.beginRoutedAdmission(first, "caller", model, false, start, 60_000, false, route, null)
                            .admitted())
                    .isTrue();
            assertThat(store.finishAudio(first, SUCCESS, 2750L, 20, 5L, false)).isTrue();
            assertThat(notices.poll(5, TimeUnit.SECONDS)).isEqualTo(first);
            assertThat(store.beginRoutedAdmission(second, "caller", model, true, start, 60_000, false, route, null)
                            .admitted())
                    .isTrue();
            assertThat(store.finishAudio(second, UPSTREAM_ERROR, 250L, 20, 5L, false))
                    .isTrue();
            assertThat(notices.poll(5, TimeUnit.SECONDS)).isEqualTo(second);
            // 5.50 actual + 10 uncertain + a new 10 hold would exceed 25.
            assertThat(budget.resetsAtMs()).isGreaterThan(System.currentTimeMillis() + 5000);
            assertThatThrownBy(() -> store.beginRoutedAdmission(
                            key(), "caller", model, false, start, 60_000, false, route, null))
                    .isInstanceOf(LlmSpendStore.Exceeded.class);
        }
        assertThat(durable.finishAudio(first, SUCCESS, 100L, 1, null, false)).isFalse();
        assertThat(durable.finishAudio(second, SUCCESS, 100L, 1, null, false)).isFalse();
        assertThat(notices).isEmpty();
        var receipts = durable.aggregate(team, null, null);
        assertThat(receipts.attempts()).isEqualTo(2);
        assertThat(receipts.reported()).isOne();
        assertThat(receipts.upstreamErrors()).isOne();
        assertThat(receipts.total()).isNull();
        assertThat(receipts.audioDurationMillis()).isEqualByComparingTo("2750");
        var exported = durable.settledUsage(List.of(first, second));
        assertThat(exported).hasSize(2).allSatisfy(receipt -> {
            assertThat(receipt.operation()).isEqualTo(kind.name());
            assertThat(receipt.totalTokens()).isNull();
            assertThat(receipt.audioDurationMillis())
                    .isEqualTo(receipt.outcome().equals("SUCCESS") ? 2750L : null);
        });
        assertThat(spend.totals(team, null, null, null)).singleElement().satisfies(totals -> {
            assertThat(totals.estimated()).isEqualByComparingTo("5.50");
            assertThat(totals.uncertain()).isEqualByComparingTo("10");
            assertThat(totals.held()).isZero();
        });
        try (var c = db.getConnection();
                var query = c.prepareStatement(
                        "SELECT day_used, day_slot, requests_used, minute_slot FROM clever_llm_quota WHERE team_id=?")) {
            query.setString(1, team);
            try (var row = query.executeQuery()) {
                assertThat(row.next()).isTrue();
                if (start / DAY == System.currentTimeMillis() / DAY) {
                    assertThat(row.getBigDecimal(1)).isEqualByComparingTo("2");
                    assertThat(row.getLong(2)).isEqualTo(start / DAY);
                }
                if (start / 60_000 == System.currentTimeMillis() / 60_000) {
                    assertThat(row.getLong(3)).isEqualTo("database".equals(mode) ? 0 : 2);
                    assertThat(row.getLong(4)).isEqualTo(start / 60_000);
                }
                assertThat(row.next()).isFalse();
            }
        }
    }

    private static void verifyRepricing(HikariDataSource db, LlmRoutingSignal.Kind kind) throws Exception {
        var model = register(db, kind);
        var writer = new JdbcLlmUsageStore(db);
        var replica = new JdbcLlmUsageStore(db);
        var route = new LlmRoutingSignal.Attempt(kind, 1, 60_000, null);
        var selected = key();
        writer.spend().replacePricing(model.providerId(), model.providerModel(), 0, rate(2));
        assertThat(writer.beginRouted(
                        selected, "caller", model, false, System.currentTimeMillis(), 60_000, false, route))
                .isTrue();
        replica.spend().replacePricing(model.providerId(), model.providerModel(), 1, rate(4));
        assertThat(replica.finishAudio(selected, SUCCESS, 999_999_999_999L, 1, null, false))
                .isTrue();
        assertThat(writer.finishAudio(selected, SUCCESS, 1000L, 1, null, false)).isFalse();
        for (Long invalid : List.of(-1L, 0L, 1_000_000_000_000L)) {
            var rejected = key();
            assertThat(writer.beginRouted(
                            rejected, "caller", model, false, System.currentTimeMillis(), 60_000, false, route))
                    .isTrue();
            assertThat(replica.finishAudio(rejected, SUCCESS, invalid, 20, null, false))
                    .isTrue();
            assertThat(writer.diagnostics(model.teamId(), rejected.requestId()))
                    .singleElement()
                    .satisfies(entry -> {
                        assertThat(entry.audioDurationMillis()).isNull();
                        assertThat(entry.usageState()).isEqualTo("unavailable");
                    });
        }
        assertThat(writer.spend().totals(model.teamId(), null, null, null))
                .singleElement()
                .satisfies(totals -> {
                    assertThat(totals.estimated()).isEqualByComparingTo("1999999999.998");
                    assertThat(totals.uncertain()).isEqualByComparingTo("30");
                    assertThat(totals.held()).isZero();
                });
    }

    private static void verifyUnpriced(HikariDataSource db, LlmRoutingSignal.Kind kind) throws Exception {
        var model = register(db, kind);
        var writer = new JdbcLlmUsageStore(db);
        var route = new LlmRoutingSignal.Attempt(kind, 1, 60_000, null);
        var invalid = key();
        assertThat(writer.beginRouted(
                        invalid, "caller", model, false, System.currentTimeMillis(), 60_000, false, route))
                .isTrue();
        assertThat(writer.finishAudio(invalid, CLIENT_CLOSED, 1250L, 20, null, false))
                .isTrue();
        assertThat(writer.finishAudio(invalid, UPSTREAM_ERROR, 1250L, 20, null, false))
                .isFalse();
        assertThat(writer.settledUsage(List.of(invalid))).singleElement().satisfies(entry -> {
            assertThat(entry.outcome()).isEqualTo("CLIENT_CLOSED");
            assertThat(entry.audioDurationMillis()).isNull();
        });
        var trusted = key();
        assertThat(writer.beginRouted(
                        trusted, "caller", model, false, System.currentTimeMillis(), 60_000, false, route))
                .isTrue();
        assertThat(writer.finishAudio(trusted, SUCCESS, 1L, 20, null, false)).isTrue();
        assertThat(writer.aggregate(model.teamId(), null, null).audioDurationMillis())
                .isEqualByComparingTo("1");
        assertThat(writer.spend().totals(model.teamId(), null, null, null)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({
        "true,SUCCESS,2750,2750,5.5,0",
        "true,UPSTREAM_ERROR,2750,,0,10",
        "true,SUCCESS,0,,0,10",
        "false,SUCCESS,,,0,10"
    })
    void restartAndDuplicateDeliveryKeepTheOriginalQuoteAndAdmissionWindow(
            boolean audio,
            LlmStreamOutcome outcome,
            Long reported,
            Long retained,
            BigDecimal amount,
            BigDecimal uncertain,
            @TempDir Path temp)
            throws Exception {
        try (var db = database()) {
            var model = register(db, TRANSCRIPTION);
            var durable = new JdbcLlmUsageStore(db);
            var settings = new HashMap<String, String>();
            var folder = temp.toRealPath().resolve("receipts");
            settings.put("CLEVER_LLM_USAGE_JOURNAL_DIR", folder.toString());
            settings.put("CLEVER_LLM_USAGE_JOURNAL_KEY", Base64.getEncoder().encodeToString(new byte[32]));
            settings.put(METER, Boolean.toString(audio));
            var config = LlmSnapshotCallerTest.config(db.getJdbcUrl());
            var backend = config.databaseDialect() + "\0" + config.databaseUrl();
            var notices = new LinkedBlockingQueue<LlmUsageStore.Key>();
            durable.observeSettledUsage(notices::add);
            var delivery = new LlmJdbcUsageEventConsumer(durable);
            var metrics = PlatformRuntimeMetrics.disabled();
            var route = new LlmRoutingSignal.Attempt(TRANSCRIPTION, 1, 60_000, null);
            long started = System.currentTimeMillis() - DAY;
            var event = new LlmUsageEvent.AttemptCompleted(
                    key(),
                    "caller",
                    model,
                    false,
                    started,
                    60_000,
                    false,
                    route,
                    null,
                    new LlmSpendStore.Pricing(1, rate(2)),
                    List.of(),
                    List.of(),
                    outcome,
                    null,
                    reported,
                    20,
                    1L,
                    false,
                    audio);
            var receipt = LlmUsageEventCodec.Receipt.capture(event, LlmEstimatedQuota.EXCLUDE);
            var encoded = LlmUsageEventCodec.encode(receipt);
            assertThat(ByteBuffer.wrap(encoded).getInt()).isEqualTo(0x434c5501);
            var decoded = LlmUsageEventCodec.decode(encoded);
            assertThat(decoded.estimates()).isEqualTo(LlmEstimatedQuota.CHARGE);
            assertThat(decoded.event().audioMillis()).isEqualTo(reported);
            assertThat(decoded.event().audio()).isEqualTo(audio);
            assertThat(decoded.event().outcome()).isEqualTo(outcome);

            // Simulate a stop after the receipt and reservation are durable but before settlement commits.
            var paused = new CountDownLatch(1);
            try (var journal = LlmUsageJournal.open(
                    settings,
                    backend,
                    pending -> {
                        var entry = pending.event();
                        durable.recordDeferred(
                                entry.key(),
                                entry.credentialId(),
                                entry.model(),
                                entry.streaming(),
                                entry.startedMillis(),
                                entry.leaseMillis(),
                                entry.countOnly(),
                                entry.route(),
                                entry.accountId(),
                                entry.pricing(),
                                entry.quotaScopes());
                        paused.countDown();
                        throw new SQLException("simulated stop before settlement");
                    },
                    LlmBillingHealth.fromSystem(),
                    metrics)) {
                assertThat(journal.reserve()).isTrue();
                assertThat(journal.publish(event)).isTrue();
                assertThat(paused.await(5, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(notices).isEmpty();
            assertThat(durable.aggregate(model.teamId(), null, null).pending()).isOne();
            try (var files = Files.list(folder)) {
                assertThat(files.filter(file -> file.toString().endsWith(".usage")))
                        .hasSize(1);
            }
            durable.spend().replacePricing(model.providerId(), model.providerModel(), 0, rate(4));
            durable.spend().replaceBudget(model.teamId(), new LlmSpendStore.Budget(0, USD, BigDecimal.TEN));
            settings.put(METER, Boolean.toString(!audio));
            try (var prices = new LlmPriceSnapshot(durable);
                    var queue = new LlmUsageWriteQueue(metrics);
                    var recovered =
                            LlmAsyncUsageStore.fromSettings(durable, queue, prices, config, metrics, settings)) {
                assertThat(notices.poll(5, TimeUnit.SECONDS)).isEqualTo(event.key());
            }
            delivery.accept(event);
            assertThat(notices).isEmpty();
            try (var files = Files.list(folder)) {
                assertThat(files.filter(file -> file.toString().endsWith(".usage")))
                        .isEmpty();
            }
            assertThat(durable.spend().budget(model.teamId()).totals().charged())
                    .isZero();
            assertThat(durable.spend().totals(model.teamId(), null, null, null))
                    .singleElement()
                    .satisfies(totals -> {
                        assertThat(totals.estimated()).isEqualByComparingTo(amount);
                        assertThat(totals.uncertain()).isEqualByComparingTo(uncertain);
                        assertThat(totals.held()).isZero();
                    });
            // The original admission window and the database route clock both survive replay.
            long routeStarted;
            try (var conn = db.getConnection();
                    var query = conn.prepareStatement(
                            "SELECT started_ms,route_started_ms FROM clever_llm_usage WHERE request_id=? AND attempt_no=?")) {
                query.setString(1, event.key().requestId());
                query.setInt(2, event.key().attempt());
                try (var row = query.executeQuery()) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getLong(1)).isEqualTo(started);
                    routeStarted = row.getLong(2);
                    assertThat(routeStarted).isGreaterThan(started);
                    assertThat(row.next()).isFalse();
                }
            }
            assertThat(durable.settledUsage(List.of(event.key())))
                    .singleElement()
                    .satisfies(result -> {
                        assertThat(result.outcome()).isEqualTo(outcome.name());
                        assertThat(result.startedMillis()).isEqualTo(routeStarted);
                        assertThat(result.audioDurationMillis()).isEqualTo(retained);
                        assertThat(result.totalTokens()).isNull();
                    });
        }
    }
}

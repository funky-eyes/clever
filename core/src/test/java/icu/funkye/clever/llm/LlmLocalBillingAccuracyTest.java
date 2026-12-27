package icu.funkye.clever.llm;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcLlmBudgetSnapshot;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Single-JVM (one replica, local accounting mode) spend accuracy under concurrency. Cross-replica
 * overshoot is a documented operator limit and is out of scope; this suite only pins what one
 * replica must get exactly right on one shared budget: admitted/refused decisions, released holds,
 * and the amounts finally stored in the database, with no lost charge, no double charge, no wrong
 * refusal while budget remains, and no settled+held above the limit.
 *
 * <p>Every assertion is external: admission decisions ({@code beginRoutedAdmission}/{@code finish}
 * outcomes), balances reported by {@code LlmSpendStore.totals} and the loaded member totals, and the
 * stored {@code clever_llm_spend} rows. No reflection and no wall-clock sleeping.
 */
class LlmLocalBillingAccuracyTest {
    private static final LlmSpendStore.Currency USD = LlmSpendStore.Currency.USD;
    private static final LlmSpendStore.Price PRICE =
            new LlmSpendStore.Price(USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.ONE);
    private static final LlmRegistry.Model MODEL =
            new LlmRegistry.Model("model", "team", "chat", "provider", "native", true, 0);

    private static LlmSpendStore.Pricing pricing(String hold) {
        return new LlmSpendStore.Pricing(
                1, new LlmSpendStore.Price(USD, BigDecimal.ONE, null, BigDecimal.ONE, new BigDecimal(hold)));
    }

    private static LlmUsageStore.Counts dollars(long amount) {
        return new LlmUsageStore.Counts(Math.multiplyExact(amount, 1_000_000L), 0, null, amount * 1_000_000L);
    }

    // ----- Priority: refresh before / after the queued write on the real async path --------------

    /**
     * Local asynchronous settlement interleaved with snapshot refreshes on one budget must neither
     * under-charge, over-charge, nor wrongly admit. A queued four-dollar settlement is fenced behind a
     * blocked write so a real snapshot can be taken <em>before</em> the row is committed and again
     * <em>after</em> it is committed. Both times an over-budget request (hold 7 against the 6 left) must
     * be refused, and the final stored amount must be exactly 4 (never 0, never 8).
     */
    @Test
    void refreshBeforeAndAfterTheQueuedWriteNeitherUnderChargesNorOverCharges() throws Exception {
        String url = "jdbc:h2:mem:gated-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.empty());
        // A normal backend reads snapshots and reports balances on the test thread.
        try (var reader = new JdbcStorageBackend(LlmSnapshotCallerTest.config(url), cipher);
                var gated = new GatedPool(url)) {
            new JdbcSchemaMigrator(gated, StandardDatabaseDialect.H2).migrate();
            var writerUsage = new JdbcLlmUsageStore(gated);
            var readerUsage = (JdbcLlmUsageStore) reader.stores().require(LlmUsageStore.class);
            var identities = reader.stores().require(IdentityStore.class);
            String team = identities
                    .createTeam("team-" + UUID.randomUUID(), "", null, List.of())
                    .id();
            String provider = UUID.randomUUID().toString();
            reader.stores()
                    .require(LlmRegistry.class)
                    .createProvider(
                            new LlmRegistry.Provider(
                                    provider, team, "p", "https://example.invalid/v1", "openai", true, false, 0),
                            null);
            var model = new LlmRegistry.Model("model", team, "chat", provider, "native", true, 0);
            readerUsage.spend().replacePricing(provider, "native", 0, PRICE);
            readerUsage.spend().replaceBudget(team, new LlmSpendStore.Budget(0, USD, BigDecimal.TEN));
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(reader.stores());
            try (var prices = new LlmPriceSnapshot(readerUsage);
                    var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled())) {
                var store = new LlmAsyncUsageStore(writerUsage, queue, prices);
                try (store) {
                    // Align the admission window with the real loaded budget so the local reservation is
                    // compared to the published baseline (otherwise a fresh window masks the local hold).
                    long start = loader.load().budgets().teams().get(team).startsAtMs() + 1;
                    // Run the gated body in a try/finally so the blocking queue worker is always released
                    // before the queue here is closed, even if an assertion throws. Otherwise a worker
                    // stuck at the gate would delay or hang shutdown.
                    try {
                        // One admitted request settles exactly four dollars. Its write is blocked at the gate.
                        var key = new LlmUsageStore.Key("primary", 1);
                        assertThat(store.beginRoutedAdmission(
                                                key,
                                                "token-a",
                                                model,
                                                false,
                                                start,
                                                60_000,
                                                false,
                                                route(loader.load().budgets()),
                                                null)
                                        .admitted())
                                .isTrue();
                        assertThat(store.finish(key, SUCCESS, dollars(4), 10, null))
                                .isTrue();

                        // BEFORE the write is confirmed: the database still shows nothing, but the local
                        // reservation of 4 must still refuse a request that would need 7 of the 10 limit.
                        // Under-charging (ignoring the local 4) would wrongly admit it here.
                        assertThat(readerUsage.spend().totals(team, "token-a", null, null))
                                .allSatisfy(
                                        totals -> assertThat(totals.estimated()).isEqualByComparingTo("0"));
                        assertThatThrownBy(() -> store.beginRoutedAdmission(
                                        new LlmUsageStore.Key("probe-before", 1),
                                        "token-a",
                                        model,
                                        false,
                                        start,
                                        60_000,
                                        false,
                                        route(loader.load().budgets(), "7"),
                                        null))
                                .isInstanceOf(LlmSpendStore.Exceeded.class);

                        // Let the single queued write commit, then wait for the queue to drain.
                        gated.openGate();
                        awaitDrained(queue);

                        // AFTER the refresh the baseline now carries the same 4. charged must be
                        // max(local 4, baseline 4) = 4: exactly the stored 4, never a doubled 8.
                        assertThat(readerUsage.spend().totals(team, "token-a", null, null))
                                .singleElement()
                                .satisfies(totals -> {
                                    assertThat(totals.estimated()).isEqualByComparingTo("4");
                                    assertThat(totals.held()).isEqualByComparingTo("0");
                                    assertThat(totals.uncertain()).isEqualByComparingTo("0");
                                });
                        // And a fresh over-budget request is still refused against the refreshed snapshot,
                        // while 6 of the 10 is still available (proved by a fitting request being admitted).
                        assertThatThrownBy(() -> store.beginRoutedAdmission(
                                        new LlmUsageStore.Key("probe-after-over", 1),
                                        "token-a",
                                        model,
                                        false,
                                        start,
                                        60_000,
                                        false,
                                        route(loader.load().budgets(), "7"),
                                        null))
                                .isInstanceOf(LlmSpendStore.Exceeded.class);
                        assertThat(store.beginRoutedAdmission(
                                                new LlmUsageStore.Key("probe-after-fit", 1),
                                                "other-token",
                                                model,
                                                false,
                                                start,
                                                60_000,
                                                false,
                                                route(loader.load().budgets(), "6"),
                                                null)
                                        .admitted())
                                .isTrue();
                        assertThat(readerUsage.aggregate(team, "token-a", null).attempts())
                                .isOne();
                    } finally {
                        // Never leave the single blocking queue worker stranded at the gate: open it
                        // before this try-with-resources closes the queue.
                        gated.openGate();
                    }
                }
            }
        }
    }

    // ----- concurrent begin/finish on one shared budget ---------------------------------------

    @Test
    void concurrentAdmissionsOnOneBudgetAreExactAndNeverOverAdmit() throws Exception {
        var admission = new LlmLocalBudgetAdmission();
        var budget = snapshot(BigDecimal.TEN);
        int requests = 24;
        var start = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var jobs = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < requests; i++) {
                int index = i;
                jobs.add(pool.submit(() -> {
                    start.await();
                    var key = new LlmUsageStore.Key("req-" + index, 1);
                    try {
                        if (!admission.begin(
                                budget,
                                key,
                                "token-" + index,
                                MODEL,
                                pricing("1"),
                                LlmRoutingSignal.Kind.CHAT,
                                1,
                                10_000)) return false;
                    } catch (LlmSpendStore.Exceeded denied) {
                        return false;
                    }
                    admission.finish(key, dollars(1), null, false);
                    return true;
                }));
            }
            start.countDown();
            int admitted = 0;
            for (var job : jobs) if (job.get(30, TimeUnit.SECONDS)) admitted++;
            // Limit 10, one-dollar hold and exactly one-dollar settlement: exactly 10 fit.
            // Under-charging would admit more than 10; over-charging/leaking holds would admit fewer.
            assertThat(admitted).isEqualTo(10);
        }
        // The budget is now exactly exhausted and no admitted request lost its charge as a free slot.
        assertThatThrownBy(() -> admission.begin(
                        budget,
                        new LlmUsageStore.Key("over", 1),
                        "token-x",
                        MODEL,
                        pricing("1"),
                        LlmRoutingSignal.Kind.CHAT,
                        2,
                        10_000))
                .isInstanceOf(LlmSpendStore.Exceeded.class);
    }

    // ----- a refundable rejection releases its hold exactly once -------------------------------

    @Test
    void refundableRejectionsReleaseExactlyTheirOwnHoldUnderConcurrency() throws Exception {
        var admission = new LlmLocalBudgetAdmission();
        var budget = snapshot(BigDecimal.valueOf(4));
        var held = new ArrayList<LlmUsageStore.Key>();
        for (int i = 0; i < 4; i++) held.add(reserve(admission, budget, "hold-" + i, 1));
        // Exactly 2 of the 4 outstanding holds are refundable rejections (actual 0), settled concurrently.
        var start = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var jobs = new ArrayList<Future<?>>();
            for (int i = 0; i < 2; i++) {
                var key = held.get(i);
                jobs.add(pool.submit(() -> {
                    start.await();
                    admission.finish(key, null, null, true);
                    return null;
                }));
            }
            start.countDown();
            for (var job : jobs) job.get(30, TimeUnit.SECONDS);
        }
        // Two dollars are still held by the two untouched reservations, so exactly two dollars are free.
        // Topping up with that exact two leaves the budget full (zero allowance).
        assertThat(admission.begin(
                        budget,
                        new LlmUsageStore.Key("top-up", 1),
                        "c",
                        MODEL,
                        pricing("2"),
                        LlmRoutingSignal.Kind.CHAT,
                        2,
                        10_000))
                .isTrue();
        // Tight boundary: the budget is now exactly full, so a one-dollar request MUST be refused. An
        // over-refund (releasing more than each hold, or refunding the same hold twice) would leave
        // headroom and wrongly admit it here — a coarser probe of 2 or 3 would not catch a small over-refund.
        assertThatThrownBy(() -> admission.begin(
                        budget,
                        new LlmUsageStore.Key("tight", 1),
                        "c",
                        MODEL,
                        pricing("1"),
                        LlmRoutingSignal.Kind.CHAT,
                        2,
                        10_000))
                .isInstanceOf(LlmSpendStore.Exceeded.class);
        // Repeating one of the refunds must be idempotent: the balance is unchanged, so a one-dollar
        // request is still refused (a repeated refund that released again would open headroom).
        admission.finish(held.get(0), null, null, true);
        assertThatThrownBy(() -> admission.begin(
                        budget,
                        new LlmUsageStore.Key("tight-again", 1),
                        "c",
                        MODEL,
                        pricing("1"),
                        LlmRoutingSignal.Kind.CHAT,
                        2,
                        10_000))
                .isInstanceOf(LlmSpendStore.Exceeded.class);
    }

    // ----- unknown / indeterminate completions keep their hold (never refunded) ----------------

    /**
     * A completion whose real cost is unknown must retain its provisional hold as an uncertain charge,
     * never release it as if the call were free. This covers token counts Jackson cannot trust (flagged
     * estimated, negative, or a cached count outside [0, input]) and the modalities with no deterministic
     * actual from tokens alone (image generation/editing, transcription/translation). Each case fills a 5-dollar budget with a
     * 2-dollar hold, so exactly 3 dollars must remain: a 3-dollar request fits and a 4-dollar request is
     * refused. Refunding the hold would leave 5 remaining and wrongly admit the 4-dollar request.
     */
    @Test
    void unknownOrIndeterminateCompletionsKeepTheirHoldInsteadOfRefunding() {
        assertUnknownKeepsHold(
                "estimated",
                LlmRoutingSignal.Kind.CHAT,
                new LlmUsageStore.Counts(1_000_000, 0, null, 1_000_000, null, true));
        assertUnknownKeepsHold("negative-input", LlmRoutingSignal.Kind.CHAT, new LlmUsageStore.Counts(-1, 0, null, -1));
        assertUnknownKeepsHold(
                "cached-over-input",
                LlmRoutingSignal.Kind.CHAT,
                new LlmUsageStore.Counts(1_000_000, 0, 2_000_000L, 1_000_000));
        assertUnknownKeepsHold("image-generation", LlmRoutingSignal.Kind.IMAGE_GENERATION, dollars(1));
        assertUnknownKeepsHold("translation", LlmRoutingSignal.Kind.TRANSLATION, dollars(1));
    }

    private static void assertUnknownKeepsHold(String label, LlmRoutingSignal.Kind kind, LlmUsageStore.Counts counts) {
        var admission = new LlmLocalBudgetAdmission();
        var budget = snapshot(BigDecimal.valueOf(5));
        var key = new LlmUsageStore.Key(label, 1);
        assertThat(admission.begin(budget, key, "c", MODEL, pricing("2"), kind, 1, 10_000))
                .isTrue();
        admission.finish(key, counts, null, false);
        // The 2-dollar hold is retained (as uncertain), so exactly 3 dollars of the 5 remain.
        assertBoundary(admission, budget, label, "3", "4", 1);
    }

    // ----- FUN_ASR is charged by duration, conservatively when it is unknown --------------------

    /**
     * A duration-priced ASR completion charges the actual duration cost, not the provisional hold, in
     * both directions (below and above the hold). A missing duration or a price without an audio rate is
     * unknown and keeps the hold rather than refunding it. Budget 5 with a 2-dollar hold each time.
     */
    @Test
    void asrIsChargedByDurationAndMissingDurationStaysConservative() {
        // Duration cost 1 (below the 2 hold): charged 1, leaving exactly 4.
        var shortAdmission = new LlmLocalBudgetAdmission();
        var shortBudget = snapshot(BigDecimal.valueOf(5));
        var shortKey = new LlmUsageStore.Key("asr-short", 1);
        assertThat(shortAdmission.begin(
                        shortBudget,
                        shortKey,
                        "c",
                        MODEL,
                        asrPricing("2", "1"),
                        LlmRoutingSignal.Kind.FUN_ASR,
                        1,
                        10_000))
                .isTrue();
        shortAdmission.finish(shortKey, null, 1_000L, false);
        assertBoundary(shortAdmission, shortBudget, "asr-short", "4", "5", 1);

        // Duration cost 4 (above the 2 hold): charged 4, leaving exactly 1.
        var longAdmission = new LlmLocalBudgetAdmission();
        var longBudget = snapshot(BigDecimal.valueOf(5));
        var longKey = new LlmUsageStore.Key("asr-long", 1);
        assertThat(longAdmission.begin(
                        longBudget,
                        longKey,
                        "c",
                        MODEL,
                        asrPricing("2", "1"),
                        LlmRoutingSignal.Kind.FUN_ASR,
                        1,
                        10_000))
                .isTrue();
        longAdmission.finish(longKey, null, 4_000L, false);
        assertBoundary(longAdmission, longBudget, "asr-long", "1", "2", 1);

        // Missing duration is unknown: the 2-dollar hold is retained, leaving exactly 3.
        var unknownAdmission = new LlmLocalBudgetAdmission();
        var unknownBudget = snapshot(BigDecimal.valueOf(5));
        var unknownKey = new LlmUsageStore.Key("asr-unknown", 1);
        assertThat(unknownAdmission.begin(
                        unknownBudget,
                        unknownKey,
                        "c",
                        MODEL,
                        asrPricing("2", "1"),
                        LlmRoutingSignal.Kind.FUN_ASR,
                        1,
                        10_000))
                .isTrue();
        unknownAdmission.finish(unknownKey, null, null, false);
        assertBoundary(unknownAdmission, unknownBudget, "asr-unknown", "3", "4", 1);
    }

    @Test
    void uploadDurationCanReplaceItsOriginalHoldOnlyOnce() {
        for (var kind : List.of(LlmRoutingSignal.Kind.TRANSCRIPTION, LlmRoutingSignal.Kind.TRANSLATION)) {
            for (long duration : List.of(1_000L, 4_000L, -1L, 0L, 1_000_000_000_000L)) {
                var budget = snapshot(BigDecimal.valueOf(5));
                var admission = new LlmLocalBudgetAdmission();
                String label = "upload-" + kind + "-" + duration;
                var key = new LlmUsageStore.Key(label, 1);
                assertThat(admission.begin(budget, key, "c", MODEL, asrPricing("2", "1"), kind, 1, 10_000))
                        .isTrue();
                admission.finish(key, null, duration, false);
                admission.finish(key, null, 500L, false);
                int remaining = duration == 1_000L ? 4 : duration == 4_000L ? 1 : 3;
                assertBoundary(
                        admission, budget, label, Integer.toString(remaining), Integer.toString(remaining + 1), 1);
            }
        }
    }

    // ----- a late completion after cancel adds nothing ----------------------------------------

    /**
     * Cancelling a request releases its hold, restoring the full budget; a late completion for the
     * cancelled key must not resurrect a charge. After both steps the whole 5-dollar budget is still
     * available: a 5-dollar request fits and a 6-dollar request is refused.
     */
    @Test
    void lateCompletionAfterCancelAddsNothing() {
        var admission = new LlmLocalBudgetAdmission();
        var budget = snapshot(BigDecimal.valueOf(5));
        var key = new LlmUsageStore.Key("cancel-then-complete", 1);
        assertThat(admission.begin(budget, key, "c", MODEL, pricing("2"), LlmRoutingSignal.Kind.CHAT, 1, 10_000))
                .isTrue();
        admission.cancel(key);
        // The hold was released, so the full budget is available again.
        assertBoundary(admission, budget, "after-cancel", "5", "6", 1);
        // A late completion for the cancelled key must add nothing: still the full budget.
        admission.finish(key, dollars(2), null, false);
        assertBoundary(admission, budget, "after-late-finish", "5", "6", 1);
    }

    // ----- unknown completion keeps its hold through the real async path -----------------------

    /**
     * The same unknown-usage conservation, exercised through the public {@link LlmAsyncUsageStore}: an
     * estimated completion is stored as an uncertain charge (not refunded to zero), so that after the
     * queue drains a refreshed snapshot reports exactly 2 charged and a fresh boundary of {3 fits, 4 refused}.
     */
    @Test
    void unknownCompletionKeepsItsHoldThroughTheAsyncStore() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.empty());
        try (var backend = new JdbcStorageBackend(LlmSnapshotCallerTest.config(url), cipher)) {
            var durable = (JdbcLlmUsageStore) backend.stores().require(LlmUsageStore.class);
            var identities = backend.stores().require(IdentityStore.class);
            String team = identities
                    .createTeam("team-" + UUID.randomUUID(), "", null, List.of())
                    .id();
            String provider = UUID.randomUUID().toString();
            backend.stores()
                    .require(LlmRegistry.class)
                    .createProvider(
                            new LlmRegistry.Provider(
                                    provider, team, "p", "https://example.invalid/v1", "openai", true, false, 0),
                            null);
            var model = new LlmRegistry.Model("model", team, "chat", provider, "native", true, 0);
            durable.spend()
                    .replacePricing(
                            provider,
                            "native",
                            0,
                            new LlmSpendStore.Price(USD, BigDecimal.ONE, null, BigDecimal.ONE, BigDecimal.valueOf(2)));
            durable.spend().replaceBudget(team, new LlmSpendStore.Budget(0, USD, BigDecimal.valueOf(5)));
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(backend.stores());
            try (var prices = new LlmPriceSnapshot(durable);
                    var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled())) {
                var store = new LlmAsyncUsageStore(durable, queue, prices);
                try (store) {
                    var key = new LlmUsageStore.Key("unknown", 1);
                    assertThat(store.beginRoutedAdmission(
                                            key,
                                            "token-a",
                                            model,
                                            false,
                                            System.currentTimeMillis(),
                                            60_000,
                                            false,
                                            route(loader.load().budgets(), "2"),
                                            null)
                                    .admitted())
                            .isTrue();
                    // Estimated counts are unknown: the two-dollar hold must become an uncertain charge.
                    assertThat(store.finish(
                                    key,
                                    SUCCESS,
                                    new LlmUsageStore.Counts(1_000_000, 0, null, 1_000_000, null, true),
                                    10,
                                    null))
                            .isTrue();
                    awaitDrained(queue);
                    // The stored amount is an uncertain 2, not a refund to 0.
                    assertThat(durable.spend().totals(team, "token-a", null, null))
                            .singleElement()
                            .satisfies(totals -> {
                                assertThat(totals.estimated()).isEqualByComparingTo("0");
                                assertThat(totals.uncertain()).isEqualByComparingTo("2");
                            });
                    assertThat(durable.aggregate(team, "token-a", null).attempts())
                            .isOne();
                    // Refreshed balance: 2 charged, exactly 3 remain, so {3 fits, 4 refused}.
                    assertBoundaryViaStore(store, model, loader, "3", "4");
                }
            }
        }
    }

    // ----- concurrent multi-token settlement is exact per caller in the database ---------------

    @Test
    void concurrentTokensForOneTeamSettleExactlyAndARepeatedCompletionIsCountedOnce() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.empty());
        try (var backend = new JdbcStorageBackend(LlmSnapshotCallerTest.config(url), cipher)) {
            var durable = (JdbcLlmUsageStore) backend.stores().require(LlmUsageStore.class);
            var identities = backend.stores().require(IdentityStore.class);
            String team = identities
                    .createTeam("team-" + UUID.randomUUID(), "", null, List.of())
                    .id();
            String provider = UUID.randomUUID().toString();
            backend.stores()
                    .require(LlmRegistry.class)
                    .createProvider(
                            new LlmRegistry.Provider(
                                    provider, team, "p", "https://example.invalid/v1", "openai", true, false, 0),
                            null);
            var model = new LlmRegistry.Model("model", team, "chat", provider, "native", true, 0);
            durable.spend().replacePricing(provider, "native", 0, PRICE);
            durable.spend().replaceBudget(team, new LlmSpendStore.Budget(0, USD, BigDecimal.valueOf(100)));
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(backend.stores());
            try (var prices = new LlmPriceSnapshot(durable);
                    var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled())) {
                var store = new LlmAsyncUsageStore(durable, queue, prices);
                try (store) {
                    int requests = 8;
                    var start = new CountDownLatch(1);
                    var keys = new ArrayList<LlmUsageStore.Key>();
                    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                        var jobs = new ArrayList<Future<Boolean>>();
                        for (int i = 0; i < requests; i++) {
                            int index = i;
                            var key = new LlmUsageStore.Key("team-req-" + index, 1);
                            keys.add(key);
                            var route = route(loader.load().budgets());
                            jobs.add(pool.submit(() -> {
                                start.await();
                                if (!store.beginRoutedAdmission(
                                                key,
                                                "token-" + index,
                                                model,
                                                false,
                                                System.currentTimeMillis(),
                                                60_000,
                                                false,
                                                route,
                                                null)
                                        .admitted()) return false;
                                return store.finish(key, SUCCESS, dollars(1), 10, null);
                            }));
                        }
                        start.countDown();
                        for (var job : jobs)
                            assertThat(job.get(30, TimeUnit.SECONDS)).isTrue();
                    }
                    // A repeated completion for an already-settled key must be counted once. Repeating it
                    // cannot add a second charge or attempt.
                    store.finish(keys.get(0), SUCCESS, dollars(1), 10, null);
                    store.finish(keys.get(0), SUCCESS, dollars(1), 10, null);
                    awaitDrained(queue);

                    // Per-team figures match through the public asynchronous store: 8 attempts, 8
                    // successful, 8 dollars of reported token spend, none pending.
                    var teamAggregate = store.aggregate(team, null, null);
                    assertThat(teamAggregate.attempts()).isEqualTo(requests);
                    assertThat(teamAggregate.succeeded()).isEqualTo(requests);
                    assertThat(teamAggregate.pending()).isZero();
                    assertThat(teamAggregate.total()).isEqualByComparingTo("8000000");
                    assertThat(durable.aggregate(team, null, null).attempts()).isEqualTo(requests);
                    assertThat(durable.spend().totals(team, null, null, null))
                            .singleElement()
                            .satisfies(totals -> {
                                assertThat(totals.estimated()).isEqualByComparingTo("8");
                                assertThat(totals.held()).isEqualByComparingTo("0");
                                assertThat(totals.uncertain()).isEqualByComparingTo("0");
                            });
                    // Each token carries exactly its own one-dollar charge and nothing is left pending,
                    // proved both through the raw spend rows and through the public per-caller aggregate.
                    for (int i = 0; i < requests; i++) {
                        final int index = i;
                        assertThat(durable.spend().totals(team, "token-" + index, null, null))
                                .singleElement()
                                .satisfies(
                                        totals -> assertThat(totals.estimated()).isEqualByComparingTo("1"));
                        var callerAggregate = store.aggregate(team, "token-" + index, null);
                        assertThat(callerAggregate.attempts()).isOne();
                        assertThat(callerAggregate.succeeded()).isOne();
                        assertThat(callerAggregate.total()).isEqualByComparingTo("1000000");
                    }
                }
            }
        }
    }

    // ----- several tokens of one member share one member balance exactly -----------------------

    @Test
    void severalTokensOfTheSameMemberShareOneMemberBalanceExactly() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.empty());
        try (var backend = new JdbcStorageBackend(LlmSnapshotCallerTest.config(url), cipher)) {
            var durable = (JdbcLlmUsageStore) backend.stores().require(LlmUsageStore.class);
            var identities = backend.stores().require(IdentityStore.class);
            String team = identities
                    .createTeam("team-" + UUID.randomUUID(), "", null, List.of())
                    .id();
            String provider = UUID.randomUUID().toString();
            backend.stores()
                    .require(LlmRegistry.class)
                    .createProvider(
                            new LlmRegistry.Provider(
                                    provider, team, "p", "https://example.invalid/v1", "openai", true, false, 0),
                            null);
            String member = UUID.randomUUID().toString();
            var model = memberModel(team, provider, member);
            durable.spend().replacePricing(provider, "native", 0, PRICE);
            durable.spend()
                    .replaceScopedBudget(
                            team,
                            LlmSpendStore.Scope.MEMBER,
                            team,
                            new LlmSpendStore.ScopedBudget(
                                    0, USD, BigDecimal.valueOf(100), LlmSpendStore.Enforcement.BLOCK, List.of()));
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(backend.stores());
            try (var prices = new LlmPriceSnapshot(durable);
                    var queue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled())) {
                var store = new LlmAsyncUsageStore(durable, queue, prices);
                try (store) {
                    int requests = 6;
                    var start = new CountDownLatch(1);
                    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                        var jobs = new ArrayList<Future<Boolean>>();
                        for (int i = 0; i < requests; i++) {
                            int index = i;
                            var key = new LlmUsageStore.Key("member-req-" + index, 1);
                            var route = route(loader.load().budgets());
                            jobs.add(pool.submit(() -> {
                                start.await();
                                if (!store.beginRoutedAdmission(
                                                key,
                                                "member-token-" + index,
                                                model,
                                                false,
                                                System.currentTimeMillis(),
                                                60_000,
                                                false,
                                                route,
                                                null)
                                        .admitted()) return false;
                                return store.finish(key, SUCCESS, dollars(1), 10, null);
                            }));
                        }
                        start.countDown();
                        for (var job : jobs)
                            assertThat(job.get(30, TimeUnit.SECONDS)).isTrue();
                    }
                    awaitDrained(queue);
                    assertThat(durable.aggregate(team, null, null).attempts()).isEqualTo(requests);
                    // The public asynchronous aggregate matches the member balance: 6 attempts settling
                    // 6 dollars, none pending.
                    var teamAggregate = store.aggregate(team, null, null);
                    assertThat(teamAggregate.attempts()).isEqualTo(requests);
                    assertThat(teamAggregate.succeeded()).isEqualTo(requests);
                    assertThat(teamAggregate.pending()).isZero();
                    assertThat(teamAggregate.total()).isEqualByComparingTo("6000000");
                    // Six tokens of one member share one balance that settles to exactly six dollars.
                    var memberTotals = loader.load()
                            .budgets()
                            .members()
                            .get(new JdbcLlmBudgetSnapshot.ScopedKey(
                                    team, LlmSpendStore.Scope.MEMBER, StableKeyHash.sha256(member)));
                    assertThat(memberTotals).isNotNull();
                    assertThat(memberTotals.estimated()).isEqualByComparingTo("6");
                    assertThat(memberTotals.charged()).isEqualByComparingTo("6");
                }
            }
        }
    }

    // ----- helpers ----------------------------------------------------------------------------

    private static LlmRoutingSignal.Attempt route(JdbcLlmBudgetSnapshot budgets) {
        return route(budgets, "1");
    }

    private static LlmRoutingSignal.Attempt route(JdbcLlmBudgetSnapshot budgets, String hold) {
        return new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 60_000, 1L, null, pricing(hold))
                .withBudgets(budgets);
    }

    private static LlmRegistry.Model memberModel(String team, String provider, String member) {
        return new LlmRegistry.Model(
                "model",
                team,
                "chat",
                provider,
                "native",
                true,
                0,
                LlmRegistry.Capability.CHAT,
                null,
                null,
                Map.of(),
                null,
                Map.of(),
                member);
    }

    private static LlmUsageStore.Key reserve(
            LlmLocalBudgetAdmission admission, JdbcLlmBudgetSnapshot snapshot, String id, long now) {
        var key = new LlmUsageStore.Key(id, 1);
        assertThat(admission.begin(
                        snapshot, key, "caller", MODEL, pricing("1"), LlmRoutingSignal.Kind.CHAT, now, 10_000))
                .isTrue();
        return key;
    }

    private static LlmSpendStore.Pricing asrPricing(String hold, String audioPerSecond) {
        return new LlmSpendStore.Pricing(
                1,
                new LlmSpendStore.Price(
                        USD,
                        BigDecimal.ONE,
                        null,
                        BigDecimal.ONE,
                        new BigDecimal(hold),
                        new BigDecimal(audioPerSecond)));
    }

    /**
     * Asserts the exact remaining-allowance boundary on a local admission: a request costing one more than
     * the remaining allowance must be refused and one costing exactly the remaining allowance must be
     * admitted. The over-budget probe runs first (a refusal leaves state untouched), then the fitting one.
     */
    private static void assertBoundary(
            LlmLocalBudgetAdmission admission,
            JdbcLlmBudgetSnapshot budget,
            String label,
            String fits,
            String over,
            long now) {
        assertThatThrownBy(() -> admission.begin(
                        budget,
                        new LlmUsageStore.Key(label + "-over", 1),
                        "c",
                        MODEL,
                        pricing(over),
                        LlmRoutingSignal.Kind.CHAT,
                        now,
                        10_000))
                .as("a request costing one more than the remaining allowance (%s) must be refused", over)
                .isInstanceOf(LlmSpendStore.Exceeded.class);
        var fitting = new LlmUsageStore.Key(label + "-fits", 1);
        assertThat(admission.begin(budget, fitting, "c", MODEL, pricing(fits), LlmRoutingSignal.Kind.CHAT, now, 10_000))
                .as("a request costing exactly the remaining allowance (%s) must be admitted", fits)
                .isTrue();
        // Release the probe so the balance returns to the tested boundary for any further assertion.
        admission.cancel(fitting);
    }

    /** The same boundary probe through the real asynchronous store, against a freshly loaded budget. */
    private static void assertBoundaryViaStore(
            LlmAsyncUsageStore store,
            LlmRegistry.Model model,
            JdbcLlmCompositeSnapshotLoader loader,
            String fits,
            String over)
            throws Exception {
        assertThatThrownBy(() -> store.beginRoutedAdmission(
                        new LlmUsageStore.Key("probe-over", 1),
                        "probe",
                        model,
                        false,
                        System.currentTimeMillis(),
                        60_000,
                        false,
                        route(loader.load().budgets(), over),
                        null))
                .as("a request costing one more than the remaining allowance (%s) must be refused", over)
                .isInstanceOf(LlmSpendStore.Exceeded.class);
        assertThat(store.beginRoutedAdmission(
                                new LlmUsageStore.Key("probe-fits", 1),
                                "probe",
                                model,
                                false,
                                System.currentTimeMillis(),
                                60_000,
                                false,
                                route(loader.load().budgets(), fits),
                                null)
                        .admitted())
                .as("a request costing exactly the remaining allowance (%s) must be admitted", fits)
                .isTrue();
    }

    /** A UTC-day team budget with the given limit and an empty published baseline. */
    private static JdbcLlmBudgetSnapshot snapshot(BigDecimal limit) {
        var window = LlmSpendStore.Period.DAY.window(1, "UTC");
        var budget = new LlmSpendStore.Budget(1, USD, limit);
        var state = new LlmSpendStore.BudgetState(
                budget,
                window.startsAtMs(),
                window.resetsAtMs(),
                new LlmSpendStore.Totals(USD, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO));
        return new JdbcLlmBudgetSnapshot(Map.of("team", state), Map.of(), Map.of());
    }

    /**
     * Waits for the write queue to drain. {@code LlmUsageWriteQueue} exposes no blocking drain signal,
     * so this polls its {@code queued()} counter with a bounded deadline (the existing local tests poll
     * the same counter with a sleeping loop; here we use {@code LockSupport.parkNanos} instead). If it
     * does not drain within the deadline the test fails rather than racing.
     */
    private static void awaitDrained(LlmUsageWriteQueue queue) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (queue.queued() != 0) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("LLM usage write queue did not drain; still " + queue.queued());
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
    }

    /** A pool whose non-owner (queue worker) connections block until the gate is opened. */
    private static final class GatedPool extends HikariDataSource {
        private final Thread owner = Thread.currentThread();
        private final CountDownLatch gate = new CountDownLatch(1);

        GatedPool(String url) {
            super(config(url));
        }

        void openGate() {
            gate.countDown();
        }

        @Override
        public Connection getConnection() throws SQLException {
            if (Thread.currentThread() != owner) {
                try {
                    if (!gate.await(15, TimeUnit.SECONDS)) throw new SQLException("Gated pool was never opened");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new SQLException(interrupted);
                }
            }
            return super.getConnection();
        }
    }

    private static HikariConfig config(String url) {
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(4);
        config.setMinimumIdle(1);
        config.setConnectionTimeout(10_000);
        return config;
    }
}

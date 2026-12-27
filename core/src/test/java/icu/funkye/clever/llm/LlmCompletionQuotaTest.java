package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class LlmCompletionQuotaTest {
    private static final LlmRegistry.Model MODEL =
            new LlmRegistry.Model("model", "team", "chat", "provider", "wire", true, 0);
    private static final String POST = "\"token_accounting\":\"completion\",";
    private final AtomicLong clock = new AtomicLong(1);
    private LlmLocalQuotaAdmission gateway = new LlmLocalQuotaAdmission();

    @Test
    void acceptsTheExplicitOptionOnlyWithinTokenLimits() {
        for (String metric : List.of("tpm", "tpd")) {
            String limit = "\"" + metric + "\":1";
            var explicit = rule(0, POST + limit);
            assertThat(explicit.toJson().path("limits").path("token_accounting").textValue())
                    .isEqualTo("completion");
            assertThat(explicit.definition())
                    .isEqualTo(LlmQuotaPolicy.fromJson(
                            explicit.definition().toJson().toString()));
            assertThat(rule(0, "\"token_accounting\":\"admission\"," + limit)).isEqualTo(rule(0, limit));
        }
        for (String invalid : List.of("null", "true", "1", "\"postpaid\"", "\"Completion\"")) {
            assertThatThrownBy(() -> rule(0, "\"tpm\":2,\"token_accounting\":" + invalid))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> rule(0, POST + "\"rpm\":1")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> rule(0, "\"token_accounting\":\"admission\",\"rpm\":1"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () -> LlmQuotaPolicy.fromJson(
                                """
            {"name":"old","window":"minute","max_requests":2,"token_accounting":"completion"}
            """))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void completionSelectsTheCurrentFixedOrSlidingTokenSlotAndLeavesUnknownUsageFree() {
        for (boolean database : List.of(false, true)) {
            for (String metric : List.of("tpm", "tpd")) {
                long window = metric.equals("tpm") ? 60000L : 86400000L;
                for (boolean sliding : List.of(false, true)) {
                    gateway = new LlmLocalQuotaAdmission();
                    long step = sliding ? (metric.equals("tpm") ? 10000L : 3600000L) : 0;
                    var snapshot = snapshot(rule(
                            1,
                            POST + (sliding ? "\"window_type\":\"sliding\"," : "") + "\"" + metric
                                    + "\":1,\"concurrency\":2"));
                    clock.set(window - 1);
                    begin(snapshot, "before", database);
                    begin(snapshot, "unknown", database);
                    assertThat(denied(snapshot, "no-slots", database).retryAfter())
                            .isZero();
                    gateway.finish(key("unknown"), null);
                    begin(snapshot, "zero", database);
                    gateway.finish(key("zero"), counts(0));
                    begin(snapshot, "cancel", database);
                    gateway.cancel(key("cancel"));
                    clock.set(window);
                    gateway.finish(key("before"), counts(3));
                    gateway.finish(key("before"), counts(0));
                    assertThat(denied(snapshot, "new", database).retryAfter()).isEqualTo((window + step) / 1000);
                    clock.set(2 * window + step - 1);
                    assertThat(denied(snapshot, "nearly", database).retryAfter())
                            .isOne();
                    clock.incrementAndGet();
                    begin(snapshot, "available", database);
                    gateway.finish(key("available"), counts(-1));
                    begin(snapshot, "actual", database);
                    gateway.finish(key("actual"), new LlmUsageStore.Counts(1, 0, null, 1, null, true));
                    assertThat(denied(snapshot, "estimated", database)).isNotNull();
                }
            }
        }
    }

    @Test
    void sweepingAnIdleTeamWhileAStreamIsOpenKeepsItsFutureCharge() {
        var snapshot = snapshot(rule(1, POST + "\"tpm\":2"));
        begin(snapshot, "slow", false);
        clock.set(600000);
        var other = new LlmRegistry.Model("other", "elsewhere", "chat", "provider", "wire", true, 0);
        gateway.begin(snapshot, key("sweep"), "caller", other, clock.get(), 1000, false);
        gateway.finish(key("slow"), counts(2));
        assertThat(denied(snapshot, "late", false).retryAfter()).isEqualTo(60);
        clock.set(540000);
        assertThatThrownBy(() -> begin(snapshot, "clock", false))
                .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        clock.set(660000);
        begin(snapshot, "fresh", false);
    }

    @Test
    void completionAdvancesTheMonotonicSlotAndRollbackCannotCreditEarlierWindows() {
        var snapshot = snapshot(rule(1, POST + "\"tpm\":3"));
        begin(snapshot, "first", false);
        begin(snapshot, "second", false);
        clock.set(120000);
        gateway.finish(key("first"), counts(2));
        clock.set(2);
        assertThatThrownBy(() -> begin(snapshot, "stale", false))
                .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        gateway.finish(key("second"), counts(1));
        clock.set(120000);
        assertThat(denied(snapshot, "joined", false).retryAfter()).isEqualTo(60);
        clock.set(180000);
        begin(snapshot, "next", false);
    }

    @Test
    void switchingAccountingPreservesExistingUsageAndLocksEachAttemptToItsOriginalRule() {
        var local = snapshot(rule(1, "\"tpm\":1"));
        var post = snapshot(rule(2, POST + "\"tpm\":1"));
        var restored = snapshot(rule(3, "\"tpm\":1"));
        begin(local, "pre", true);
        assertThat(denied(post, "pending", true)).isNotNull();
        gateway.finish(key("pre"), counts(0));
        begin(post, "post", true);
        begin(restored, "new", true);
        gateway.finish(key("new"), counts(0));
        gateway.finish(key("post"), counts(3));
        assertThat(denied(restored, "full", true)).isNotNull();
        var reset = snapshot(rule(4, POST + "\"tpm\":1,\"window_type\":\"sliding\""));
        begin(reset, "fresh", true);
        var changed = snapshot(rule(5, POST + "\"tpm\":1"));
        begin(changed, "another", true);
        gateway.finish(key("fresh"), counts(8));
        begin(changed, "free", true);
        gateway.finish(key("another"), counts(1));
        assertThat(denied(changed, "full", true)).isNotNull();
    }

    @Test
    void directTokenChargesStayProvisionalEvenWhenTheConditionalRuleUsesCompletion() {
        var caller = new JdbcLlmQuotaSnapshot.Key("team", LlmQuotaStore.Scope.CALLER, "caller");
        var direct = new JdbcLlmQuotaSnapshot.Window(
                1, new LlmQuotaStore.Limits(null, null, 1L, null), 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO);
        var snapshot = new JdbcLlmQuotaSnapshot(
                Map.of(caller, direct), Map.of("team", List.of(rule(1, POST + "\"tpm\":1"))), Map.of());
        begin(snapshot, "first", false);
        assertThat(denied(snapshot, "direct", false).refusal().dimension()).isEqualTo(LlmQuotaStore.Dimension.TPM);
        gateway.finish(key("first"), null);
        assertThat(denied(snapshot, "retained", false).refusal().dimension()).isEqualTo(LlmQuotaStore.Dimension.TPM);
        begin(snapshot, "database", true);
        gateway.finish(key("database"), counts(1));
        assertThat(denied(snapshot, "conditional", true).refusal()).isNull();
    }

    @Test
    @Timeout(20)
    void simultaneousCompletionsAreCountedOnceIncludingWhenTheirSumExceedsLong() throws Exception {
        var snapshot = snapshot(rule(1, POST + "\"tpm\":" + Long.MAX_VALUE + ",\"concurrency\":64"));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var latch = new CountDownLatch(1);
            for (int i = 0; i < 64; i++) begin(snapshot, "request" + i, false);
            assertThat(denied(snapshot, "capacity", false).retryAfter()).isZero();
            List<Future<Boolean>> writes = IntStream.range(0, 64)
                    .mapToObj(i -> {
                        String id = "request" + i;
                        return executor.submit(() -> {
                            latch.await();
                            gateway.finish(key(id), counts(i == 0 ? Long.MAX_VALUE - 60 : 1));
                            gateway.cancel(key(id));
                            return true;
                        });
                    })
                    .toList();
            latch.countDown();
            for (var f : writes) assertThat(f.get()).isTrue();
            assertThat(denied(snapshot, "saturated", false).retryAfter()).isEqualTo(60);
            clock.set(60000);
            begin(snapshot, "next", false);
        }
    }

    @Test
    void tokenModesUseIndependentWindowsAndDoNotRetainAnExpiredAttempt() {
        var daily = snapshot(rule(1, POST + "\"tpm\":1,\"tpd\":2"));
        clock.set(59_999);
        begin(daily, "slow", true);
        gateway.finish(key("slow"), counts(1));
        clock.incrementAndGet();
        begin(daily, "next", true);
        gateway.finish(key("next"), counts(1));
        assertThat(denied(daily, "day", true).retryAfter()).isEqualTo(86_340);
        clock.set(86_400_000);
        begin(daily, "expired", true);
        clock.addAndGet(300_000_001);
        begin(daily, "fresh", true);
        gateway.finish(key("expired"), counts(12));
        gateway.finish(key("fresh"), null);
        begin(daily, "unused", true);
        gateway.cancel(key("unused"));
        var zero = snapshot(rule(2, POST + "\"tpm\":0"));
        assertThat(denied(zero, "never", false).retryAfter()).isZero();
    }

    @Test
    void failingCompletionClockStillAccountsAtLatestObservedSlotAndReleasesConcurrency() {
        var snapshot = snapshot(rule(1, POST + "\"tpm\":1,\"concurrency\":2"));
        var route = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 300000000, null).withQuotas(snapshot);
        var attempt = new LlmAccountingAttempt(key("error"), "caller", MODEL, false, 0, 300000000, false, route, null);
        assertThat(gateway.begin(snapshot, attempt, true, () -> {
                            if (clock.get() != 1) throw new IllegalStateException();
                            return clock.get();
                        })
                        .tracked())
                .isTrue();
        clock.set(60_000);
        begin(snapshot, "later", false);
        gateway.finish(key("error"), counts(1));
        assertThat(denied(snapshot, "no", false).retryAfter()).isEqualTo(60);
        clock.set(120_000);
        begin(snapshot, "again", false);
    }

    @Test
    void estimatedTokensFollowTheGlobalSwitchInBothModesWithoutRefundingRequestsOrSlots() {
        for (boolean database : List.of(false, true))
            for (String charge : List.of("", POST)) {
                for (var estimates : LlmEstimatedQuota.values()) {
                    for (boolean rolling : List.of(false, true)) {
                        clock.set(1L);
                        gateway = new LlmLocalQuotaAdmission(false, estimates);
                        var snapshot = snapshot(rule(
                                1,
                                charge + "\"concurrency\":1,\"rpm\":3,\"tpm\":3,\"tpd\":3"
                                        + (rolling ? ",\"window_type\":\"sliding\"" : "")));
                        begin(snapshot, "observed", database);
                        gateway.finish(key("observed"), counts(2));
                        begin(snapshot, "mixed", database);
                        // No free concurrency while the estimate is pending. A token reservation may be full too.
                        assertThat(denied(snapshot, "pending", database)).isNotNull();
                        gateway.finish(key("mixed"), new LlmUsageStore.Counts(3, 2, null, 5, null, true));
                        gateway.finish(key("mixed"), counts(0));
                        if (estimates == LlmEstimatedQuota.CHARGE) {
                            assertThat(denied(snapshot, "all-billable", database)
                                            .retryAfter())
                                    .isGreaterThan(3600);
                            continue;
                        }
                        // Exactly one actual unit remains and zero usage leaves that unit untouched.
                        begin(snapshot, "zero", database);
                        gateway.finish(key("zero"), counts(0));
                        assertThat(denied(snapshot, "rpm", database).retryAfter())
                                .isBetween(1L, 70L);
                        clock.set(70001L);
                        begin(snapshot, "reported", database);
                        gateway.finish(key("reported"), counts(1));
                        assertThat(denied(snapshot, "daily", database).retryAfter())
                                .isGreaterThan(3600);
                    }
                }
            }
    }

    @Test
    void omissionKeepsOnlyTheAdmissionReservationAndNoReceiptCanRemoveAnEarlierReport() {
        for (boolean database : List.of(false, true))
            for (String charge : List.of("", POST)) {
                for (var unknown : java.util.Arrays.asList(null, counts(-1))) {
                    gateway = new LlmLocalQuotaAdmission(false, LlmEstimatedQuota.EXCLUDE);
                    var snapshot = snapshot(rule(1, charge + "\"tpm\":2,\"concurrency\":1"));
                    begin(snapshot, "reported", database);
                    gateway.finish(key("reported"), counts(1));
                    begin(snapshot, "absent", database);
                    gateway.finish(key("absent"), unknown);
                    if (!charge.isEmpty()) {
                        begin(snapshot, "remaining", database);
                        gateway.finish(key("remaining"), counts(1));
                    }
                    assertThat(denied(snapshot, "spent", database).retryAfter()).isEqualTo(60);
                }
            }
    }

    @Test
    void anExcludedLateEstimateCannotOffsetTheNextMinuteOrAConcurrentReportedCompletion() {
        for (boolean database : List.of(false, true))
            for (String charge : List.of("", POST)) {
                gateway = new LlmLocalQuotaAdmission(false, LlmEstimatedQuota.EXCLUDE);
                var snapshot = snapshot(rule(1, charge + "\"tpm\":2"));
                clock.set(59000L);
                begin(snapshot, "slow", database);
                clock.set(60000L);
                begin(snapshot, "next", database);
                gateway.finish(key("next"), counts(2));
                gateway.finish(key("slow"), new LlmUsageStore.Counts(1, 2, null, 3, null, true));
                assertThat(denied(snapshot, "still-charged", database).retryAfter())
                        .isEqualTo(60);
                clock.set(120000L);
                begin(snapshot, "ready", database);
                gateway.cancel(key("ready"));
            }
    }

    @Test
    void invalidTotalsCannotCreditADirectWindowOrReleaseAConditionalReservation() {
        for (var estimates : LlmEstimatedQuota.values()) {
            assertThat(estimates.delta(null)).isZero();
            assertThat(estimates.delta(counts(0))).isEqualTo(-1);
            assertThat(estimates.delta(counts(8))).isEqualTo(7);
            assertThat(estimates.delta(counts(Long.MAX_VALUE))).isEqualTo(Long.MAX_VALUE - 1);
            for (boolean approximate : List.of(false, true))
                for (long total : List.of(-1L, Long.MIN_VALUE)) {
                    var invalid = new LlmUsageStore.Counts(0, 0, null, total, null, approximate);
                    assertThat(estimates.delta(invalid))
                            .as("total %d, estimated %s", total, approximate)
                            .isZero();
                    var caller = new JdbcLlmQuotaSnapshot.Key("team", LlmQuotaStore.Scope.CALLER, "caller");
                    var direct = new JdbcLlmQuotaSnapshot.Window(
                            1, new LlmQuotaStore.Limits(null, null, 2L, 2L), 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO);
                    var snapshot = new JdbcLlmQuotaSnapshot(Map.of(caller, direct), Map.of(), Map.of());
                    gateway = new LlmLocalQuotaAdmission(false, estimates);
                    begin(snapshot, "known", false);
                    gateway.finish(key("known"), counts(1));
                    begin(snapshot, "invalid", false);
                    gateway.finish(key("invalid"), invalid);
                    assertThat(denied(snapshot, "retained", false).refusal().dimension())
                            .isEqualTo(LlmQuotaStore.Dimension.DAILY_TOKENS);
                    for (boolean completion : List.of(false, true)) {
                        gateway = new LlmLocalQuotaAdmission(false, estimates);
                        var conditional = snapshot(rule(1, (completion ? POST : "") + "\"tpd\":1,\"concurrency\":1"));
                        begin(conditional, "invalid", true);
                        gateway.finish(key("invalid"), invalid);
                        if (completion) {
                            begin(conditional, "known", true);
                            gateway.finish(key("known"), counts(1));
                        }
                        assertThat(denied(conditional, "held", true).retryAfter())
                                .isEqualTo(86400);
                    }
                }
        }
    }

    private void begin(JdbcLlmQuotaSnapshot snapshot, String id, boolean database) {
        var route = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 300000000, null).withQuotas(snapshot);
        var attempt = new LlmAccountingAttempt(key(id), "caller", MODEL, false, 0, 300000000, false, route, null);
        assertThat(gateway.begin(snapshot, attempt, !database, clock::get)
                        .admission()
                        .admitted())
                .isTrue();
    }

    private LlmQuotaStore.Exceeded denied(JdbcLlmQuotaSnapshot snapshot, String id, boolean database) {
        var error = catchThrowableOfType(LlmQuotaStore.Exceeded.class, () -> begin(snapshot, id, database));
        assertThat(error).isNotNull();
        return error;
    }

    private static LlmUsageStore.Key key(String id) {
        return new LlmUsageStore.Key(id, 1);
    }

    private static LlmUsageStore.Counts counts(long total) {
        return new LlmUsageStore.Counts(total, 0, null, total);
    }

    private static LlmQuotaPolicy rule(long version, String limits) {
        return new LlmQuotaPolicy(
                "rule", version, LlmQuotaPolicy.fromJson("{\"name\":\"test\",\"limits\":{" + limits + "}}"));
    }

    private static JdbcLlmQuotaSnapshot snapshot(LlmQuotaPolicy rule) {
        return new JdbcLlmQuotaSnapshot(Map.of(), Map.of("team", List.of(rule)), Map.of());
    }
}

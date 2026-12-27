package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class LlmCombinedQuotaTest {
    private static final LlmRegistry.Model MODEL =
            new LlmRegistry.Model("model", "team", "chat", "provider", "wire", true, 0);
    private static final String ROLL = "\"window_type\":\"sliding\",";
    private static final String SEVEN =
            ROLL + "\"rps\":1,\"rpm\":2,\"rph\":3,\"rpd\":4,\"tpm\":5,\"tpd\":6,\"concurrency\":1";

    @Test
    void roundTripsTheNestedLimitsWithoutMixingEitherWireFormat() {
        var rule = limits(0, SEVEN);
        var json = rule.toJson();
        assertThat(json.has("max_requests")).isFalse();
        assertThat(json.has("window")).isFalse();
        assertThat(json.has("window_type")).isFalse();
        assertThat(json.path("limits").size()).isEqualTo(8);
        assertThat(json.path("limits").path("window_type").textValue()).isEqualTo("sliding");
        assertThat(json.path("limits").path("rpd").longValue()).isEqualTo(4);
        assertThat(json.path("limits").path("concurrency").longValue()).isEqualTo(1);
        assertThat(LlmQuotaPolicy.fromJson(rule.definition().toJson().toString()))
                .isEqualTo(rule.definition());
        var fixed = limits(1, "\"tpm\":" + Long.MAX_VALUE + ",\"concurrency\":4294967295,\"window_type\":\"fixed\"");
        assertThat(fixed.toJson().path("limits").path("tpm").longValue()).isEqualTo(Long.MAX_VALUE);
        assertThat(fixed.toJson().path("limits").has("window_type")).isFalse();
        assertThat(fixed.toJson().path("limits").path("concurrency").longValue())
                .isEqualTo(4294967295L);
        assertThat(definition("\"limits\":{\"rpm\":3},\"action\":\"reject\""))
                .isEqualTo(limits(2, "\"rpm\":3").definition());
        for (var bad : List.of(
                "\"limits\":null",
                "\"limits\":false",
                "\"limits\":[]",
                "\"limits\":{}",
                "\"limits\":{\"window_type\":\"sliding\"}",
                "\"limits\":{\"rpm\":true}",
                "\"limits\":{\"rps\":1.0}",
                "\"limits\":{\"rpd\":\"1\"}",
                "\"limits\":{\"rpm\":null,\"rph\":1}",
                "\"limits\":{\"concurrency\":4294967296}",
                "\"limits\":{\"tpd\":9223372036854775808}",
                "\"limits\":{\"tpm\":-1}",
                "\"limits\":{\"tps\":1}",
                "\"limits\":{\"rph\":1,\"window_type\":null}",
                "\"limits\":{\"rpd\":1,\"window_type\":\"rolling\"}",
                "\"limits\":{\"rps\":1},\"window\":\"day\"",
                "\"limits\":{\"rps\":1},\"max_requests\":1",
                "\"limits\":{\"rps\":1},\"window_type\":\"fixed\"",
                "\"limits\":{\"rps\":1},\"action\":\"queue\"",
                "\"limits\":{\"rps\":1},\"action\":null",
                "\"window\":\"hour\",\"max_requests\":\"1\"",
                "\"window\":\"day\",\"max_requests\":9223372036854775808",
                "\"window\":\"minute\",\"max_requests\":0",
                "\"window\":\"hour\",\"max_requests\":1,\"action\":\"reject\"")) {
            assertThatThrownBy(() -> definition(bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void limitsCopyTheInputAndEnforceTheSameBoundsForDirectJavaCallers() {
        var caps = new java.util.HashMap<LlmQuotaLimits.Metric, Long>();
        caps.put(LlmQuotaLimits.Metric.RPD, 1L);
        var value = new LlmQuotaLimits(caps, false);
        caps.clear();
        assertThat(value.caps()).containsEntry(LlmQuotaLimits.Metric.RPD, 1L);
        assertThatThrownBy(() -> value.caps().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> new LlmQuotaLimits(null, false)).isInstanceOf(IllegalArgumentException.class);
        caps.put(null, 1L);
        assertThatThrownBy(() -> new LlmQuotaLimits(caps, false)).isInstanceOf(IllegalArgumentException.class);
        caps.clear();
        caps.put(LlmQuotaLimits.Metric.RPM, null);
        assertThatThrownBy(() -> new LlmQuotaLimits(caps, false)).isInstanceOf(IllegalArgumentException.class);
        var base = limits(1, "\"rpm\":1").definition();
        var old = new LlmQuotaPolicy.Definition(
                "combined",
                true,
                base.match(),
                base.group(),
                LlmQuotaPolicy.Window.DAY,
                1,
                List.of(),
                null,
                LlmQuotaConditions.EMPTY,
                false);
        assertThat(old.persistentWindow()).isTrue();
        assertThat(base.persistentWindow()).isFalse();
        assertThatThrownBy(() ->
                        new LlmQuotaPolicy.Definition("missing", true, base.match(), base.group(), null, 1, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LlmQuotaPolicy.Definition(
                        "zero", true, base.match(), base.group(), old.window(), 0, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LlmQuotaPolicy.Definition(
                        "mixed",
                        true,
                        base.match(),
                        base.group(),
                        old.window(),
                        0,
                        List.of(),
                        null,
                        LlmQuotaConditions.EMPTY,
                        false,
                        value))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LlmQuotaPolicy.Definition(
                        "mixed",
                        true,
                        base.match(),
                        base.group(),
                        null,
                        1,
                        List.of(),
                        null,
                        LlmQuotaConditions.EMPTY,
                        false,
                        value))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LlmQuotaPolicy.Definition(
                        "mixed",
                        true,
                        base.match(),
                        base.group(),
                        null,
                        0,
                        List.of(),
                        null,
                        LlmQuotaConditions.EMPTY,
                        true,
                        value))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void everyExplicitZeroBlocksItsDimensionWhileCountOnlySkipsJustTokenCaps() {
        for (String key : List.of("rps", "rpm", "rph", "rpd", "tpm", "tpd", "concurrency")) {
            var gateway = new LlmLocalQuotaAdmission();
            var rule = limits(1, "\"" + key + "\":0");
            assertThat(denied(gateway, "a", 1, true, rule).targetOnly()).isFalse();
            if (key.startsWith("t"))
                assertThat(begin(gateway, "b", 1, false, rule).tracked()).isFalse();
            else assertThat(denied(gateway, "b", 1, false, rule)).isNotNull();
        }
    }

    @Test
    void checksEveryWindowBeforeReservingAndDoesNotShareStateAcrossReplicas() {
        var a = new LlmLocalQuotaAdmission();
        var b = new LlmLocalQuotaAdmission();
        var rule = limits(1, SEVEN);
        var first = begin(a, "first", 1, true, rule);
        assertThat(first.tracked()).isTrue();
        assertThat(first.rates()).isEmpty();
        assertThat(begin(a, "first", 2, true, rule).admission().admitted()).isFalse();
        assertThat(begin(b, "other", 2, true, rule).admission().admitted()).isTrue();
        a.finish(key("first"), counts(3));
        assertThat(denied(a, "blocked", 999, true, rule).retryAfter()).isEqualTo(1);
        begin(a, "second", 1000, true, rule);
        a.finish(key("second"), counts(2));
        assertThat(denied(a, "blocked", 2000, true, rule).retryAfter()).isEqualTo(68);
        assertThat(denied(a, "blocked", 2000, false, rule).retryAfter()).isEqualTo(68);
        begin(a, "third", 70000, true, rule);
        a.finish(key("third"), counts(1));
        assertThat(denied(a, "blocked", 71000, false, rule).retryAfter()).isEqualTo(3829);
        assertThat(denied(a, "blocked", 71000, true, rule).retryAfter()).isEqualTo(89929);
        begin(a, "fourth", 3900000, false, rule);
        a.finish(key("fourth"), null);
        assertThat(denied(a, "blocked", 4000000, false, rule).retryAfter()).isEqualTo(86000);
        begin(a, "after", 90000000, true, rule);
    }

    @Test
    void editsPreserveEveryUnchangedWindowAndOldCompletionsCannotChargeAReusedSlot() {
        var a = new LlmLocalQuotaAdmission();
        var old = limits(1, ROLL + "\"rpm\":2,\"tpd\":12,\"concurrency\":2");
        var revised = limits(2, ROLL + "\"rpm\":1,\"rpd\":2,\"tpd\":10,\"concurrency\":1");
        begin(a, "old", 1, true, old);
        assertThat(denied(a, "lower", 2, true, revised).retryAfter()).isEqualTo(70);
        assertThat(denied(a, "concurrent", 70000, true, revised).retryAfter()).isZero();
        a.finish(key("old"), counts(9));
        begin(a, "new", 70000, true, revised);
        a.finish(key("new"), counts(1));
        assertThat(denied(a, "denied", 70001, true, revised).retryAfter()).isEqualTo(89930);
        assertThatThrownBy(() -> begin(a, "stale", 72000, true, old))
                .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        assertThatThrownBy(() -> begin(a, "rollback", 69000, true, revised))
                .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);

        var local = new LlmLocalQuotaAdmission();
        var token = limits(1, ROLL + "\"tpm\":3");
        begin(local, "late", 1, true, token);
        begin(local, "current", 70000, true, token);
        local.finish(key("late"), counts(Long.MAX_VALUE));
        local.finish(key("current"), counts(2));
        begin(local, "last", 70000, true, token);
        local.finish(key("last"), null);
        assertThat(denied(local, "blocked", 70001, true, token).retryAfter()).isEqualTo(70);
        begin(local, "renewed", 140000, true, token);
    }

    @Test
    void windowEditsKeepSecondsAndConcurrencyAndOnlyResetChangedDimensions() {
        var local = new LlmLocalQuotaAdmission();
        String spec = "\"rps\":1,\"rpm\":2,\"tpm\":1,\"concurrency\":1";
        var fixed = limits(1, spec);
        var sliding = limits(2, ROLL + spec);
        begin(local, "first", 1, true, fixed);
        assertThat(denied(local, "second", 2, true, sliding).retryAfter()).isOne();
        assertThat(denied(local, "held", 1000, true, sliding).retryAfter()).isZero();
        local.finish(key("first"), counts(Long.MAX_VALUE));
        begin(local, "fresh", 1000, true, sliding);
        local.finish(key("fresh"), counts(1));
        var removed = limits(3, ROLL + "\"rpm\":2");
        begin(local, "uncapped", 2000, true, removed);
        local.finish(key("uncapped"), counts(1000));
        var reintroduced = limits(4, ROLL + "\"rpm\":3,\"tpm\":1");
        begin(local, "new", 3000, true, reintroduced);
        local.finish(key("new"), counts(0));
        assertThat(denied(local, "all", 4000, true, reintroduced).retryAfter()).isEqualTo(66);
    }

    @Test
    void failedPlansDoNotSpendCounterCapacityAndSweepingRetainsHeldSlots() {
        var gateway = new LlmLocalQuotaAdmission();
        var concurrency =
                new LlmQuotaPolicy("single", 1, definition("\"group_by\":\"caller\",\"limits\":{\"concurrency\":1}"));
        var extra = limits(1, "\"rpm\":1,\"tpm\":1");
        var single = new JdbcLlmQuotaSnapshot(Map.of(), Map.of("team", List.of(concurrency)), Map.of());
        var held = key("held");
        gateway.begin(single, held, "busy", MODEL, 1, 10000, true);
        var next = key("next");
        for (int i = 0; i < 65534; i++) {
            gateway.begin(single, next, "idle" + i, MODEL, 1, 10000, true);
            gateway.finish(next, null);
        }
        // Only one free counter remains. A rejected two-counter plan must not strand either slot.
        assertThatThrownBy(() -> begin(gateway, "joint", 1, true, extra))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Local LLM rate counters are full");
        gateway.begin(single, next, "last", MODEL, 1, 10000, true);
        gateway.finish(next, null);
        assertThatThrownBy(() -> gateway.begin(single, next, "surplus", MODEL, 1, 10000, true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Local LLM rate counters are full");
        gateway.begin(single, next, "new", MODEL, 1000, 10000, true);
        gateway.finish(next, null);
        assertThatThrownBy(() -> gateway.begin(single, next, "busy", MODEL, 1000, 10000, true))
                .isInstanceOf(LlmQuotaStore.Exceeded.class);
        gateway.cancel(held);
        gateway.begin(single, next, "busy", MODEL, 1000, 10000, true);
    }

    @Test
    void policyChurnRetainsFutureAndActiveCountersAndReloadsTheNextLegacyBaseline() {
        var local = new LlmLocalQuotaAdmission();
        var second = new LlmQuotaPolicy("second", 1, definition("\"window\":\"second\",\"max_requests\":1"));
        var held = limits(1, "\"concurrency\":1");
        begin(local, "future", 5000, true, second);
        local.finish(key("future"), null);
        begin(local, "running", 1000, true, held);
        // Retired policies with no matching bucket still carry a version fence until the next sweep.
        var inactive = definition("\"match\":{\"caller_id\":\"other\"},\"limits\":{\"tpm\":2}");
        for (int i = 2; i < 65_536; i++)
            begin(local, "inactive", 1, true, new LlmQuotaPolicy("retired-" + i, 1, inactive));
        var replacement = new LlmQuotaPolicy("replacement", 1, held.definition());
        assertThatThrownBy(() -> begin(local, "overflow", 1, true, replacement))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Local LLM rate policies are full");
        begin(local, "new", 1000, true, replacement);
        assertThat(denied(local, "busy", 1000, true, held).retryAfter()).isZero();
        assertThatThrownBy(() -> begin(local, "earlier", 2000, true, second))
                .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        var settled = new JdbcLlmQuotaSnapshot(
                Map.of(),
                Map.of("team", List.of(second)),
                Map.of(new JdbcLlmQuotaSnapshot.CounterKey("second", "team"), new JdbcLlmQuotaSnapshot.Counter(6, 1)));
        assertThatThrownBy(() -> local.begin(settled, key("next"), "caller", MODEL, 6000, 1000, true))
                .isInstanceOf(LlmQuotaStore.Exceeded.class);
        begin(local, "later", 7000, true, second);
    }

    @Test
    void completionOverflowNeverFreesAChargeAndExpiredConcurrencyIsReclaimedExactlyOnce() {
        var local = new LlmLocalQuotaAdmission();
        var token = limits(1, "\"tpm\":" + Long.MAX_VALUE);
        begin(local, "huge", 1, true, token);
        begin(local, "cancelled", 2, true, token);
        local.finish(key("huge"), counts(Long.MAX_VALUE));
        local.finish(key("huge"), counts(0));
        local.cancel(key("cancelled"));
        local.cancel(key("cancelled"));
        assertThat(denied(local, "blocked", 3, true, token).retryAfter()).isEqualTo(60);
        begin(local, "next", 60000, true, token);
        local.finish(key("next"), counts(0));
        var minimum = limits(2, "\"tpm\":1");
        begin(local, "invalid", 60001, true, minimum);
        local.finish(key("invalid"), counts(-1));
        assertThat(denied(local, "no-credit", 60002, true, minimum).retryAfter())
                .isEqualTo(60);

        var deferred = new LlmLocalQuotaAdmission(true);
        var one = limits(1, "\"concurrency\":1");
        begin(deferred, "wait", 1, true, one);
        assertThat(denied(deferred, "other", 500000000, true, one).retryAfter()).isZero();
        deferred.activate(key("wait"));
        begin(deferred, "valid", 500000001, true, one);
        deferred.finish(key("wait"), counts(0));
        assertThat(denied(deferred, "blocked", 500000002, true, one).retryAfter())
                .isZero();
        deferred.cancel(key("valid"));
        begin(deferred, "all-free", 500000003, true, one);
    }

    @Test
    @Timeout(20)
    void jointlyReservesConcurrencyAndTokensUnderContentionWithoutLeakingRejectedAttempts() throws Exception {
        var local = new LlmLocalQuotaAdmission();
        var joint = limits(1, "\"rpd\":6,\"tpd\":6,\"concurrency\":3");
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var barrier = new CountDownLatch(1);
            List<Future<String>> contenders = IntStream.range(0, 64)
                    .mapToObj(i -> workers.submit(() -> {
                        barrier.await();
                        try {
                            begin(local, "key" + i, 1000, true, joint);
                            return "key" + i;
                        } catch (LlmQuotaStore.Exceeded refused) {
                            assertThat(refused.retryAfter()).isZero();
                            return "";
                        }
                    }))
                    .toList();
            barrier.countDown();
            int winners = 0;
            for (var worker : contenders) {
                String id = worker.get();
                if (!id.isEmpty()) {
                    winners++;
                }
            }
            assertThat(winners).isEqualTo(3);
            for (var worker : contenders) {
                String id = worker.get();
                if (!id.isEmpty()) local.finish(key(id), counts(1));
            }
            for (int i = 0; i < 3; i++) begin(local, "new" + i, 1001, true, joint);
            assertThat(denied(local, "last", 1001, true, joint).retryAfter()).isEqualTo(86399);
        }
    }

    @Test
    void comparesRollingAndFixedDenialsAgainstAListOfIndividualCompletions() {
        record Usage(long expiry, long units) {}
        for (String metric : List.of("rps", "rpm", "rph", "rpd", "tpm", "tpd")) {
            long duration =
                    switch (metric) {
                        case "rps" -> 1_000;
                        case "rpm", "tpm" -> 60_000;
                        case "rph" -> 3_600_000;
                        default -> 86_400_000;
                    };
            for (boolean rolling : List.of(false, true)) {
                long step = !rolling
                        ? duration
                        : switch (metric) {
                            case "rps" -> 1_000;
                            case "rpm", "tpm" -> 10_000;
                            case "rph" -> 300_000;
                            default -> 3_600_000;
                        };
                var queue = new java.util.ArrayDeque<Usage>();
                var gateway = new LlmLocalQuotaAdmission();
                var random = new java.util.Random(726);
                long now = duration - 2;
                for (int edit = 0; edit < 10; edit++) {
                    long cap = edit % 2 == 0 ? 8 : 4;
                    var rule = limits(edit, (rolling ? ROLL : "") + "\"" + metric + "\":" + cap);
                    for (int index = 0; index < 47; index++) {
                        String id = edit + "-" + index;
                        now += index < 3 ? 1 : random.nextLong(step / 5 + 1);
                        while (!queue.isEmpty() && queue.getFirst().expiry() <= now) queue.removeFirst();
                        long used = queue.stream().mapToLong(Usage::units).sum();
                        if (used >= cap) {
                            long wait = 0;
                            for (var charge : queue) {
                                used -= charge.units();
                                if (used < cap) {
                                    wait = (charge.expiry() - now + 999) / 1000;
                                    break;
                                }
                            }
                            assertThat(denied(gateway, id, now, true, rule).retryAfter())
                                    .as("%s rolling=%s t=%s", metric, rolling, now)
                                    .isEqualTo(wait);
                            continue;
                        }
                        begin(gateway, id, now, true, rule);
                        if (random.nextInt(5) == 0) {
                            gateway.cancel(key(id));
                            continue;
                        }
                        var actual = random.nextInt(5) == 0 ? null : counts(random.nextInt(6));
                        gateway.finish(key(id), actual);
                        long units = metric.startsWith("t") && actual != null ? actual.total() : 1;
                        long expiry = now - now % step + duration + (duration == step ? 0 : step);
                        queue.addLast(new Usage(expiry, units));
                    }
                }
            }
        }
    }

    @Test
    void databaseModeStillMetersConditionalTokensWithoutDoubleChargingDirectLimits() {
        var gateway = new LlmLocalQuotaAdmission();
        var rule = limits(1, "\"tpm\":3");
        var caller = new JdbcLlmQuotaSnapshot.Key(MODEL.teamId(), LlmQuotaStore.Scope.CALLER, "caller");
        var direct = new JdbcLlmQuotaSnapshot.Window(
                1,
                new LlmQuotaStore.Limits(null, null, 1L, 1L),
                0,
                0,
                0,
                java.math.BigDecimal.ONE,
                java.math.BigDecimal.ONE);
        var snapshot =
                new JdbcLlmQuotaSnapshot(Map.of(caller, direct), Map.of(MODEL.teamId(), List.of(rule)), Map.of());
        var chat = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 1000, null).withQuotas(snapshot);
        var first = new LlmAccountingAttempt(key("chat"), "caller", MODEL, false, 0, 1000, false, chat, null);
        assertThat(gateway.begin(snapshot, first, false, () -> 1).tracked()).isTrue();
        gateway.finish(first.key, counts(3));
        var retry = new LlmAccountingAttempt(key("again"), "caller", MODEL, false, 0, 1000, false, chat, null);
        assertThatThrownBy(() -> gateway.begin(snapshot, retry, false, () -> 2))
                .isInstanceOf(LlmQuotaStore.Exceeded.class);
        for (var kind : List.of(LlmRoutingSignal.Kind.COUNT, LlmRoutingSignal.Kind.FUN_ASR)) {
            var route = new LlmRoutingSignal.Attempt(kind, 1, 1000, null).withQuotas(snapshot);
            var excluded = new LlmAccountingAttempt(
                    key(kind.name()),
                    "caller",
                    MODEL,
                    false,
                    0,
                    1000,
                    kind == LlmRoutingSignal.Kind.COUNT,
                    route,
                    null);
            assertThat(gateway.begin(snapshot, excluded, false, () -> 3)
                            .admission()
                            .admitted())
                    .isTrue();
            gateway.finish(excluded.key, counts(8));
        }
        assertThatThrownBy(() -> gateway.begin(snapshot, retry, true, () -> 4))
                .isInstanceOf(LlmQuotaStore.Exceeded.class);
    }

    @Test
    void mixedPolicyDenialAndCancellationLeaveNoPartialCharges() {
        var gateway = new LlmLocalQuotaAdmission();
        var joint = limits(1, SEVEN);
        var shared = new LlmQuotaPolicy("fixed", 1, definition("\"window\":\"day\",\"max_requests\":1"));
        begin(gateway, "used", 1, true, shared);
        assertThat(denied(gateway, "blocked", 2, true, joint, shared).retryAfter())
                .isEqualTo(86400);
        begin(gateway, "free", 3, true, joint);
        gateway.cancel(key("free"));
        begin(gateway, "free", 4, true, joint);
        gateway.finish(key("free"), counts(0));
        assertThat(denied(gateway, "used-up", 5, true, joint).retryAfter()).isEqualTo(1);
    }

    private static LlmUsageStore.Counts counts(long value) {
        return new LlmUsageStore.Counts(value, 0, null, value);
    }

    private static LlmUsageStore.Key key(String id) {
        return new LlmUsageStore.Key(id, 1);
    }

    private static LlmQuotaPolicy.Definition definition(String fields) {
        return LlmQuotaPolicy.fromJson("{\"name\":\"combined\"," + fields + "}");
    }

    private static LlmQuotaPolicy limits(long version, String fields) {
        return new LlmQuotaPolicy("p", version, definition("\"limits\":{" + fields + "}"));
    }

    private static LlmQuotaStore.Exceeded denied(
            LlmLocalQuotaAdmission local, String id, long now, boolean metered, LlmQuotaPolicy... policies) {
        var result = catchThrowableOfType(LlmQuotaStore.Exceeded.class, () -> begin(local, id, now, metered, policies));
        assertThat(result).as(id).isNotNull();
        return result;
    }

    private static LlmLocalQuotaAdmission.Result begin(
            LlmLocalQuotaAdmission local, String id, long now, boolean metered, LlmQuotaPolicy... policies) {
        var snapshot = new JdbcLlmQuotaSnapshot(Map.of(), Map.of("team", List.of(policies)), Map.of());
        return local.begin(snapshot, key(id), "caller", MODEL, now, 100000000, metered);
    }
}

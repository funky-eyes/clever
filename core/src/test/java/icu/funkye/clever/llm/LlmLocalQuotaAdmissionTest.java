package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmLocalQuotaAdmissionTest {
    @Test
    void excludingAnEstimateCannotRefundAConditionalRequestLimit() {
        var quota = new LlmLocalQuotaAdmission(false, LlmEstimatedQuota.EXCLUDE);
        var model = new LlmRegistry.Model("model", "team", "chat", "provider", "upstream", true, 0);
        var snapshot = grouped(1, "\"caller\"", 1);
        var first = new LlmUsageStore.Key("first", 1);
        var next = new LlmUsageStore.Key("next", 1);
        assertThat(quota.begin(snapshot, first, "alice", model, 100, 60000, true)
                        .rates())
                .hasSize(1);
        quota.finish(first, new LlmUsageStore.Counts(20, 9, null, 29, null, true));
        assertThatThrownBy(() -> quota.begin(snapshot, next, "alice", model, 101, 60000, true))
                .isInstanceOf(LlmQuotaStore.Exceeded.class);
        assertThat(quota.begin(snapshot, next, "bob", model, 102, 60000, true)
                        .admission()
                        .admitted())
                .isTrue();
        quota.cancel(next);
        assertThat(quota.begin(snapshot, next, "alice", model, 60_000, 60000, true)
                        .admission()
                        .admitted())
                .isTrue();
    }

    @Test
    void excludingEstimatesOnlyReleasesTokenWindowsOnceAndPreservesRequests() {
        var quota = new LlmLocalQuotaAdmission(false, LlmEstimatedQuota.EXCLUDE);
        var model = new LlmRegistry.Model("model", "team", "chat", "provider", "upstream", true, 0);
        var caller = new JdbcLlmQuotaSnapshot.Key("team", LlmQuotaStore.Scope.CALLER, "alice");
        var limits = new LlmQuotaStore.Limits(3L, 1L, 1L, null);
        var window = new JdbcLlmQuotaSnapshot.Window(1, limits, 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO);
        var snapshot = new JdbcLlmQuotaSnapshot(Map.of(caller, window), Map.of(), Map.of());
        var a = new LlmUsageStore.Key("a", 1);
        var b = new LlmUsageStore.Key("b", 1);
        var c = new LlmUsageStore.Key("c", 1);
        quota.begin(snapshot, a, "alice", model, 10, 60000, true);
        quota.finish(a, new LlmUsageStore.Counts(0, 0, null, 0, null, true));
        // A duplicate release would erase the next attempt's one-token reservation.
        quota.finish(a, new LlmUsageStore.Counts(1, 0, null, 1, null, true));
        assertThat(quota.begin(snapshot, b, "alice", model, 11, 60000, true)
                        .admission()
                        .requests()
                        .remaining())
                .isOne();
        quota.finish(b, null);
        assertThatThrownBy(() -> quota.begin(snapshot, c, "alice", model, 12, 60000, true))
                .isInstanceOfSatisfying(
                        LlmQuotaStore.Exceeded.class,
                        failure -> assertThat(failure.refusal().dimension()).isEqualTo(LlmQuotaStore.Dimension.TPM));
        // A request-only operation can consume the last RPM without touching the full token window.
        assertThat(quota.begin(snapshot, c, "alice", model, 13, 60000, false)
                        .admission()
                        .requests()
                        .remaining())
                .isZero();
        quota.finish(c, null);
        assertThatThrownBy(() -> quota.begin(snapshot, a, "alice", model, 14, 60000, false))
                .isInstanceOfSatisfying(
                        LlmQuotaStore.Exceeded.class,
                        failure -> assertThat(failure.refusal().dimension()).isEqualTo(LlmQuotaStore.Dimension.RPM));
    }

    @Test
    void aLateExcludedEstimateCannotCreditTheCurrentMinuteOrDay() {
        for (long boundary : List.of(60_000L, 86_400_000L)) {
            var quota = new LlmLocalQuotaAdmission(false, LlmEstimatedQuota.EXCLUDE);
            var model = new LlmRegistry.Model("model", "team", "chat", "provider", "upstream", true, 0);
            var caller = new JdbcLlmQuotaSnapshot.Key("team", LlmQuotaStore.Scope.CALLER, "alice");
            boolean minute = boundary == 60_000L;
            var limits = new LlmQuotaStore.Limits(null, null, minute ? 1L : null, minute ? null : 1L);
            var window = new JdbcLlmQuotaSnapshot.Window(1, limits, 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO);
            var snapshot = new JdbcLlmQuotaSnapshot(Map.of(caller, window), Map.of(), Map.of());
            var old = new LlmUsageStore.Key("old", 1);
            var current = new LlmUsageStore.Key("current", 1);
            quota.begin(snapshot, old, "alice", model, boundary - 1, 60000, true);
            quota.begin(snapshot, current, "alice", model, boundary, 60000, true);
            quota.finish(old, new LlmUsageStore.Counts(7, 2, null, 9, null, true));
            quota.finish(current, new LlmUsageStore.Counts(1, 0, null, 1));
            assertThatThrownBy(() -> quota.begin(snapshot, old, "alice", model, boundary + 1, 60000, true))
                    .isInstanceOfSatisfying(LlmQuotaStore.Exceeded.class, failure -> assertThat(
                                    failure.refusal().dimension())
                            .isEqualTo(minute ? LlmQuotaStore.Dimension.TPM : LlmQuotaStore.Dimension.DAILY_TOKENS));
        }
    }

    @Test
    void aDelayedRequestCannotReopenAnEarlierWindowOrEraseCurrentCharges() {
        verifyBoundary(60_000, new LlmQuotaStore.Limits(1L, null, null, null), LlmQuotaStore.Dimension.RPM);
        verifyBoundary(60_000, new LlmQuotaStore.Limits(null, null, 5L, null), LlmQuotaStore.Dimension.TPM);
        verifyBoundary(
                86_400_000, new LlmQuotaStore.Limits(null, null, null, 5L), LlmQuotaStore.Dimension.DAILY_TOKENS);
    }

    private static void verifyBoundary(long boundary, LlmQuotaStore.Limits limit, LlmQuotaStore.Dimension dimension) {
        var quota = new LlmLocalQuotaAdmission();
        var model = new LlmRegistry.Model("model", "team", "chat", "provider", "upstream", true, 0);
        var caller = new JdbcLlmQuotaSnapshot.Key("team", LlmQuotaStore.Scope.CALLER, "alice");
        var window = new JdbcLlmQuotaSnapshot.Window(1, limit, 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO);
        var snapshot = new JdbcLlmQuotaSnapshot(
                Map.of(caller, window), grouped(1, "\"caller\"", 10).policies(), Map.of());
        var current = new LlmUsageStore.Key("current", 1);
        var delayed = new LlmUsageStore.Key("delayed", 1);
        quota.begin(snapshot, current, "alice", model, boundary, 60_000, true);
        quota.finish(current, new LlmUsageStore.Counts(4, 1, null, 5));
        // The old request sampled time before the boundary but acquired the admission lock second.
        assertThatThrownBy(() -> quota.begin(snapshot, delayed, "alice", model, boundary - 1, 60_000, true))
                .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        assertThatThrownBy(() -> quota.begin(snapshot, delayed, "alice", model, boundary + 1, 60_000, true))
                .isInstanceOfSatisfying(
                        LlmQuotaStore.Exceeded.class,
                        e -> assertThat(e.refusal().dimension()).isEqualTo(dimension));
    }

    @Test
    void aDelayedFirstAdmissionCannotResetALaterSnapshotWindow() {
        var quota = new LlmLocalQuotaAdmission();
        var model = new LlmRegistry.Model("model", "team", "chat", "provider", "upstream", true, 0);
        var key = new JdbcLlmQuotaSnapshot.Key("team", LlmQuotaStore.Scope.MODEL, model.id());
        var window = new JdbcLlmQuotaSnapshot.Window(
                1, new LlmQuotaStore.Limits(1L, null, null, null), 1, 0, 1, BigDecimal.ZERO, BigDecimal.ZERO);
        var snapshot = new JdbcLlmQuotaSnapshot(Map.of(key, window), Map.of(), Map.of());
        var attempt = new LlmUsageStore.Key("delayed", 1);
        assertThatThrownBy(() -> quota.begin(snapshot, attempt, "alice", model, 59_999, 100, false))
                .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        assertThatThrownBy(() -> quota.begin(snapshot, attempt, "alice", model, 60_000, 100, false))
                .isInstanceOf(LlmQuotaStore.Exceeded.class);
    }

    @Test
    void rotatingBucketsDoesNotReviveOldVersionsOrLetLateCancellationTouchTheNewWindow() {
        var quota = new LlmLocalQuotaAdmission();
        var model = new LlmRegistry.Model("model", "team", "chat", "provider", "upstream", true, 0);
        var initial = grouped(1, "\"caller\"", 3);
        var revised = grouped(2, "\"caller\"", 1);
        var first = new LlmUsageStore.Key("first", 1);
        quota.begin(revised, first, "alice", model, 59_999, 60_000, true);
        var next = new LlmUsageStore.Key("next", 1);
        assertThatThrownBy(() -> quota.begin(initial, next, "alice", model, 60_000, 60_000, true))
                .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        quota.begin(revised, next, "alice", model, 60_001, 60_000, true);
        quota.cancel(first);
        assertThatThrownBy(() -> quota.begin(revised, first, "alice", model, 60_002, 60_000, true))
                .isInstanceOf(LlmQuotaStore.Exceeded.class);
    }

    @Test
    void changingGroupingAndBackDiscardsAllEarlierBucketsAndDetachesInflightReservations() {
        var quota = new LlmLocalQuotaAdmission();
        var model = new LlmRegistry.Model("model", "team", "chat", "provider", "upstream", true, 0);
        var initial = grouped(1, "[\"caller\",\"model\"]", 1);
        var otherGroup = grouped(2, "\"provider\"", 1);
        var restored = grouped(3, "[\"model\",\"caller\"]", 1);
        var old = new LlmUsageStore.Key("before", 1);
        var another = new LlmUsageStore.Key("before", 2);
        quota.begin(initial, old, "alice", model, 1000, 60_000, true);
        quota.begin(initial, another, "bob", model, 1001, 60_000, true);
        var intermediate = new LlmUsageStore.Key("middle", 1);
        quota.begin(otherGroup, intermediate, "alice", model, 1002, 60_000, true);
        var current = new LlmUsageStore.Key("after", 1);
        assertThat(quota.begin(restored, current, "alice", model, 1003, 60_000, true)
                        .rates()
                        .getFirst()
                        .version())
                .isEqualTo(3);
        quota.begin(restored, new LlmUsageStore.Key("after", 2), "bob", model, 1004, 60_000, true);
        quota.cancel(old);
        quota.cancel(intermediate);
        quota.finish(another, null);
        for (String caller : List.of("alice", "bob")) {
            assertThatThrownBy(() ->
                            quota.begin(restored, new LlmUsageStore.Key("retry", 1), caller, model, 1005, 60_000, true))
                    .isInstanceOf(LlmQuotaStore.Exceeded.class);
        }
    }

    @Test
    void observedGroupingChangeWithoutAnApplicableBucketStillFencesStaleSnapshots() {
        var quota = new LlmLocalQuotaAdmission();
        var model = new LlmRegistry.Model("model", "team", "chat", "provider", "upstream", true, 0);
        var initial = grouped(1, "\"provider\"", 1);
        var missingMember = grouped(2, "\"member\"", 1);
        var restored = grouped(3, "\"provider\"", 1);
        quota.begin(initial, new LlmUsageStore.Key("first", 1), "alice", model, 1000, 60_000, true);
        assertThat(quota.begin(missingMember, new LlmUsageStore.Key("second", 1), "alice", model, 1001, 60_000, true)
                        .rates())
                .isEmpty();
        quota.begin(restored, new LlmUsageStore.Key("third", 1), "alice", model, 1002, 60_000, true);
        var retry = new LlmUsageStore.Key("third", 2);
        assertThatThrownBy(() -> quota.begin(missingMember, retry, "alice", model, 1003, 60_000, true))
                .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        assertThatThrownBy(() -> quota.begin(restored, retry, "alice", model, 1004, 60_000, true))
                .isInstanceOf(LlmQuotaStore.Exceeded.class);
    }

    @Test
    void loweringCapAndReorderingDimensionsPreserveUsageAndBlockOlderPermissiveVersions() {
        var quota = new LlmLocalQuotaAdmission();
        var model = new LlmRegistry.Model("model", "team", "chat", "provider", "upstream", true, 0);
        var initial = grouped(1, "[\"caller\",\"model\"]", 3);
        var revised = grouped(2, "[\"model\",\"api_key\"]", 1);
        var key = new LlmUsageStore.Key("first", 1);
        quota.begin(initial, key, "alice", model, 1000, 60_000, true);
        quota.finish(key, null);
        var next = new LlmUsageStore.Key("first", 2);
        assertThatThrownBy(() -> quota.begin(revised, next, "alice", model, 1001, 60_000, true))
                .isInstanceOf(LlmQuotaStore.Exceeded.class);
        assertThatThrownBy(() -> quota.begin(initial, next, "alice", model, 1002, 60_000, true))
                .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        assertThatThrownBy(() -> quota.begin(revised, next, "alice", model, 1003, 60_000, true))
                .isInstanceOf(LlmQuotaStore.Exceeded.class);
    }

    @Test
    void futureCounterOnFirstUse() {
        var quota = new LlmLocalQuotaAdmission();
        var model = new LlmRegistry.Model("model", "team", "chat", "provider", "upstream", true, 0);
        var baseline =
                Map.of(new JdbcLlmQuotaSnapshot.CounterKey("rule", "alice"), new JdbcLlmQuotaSnapshot.Counter(1, 1));
        var snapshot =
                new JdbcLlmQuotaSnapshot(Map.of(), grouped(1, "\"caller\"", 1).policies(), baseline);
        // The persisted counter belongs to a window that has not started for a request sampled earlier.
        assertThatThrownBy(() ->
                        quota.begin(snapshot, new LlmUsageStore.Key("early", 1), "alice", model, 59_999, 100, true))
                .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        assertThat(quota.begin(snapshot, new LlmUsageStore.Key("bob", 1), "bob", model, 59_999, 100, true)
                        .admission()
                        .admitted())
                .isTrue();
        assertThatThrownBy(() ->
                        quota.begin(snapshot, new LlmUsageStore.Key("at-window", 1), "alice", model, 60_000, 100, true))
                .isInstanceOf(LlmQuotaStore.Exceeded.class);
        assertThat(quota.begin(snapshot, new LlmUsageStore.Key("next-window", 1), "alice", model, 120_000, 100, true)
                        .admission()
                        .admitted())
                .isTrue();
    }

    private static JdbcLlmQuotaSnapshot grouped(long version, String grouping, int limit) {
        var policy = new LlmQuotaPolicy(
                "rule",
                version,
                LlmQuotaPolicy.fromJson(
                        """
                {"name":"rule","group_by":%s,"window":"minute","max_requests":%d}
                """
                                .formatted(grouping, limit)));
        return new JdbcLlmQuotaSnapshot(Map.of(), Map.of("team", List.of(policy)), Map.of());
    }

    @Test
    void changingTheGroupingOrDurationResetsCollidingLegacyKeysWithoutLosingTheCallerScope() {
        var quota = new LlmLocalQuotaAdmission();
        var model = new LlmRegistry.Model("model", "same", "chat", "provider", "upstream", true, 0);
        var key = new JdbcLlmQuotaSnapshot.Key("same", LlmQuotaStore.Scope.CALLER, "same");
        var window = new JdbcLlmQuotaSnapshot.Window(
                1, new LlmQuotaStore.Limits(null, 1L, null, null), 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO);
        int version = 0;
        for (var definition : List.of(
                """
                {"name":"rule","group_by":"team","window":"day","max_requests":1}
                """,
                """
                {"name":"rule","group_by":"caller","window":"day","max_requests":1}
                """,
                """
                {"name":"rule","group_by":"caller","window":"hour","max_requests":1}
                """)) {
            var rule = new LlmQuotaPolicy("rule", version++, LlmQuotaPolicy.fromJson(definition));
            var snapshot = new JdbcLlmQuotaSnapshot(Map.of(key, window), Map.of("same", List.of(rule)), Map.of());
            var attempt = new LlmUsageStore.Key("request-" + version, 1);
            var accepted = quota.begin(snapshot, attempt, "same", model, 1000, 1000, true);
            assertThat(accepted.admission()).isEqualTo(LlmUsageStore.Admission.ADMITTED);
            assertThat(accepted.scopes()).containsExactly(LlmQuotaStore.Scope.CALLER);
            assertThat(accepted.rates().getFirst().bucket()).isEqualTo("same");
            quota.finish(attempt, null);
            assertThatThrownBy(() -> quota.begin(snapshot, attempt, "same", model, 1001, 1000, true))
                    .isInstanceOf(LlmQuotaStore.Exceeded.class);
        }
    }

    @Test
    void reservesOnlyCompleteDimensionsAndKeepsTheExactBucketForSettlementAndCancel() {
        var quota = new LlmLocalQuotaAdmission();
        var model = new LlmRegistry.Model("model", "team", "chat", "provider", "upstream", true, 0);
        var rule = new LlmQuotaPolicy(
                "rule",
                3,
                LlmQuotaPolicy.fromJson(
                        """
                {"name":"rule","group_by":["caller","model"],"window":"minute","max_requests":1}
                """));
        var missing = new LlmQuotaPolicy(
                "missing",
                0,
                LlmQuotaPolicy.fromJson(
                        """
                {"name":"missing","group_by":["model","member"],"window":"minute","max_requests":1}
                """));
        var snapshot = new JdbcLlmQuotaSnapshot(Map.of(), Map.of("team", List.of(rule, missing)), Map.of());
        var first = new LlmUsageStore.Key("one", 1);
        var result = quota.begin(snapshot, first, "caller", model, 61000, 1000, true);
        String bucket = rule.definition().bucket("caller", model, java.time.Instant.ofEpochMilli(61000));
        assertThat(result.rates())
                .containsExactly(
                        new JdbcLlmQuotaSnapshot.DeferredRate("rule", 3, bucket, LlmQuotaPolicy.Window.MINUTE, 1));
        quota.cancel(first);
        var next = new LlmUsageStore.Key("next", 1);
        assertThat(quota.begin(snapshot, next, "caller", model, 61001, 1000, true)
                        .rates())
                .isEqualTo(result.rates());
        assertThatThrownBy(() -> quota.begin(snapshot, first, "caller", model, 61002, 1000, true))
                .isInstanceOfSatisfying(LlmQuotaStore.Exceeded.class, error -> assertThat(error.targetOnly())
                        .isFalse());
        assertThat(quota.begin(snapshot, first, "other", model, 61003, 1000, true)
                        .rates())
                .isNotEqualTo(result.rates());
    }

    @Test
    void cancelledAdmissionReleasesBothDirectAndConditionalReservations() {
        var quota = new LlmLocalQuotaAdmission();
        var model = new LlmRegistry.Model("model", "team", "chat", "provider", "upstream", true, 0);
        var key = new JdbcLlmQuotaSnapshot.Key("team", LlmQuotaStore.Scope.MODEL, "model");
        var window = new JdbcLlmQuotaSnapshot.Window(
                1, new LlmQuotaStore.Limits(1L, null, null, null), 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO);
        var rule = new LlmQuotaPolicy(
                "rule",
                1,
                new LlmQuotaPolicy.Definition(
                        "rule",
                        true,
                        new LlmQuotaPolicy.Match(null, "model", null),
                        LlmQuotaPolicy.Group.TEAM,
                        LlmQuotaPolicy.Window.MINUTE,
                        1,
                        List.of()));
        var snapshot = new JdbcLlmQuotaSnapshot(Map.of(key, window), Map.of("team", List.of(rule)), Map.of());
        var first = new LlmUsageStore.Key("one", 1);
        assertThat(quota.begin(snapshot, first, "caller", model, 1000, 1000, true)
                        .admission()
                        .admitted())
                .isTrue();
        quota.cancel(first);
        assertThat(quota.begin(snapshot, new LlmUsageStore.Key("two", 1), "caller", model, 1000, 1000, true)
                        .admission()
                        .admitted())
                .isTrue();
    }

    @Test
    void conditionalRuleUsesPersistedBaselineAndResetsItsWindow() {
        var quota = new LlmLocalQuotaAdmission();
        var model = new LlmRegistry.Model("model", "team", "chat", "provider", "upstream", true, 0);
        var rule = new LlmQuotaPolicy(
                "policy",
                1,
                new LlmQuotaPolicy.Definition(
                        "rule",
                        true,
                        new LlmQuotaPolicy.Match(null, null, "provider"),
                        LlmQuotaPolicy.Group.TEAM,
                        LlmQuotaPolicy.Window.MINUTE,
                        2,
                        List.of()));
        var key = new JdbcLlmQuotaSnapshot.CounterKey("policy", "team");
        var snapshot = new JdbcLlmQuotaSnapshot(
                Map.of(), Map.of("team", List.of(rule)), Map.of(key, new JdbcLlmQuotaSnapshot.Counter(0, 1)));
        assertThat(quota.begin(snapshot, new LlmUsageStore.Key("one", 1), "caller", model, 1000, 100, true)
                        .admission()
                        .admitted())
                .isTrue();
        assertThatThrownBy(
                        () -> quota.begin(snapshot, new LlmUsageStore.Key("two", 1), "caller", model, 1001, 100, true))
                .isInstanceOf(LlmQuotaStore.Exceeded.class)
                .satisfies(error -> assertThat(((LlmQuotaStore.Exceeded) error).targetOnly())
                        .isTrue());
        assertThat(quota.begin(snapshot, new LlmUsageStore.Key("next", 1), "caller", model, 61_000, 100, true)
                        .admission()
                        .admitted())
                .isTrue();
    }

    @Test
    void enforcesLocalConcurrencyAndMinuteLimitsAndReconcilesTokens() {
        var quota = new LlmLocalQuotaAdmission();
        var model = new LlmRegistry.Model("model", "team", "chat", "provider", "upstream", true, 0);
        var key = new JdbcLlmQuotaSnapshot.Key("team", LlmQuotaStore.Scope.CALLER, "caller");
        var window = new JdbcLlmQuotaSnapshot.Window(
                1, new LlmQuotaStore.Limits(3L, 1L, 5L, 20L), 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO);
        var snapshot = new JdbcLlmQuotaSnapshot(Map.of(key, window), Map.of(), Map.of());
        var first = new LlmUsageStore.Key("first", 1);
        assertThat(quota.begin(snapshot, first, "caller", model, 1000, 10_000, true)
                        .admission()
                        .admitted())
                .isTrue();
        assertThatThrownBy(() ->
                        quota.begin(snapshot, new LlmUsageStore.Key("second", 1), "caller", model, 1001, 10_000, true))
                .isInstanceOf(LlmQuotaStore.Exceeded.class);
        quota.finish(first, new LlmUsageStore.Counts(4, 2, null, 6));
        assertThatThrownBy(() ->
                        quota.begin(snapshot, new LlmUsageStore.Key("third", 1), "caller", model, 1002, 10_000, true))
                .isInstanceOf(LlmQuotaStore.Exceeded.class);
        assertThat(quota.begin(snapshot, new LlmUsageStore.Key("next-minute", 1), "caller", model, 61_000, 10_000, true)
                        .admission()
                        .admitted())
                .isTrue();
    }

    @Test
    void callerDenialBlocksFailoverAndKeepsDirectDiagnosticsOnlyForTheLongestWait() {
        var model = new LlmRegistry.Model("model", "team", "chat", "provider", "upstream", true, 0);
        var target = new JdbcLlmQuotaSnapshot.Key("team", LlmQuotaStore.Scope.TARGET, "provider");
        var caller = new JdbcLlmQuotaSnapshot.Key("team", LlmQuotaStore.Scope.CALLER, "caller");
        var rpm = new JdbcLlmQuotaSnapshot.Window(
                1, new LlmQuotaStore.Limits(1L, null, null, null), 0, 0, 1, BigDecimal.ZERO, BigDecimal.ZERO);
        var request = new LlmUsageStore.Key("blocked", 1);
        var policies = grouped(1, "\"caller\"", 1).policies();
        var baseline =
                Map.of(new JdbcLlmQuotaSnapshot.CounterKey("rule", "caller"), new JdbcLlmQuotaSnapshot.Counter(0, 1));
        var tied = new JdbcLlmQuotaSnapshot(Map.of(caller, rpm, target, rpm), policies, baseline);
        var quota = new LlmLocalQuotaAdmission();
        assertThatThrownBy(() -> quota.begin(tied, request, "caller", model, 1000, 500, false))
                .isInstanceOfSatisfying(LlmQuotaStore.Exceeded.class, e -> {
                    assertThat(e.targetOnly()).isFalse();
                    assertThat(e.refusal()).isEqualTo(new LlmQuotaStore.Refusal(LlmQuotaStore.Dimension.RPM, 1, 59));
                });
        var targetFirst = new JdbcLlmQuotaSnapshot(Map.of(target, rpm), policies, baseline);
        assertThatThrownBy(() -> quota.begin(targetFirst, request, "caller", model, 1000, 500, false))
                .isInstanceOfSatisfying(LlmQuotaStore.Exceeded.class, e -> {
                    assertThat(e.targetOnly()).isFalse();
                    assertThat(e.retryAfter()).isEqualTo(59);
                    assertThat(e.refusal()).isNull();
                });
    }

    @Test
    void rejectedLeaseCannotConsumeEitherDirectOrGroupedCapacity() {
        var quota = new LlmLocalQuotaAdmission();
        var model = new LlmRegistry.Model("model", "team", "chat", "provider", "upstream", true, 0);
        var key = new JdbcLlmQuotaSnapshot.Key("team", LlmQuotaStore.Scope.CALLER, "caller");
        var window = new JdbcLlmQuotaSnapshot.Window(
                1, new LlmQuotaStore.Limits(1L, null, 1L, 1L), 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO);
        var snapshot = new JdbcLlmQuotaSnapshot(
                Map.of(key, window), grouped(1, "\"caller\"", 1).policies(), Map.of());
        var request = new LlmUsageStore.Key("overflow", 1);
        assertThatThrownBy(() -> quota.begin(snapshot, request, "caller", model, 1000, Long.MAX_VALUE, true))
                .isInstanceOf(ArithmeticException.class);
        var admitted = quota.begin(snapshot, request, "caller", model, 1000, 1000, true);
        assertThat(admitted.scopes()).containsExactly(LlmQuotaStore.Scope.CALLER);
        assertThat(admitted.rates()).hasSize(1);
    }

    @Test
    void saturatedLeaseIndexRecoversWhenEqualDeadlinesExpireTogether() {
        var quota = new LlmLocalQuotaAdmission();
        var model = new LlmRegistry.Model("model", "team", "chat", "provider", "upstream", true, 0);
        var snapshot = grouped(1, "\"caller\"", 8193);
        for (int i = 1; i <= 8192; i++) {
            quota.begin(snapshot, new LlmUsageStore.Key("batch", i), "caller", model, 1000, 100, false);
        }
        var next = new LlmUsageStore.Key("next", 1);
        assertThatThrownBy(() -> quota.begin(snapshot, next, "caller", model, 1099, 100, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Local LLM quota tracking is full");
        assertThat(quota.begin(snapshot, next, "caller", model, 1100, 100, false)
                        .admission()
                        .admitted())
                .isTrue();
        quota.finish(next, null);
        assertThatThrownBy(() -> quota.begin(snapshot, next, "caller", model, 1101, 100, false))
                .isInstanceOf(LlmQuotaStore.Exceeded.class);
    }

    @Test
    void reclaimOnlyRemovesInactiveUnconfiguredCountersFromEarlierDays() {
        var quota = new LlmLocalQuotaAdmission();
        var model = new LlmRegistry.Model("model", "team", "chat", "provider", "upstream", true, 0);
        var window = new JdbcLlmQuotaSnapshot.Window(
                1, new LlmQuotaStore.Limits(null, 1L, null, null), 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO);
        var active = new JdbcLlmQuotaSnapshot.Key("team", LlmQuotaStore.Scope.CALLER, "active");
        var retained = new JdbcLlmQuotaSnapshot.Key("team", LlmQuotaStore.Scope.CALLER, "retained");
        var limits = new java.util.HashMap<JdbcLlmQuotaSnapshot.Key, JdbcLlmQuotaSnapshot.Window>();
        limits.put(active, window);
        limits.put(retained, window);
        for (int i = 2; i < 65_536; i++) {
            limits.put(new JdbcLlmQuotaSnapshot.Key("team", LlmQuotaStore.Scope.CALLER, "retired-" + i), window);
        }
        var initial = new JdbcLlmQuotaSnapshot(limits, Map.of(), Map.of());
        var slow = new LlmUsageStore.Key("slow", 1);
        var next = new LlmUsageStore.Key("next", 1);
        long day = 86_400_000;
        quota.begin(initial, slow, "active", model, 1000, day, false);
        for (var key : limits.keySet()) {
            if (key.equals(active)) continue;
            quota.begin(initial, next, key.target(), model, 1000, 500, false);
            quota.finish(next, null);
        }
        var fresh = new JdbcLlmQuotaSnapshot.Key("team", LlmQuotaStore.Scope.CALLER, "new");
        var revised = new JdbcLlmQuotaSnapshot(Map.of(fresh, window, retained, window), Map.of(), Map.of());
        // A stale request at capacity cannot reclaim a newer day's inactive counter.
        quota.begin(initial, next, "retired-2", model, day, 500, false);
        quota.finish(next, null);
        assertThatThrownBy(() -> quota.begin(revised, next, "new", model, 1001, 500, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Local LLM quota counters are full");
        quota.begin(revised, next, "new", model, day, 500, false);
        quota.finish(next, null);
        assertThatThrownBy(() -> quota.begin(initial, next, "active", model, day, 500, false))
                .isInstanceOf(LlmQuotaStore.Exceeded.class);
        quota.finish(slow, null);
        assertThat(quota.begin(initial, next, "active", model, day, 500, false)
                        .admission()
                        .admitted())
                .isTrue();
    }

    @Test
    void mixedLeasesReleaseBothScopesExactlyOnceWithoutRefundingExpiredRequests() {
        var quota = new LlmLocalQuotaAdmission();
        var model = new LlmRegistry.Model("model", "team", "chat", "provider", "upstream", true, 0);
        var caller = new JdbcLlmQuotaSnapshot.Key("team", LlmQuotaStore.Scope.CALLER, "caller");
        var target = new JdbcLlmQuotaSnapshot.Key("team", LlmQuotaStore.Scope.TARGET, "provider");
        var window = new JdbcLlmQuotaSnapshot.Window(
                1, new LlmQuotaStore.Limits(20L, 3L, null, null), 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO);
        var snapshot = new JdbcLlmQuotaSnapshot(Map.of(caller, window, target, window), Map.of(), Map.of());
        var slow = new LlmUsageStore.Key("slow", 1);
        var first = new LlmUsageStore.Key("short", 1);
        var second = new LlmUsageStore.Key("short", 2);
        var next = new LlmUsageStore.Key("next", 1);
        quota.begin(snapshot, slow, "caller", model, 1000, 500, false);
        quota.begin(snapshot, first, "caller", model, 1001, 99, false);
        quota.begin(snapshot, second, "caller", model, 1002, 98, true);
        assertThatThrownBy(() -> quota.begin(snapshot, next, "caller", model, 1099, 500, false))
                .isInstanceOfSatisfying(LlmQuotaStore.Exceeded.class, e -> assertThat(e.targetOnly())
                        .isFalse());
        var result = quota.begin(snapshot, next, "caller", model, 1100, 500, false);
        assertThat(result.scopes()).containsExactly(LlmQuotaStore.Scope.CALLER, LlmQuotaStore.Scope.TARGET);
        assertThat(result.admission().requests().remaining()).isEqualTo(16);
        quota.cancel(first);
        quota.finish(second, null);
        quota.begin(snapshot, first, "caller", model, 1101, 500, false);
        assertThatThrownBy(() -> quota.begin(snapshot, second, "other", model, 1102, 500, false))
                .isInstanceOfSatisfying(LlmQuotaStore.Exceeded.class, e -> assertThat(e.targetOnly())
                        .isTrue());
        quota.finish(slow, null);
        quota.cancel(slow);
        quota.begin(snapshot, second, "caller", model, 1103, 500, true);
        assertThatThrownBy(() -> quota.begin(snapshot, slow, "caller", model, 1104, 500, false))
                .isInstanceOf(LlmQuotaStore.Exceeded.class);
        quota.cancel(next);
        quota.begin(snapshot, slow, "caller", model, 1104, 500, false);
    }

    @Test
    void duplicateAttemptsAndExpiredLeasesDoNotBlockForever() {
        var quota = new LlmLocalQuotaAdmission();
        var model = new LlmRegistry.Model("model", "team", "chat", "provider", "upstream", true, 0);
        var key = new JdbcLlmQuotaSnapshot.Key("team", LlmQuotaStore.Scope.MODEL, "model");
        var window = new JdbcLlmQuotaSnapshot.Window(
                1, new LlmQuotaStore.Limits(null, 1L, null, null), 0, 0, 0, BigDecimal.ZERO, BigDecimal.ZERO);
        var snapshot = new JdbcLlmQuotaSnapshot(Map.of(key, window), Map.of(), Map.of());
        var first = new LlmUsageStore.Key("first", 1);
        assertThat(quota.begin(snapshot, first, "caller", model, 1000, 100, true)
                        .admission()
                        .admitted())
                .isTrue();
        assertThat(quota.begin(snapshot, first, "caller", model, 1001, 100, true)
                        .admission()
                        .admitted())
                .isFalse();
        assertThat(quota.begin(snapshot, new LlmUsageStore.Key("next", 1), "caller", model, 1100, 100, true)
                        .admission()
                        .admitted())
                .isTrue();
    }
}

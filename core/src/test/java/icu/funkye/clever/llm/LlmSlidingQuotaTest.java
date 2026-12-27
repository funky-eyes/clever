package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class LlmSlidingQuotaTest {
    private static final LlmRegistry.Model MODEL =
            new LlmRegistry.Model("id", "team", "Chat", "provider", "wire", true, 0);

    @Test
    void sweepingAnUnrelatedTeamNeverReopensAnExpiredWindowOnClockRollback() {
        for (var mode : List.of("fixed", "sliding")) {
            var quota = new LlmLocalQuotaAdmission();
            var limit = rule("minute", mode, 1, 1);
            begin(quota, "first", 1, limit);
            var snapshot = new JdbcLlmQuotaSnapshot(Map.of(), Map.of("team", List.of(limit)), Map.of());
            var other = new LlmRegistry.Model("other", "elsewhere", "Chat", "provider", "wire", true, 0);
            assertThat(quota.begin(snapshot, key("unrelated"), "caller", other, 120_000, 100, false)
                            .admission()
                            .admitted())
                    .isTrue();
            assertThatThrownBy(() -> begin(quota, "late", 2, limit))
                    .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
            begin(quota, "fresh", 120_000, limit);
        }
    }

    @Test
    void aSharedAlternativeOrAliasTagCannotBecomeTargetSpecificOnFallback() {
        var selected = MODEL.withBudgetTags(new LlmBudgetTags(Map.of(), Map.of("tier", "silver"), Map.of()));
        for (var entry : Map.of(
                        """
                {"logic":"or","children":[{"dimension":"provider","operator":"==","value":"provider"},
                   {"dimension":"model","operator":"==","value":"id"}]}""",
                                false,
                        """
                {"logic":"or","children":[{"dimension":"provider","operator":"==","value":"provider"},
                   {"dimension":"model","operator":"==","value":"other"}]}""",
                                true,
                        """
                {"logic":"and","negate":true,"children":[{"dimension":"provider","operator":"==","value":"provider"},
                   {"dimension":"member","operator":"==","value":"other"}]}""",
                                false,
                        """
                {"dimension":"model_tag:tier","operator":"==","value":"silver"}""", false,
                        """
                {"dimension":"model_tag:tier","operator":"~=","value":"gold"}""", true,
                        """
                {"logic":"and","children":[{"dimension":"provider","operator":"==","value":"provider"},
                   {"dimension":"model","operator":"==","value":"id"}]}""",
                                true)
                .entrySet()) {
            var limit = new LlmQuotaPolicy(
                    "rule",
                    1,
                    LlmQuotaPolicy.fromJson(
                            """
                {"name":"fallback","window":"minute","max_requests":1,"conditions":[%s]}"""
                                    .formatted(entry.getKey())));
            var quota = new LlmLocalQuotaAdmission();
            var snapshot = new JdbcLlmQuotaSnapshot(Map.of(), Map.of("team", List.of(limit)), Map.of());
            quota.begin(snapshot, key("first"), "caller", selected, 1, 500, false);
            var denied = catchThrowableOfType(
                    LlmQuotaStore.Exceeded.class,
                    () -> quota.begin(snapshot, key("second"), "caller", selected, 2, 500, false));
            assertThat(denied).isNotNull();
            assertThat(denied.targetOnly()).as(entry.getKey()).isEqualTo(entry.getValue());
        }
    }

    @Test
    void explicitSlidingKeepsTheCurrentAndPrecedingCompleteBucketsOnEachInstance() {
        check("minute", 60_000, 10_000);
        check("hour", 3_600_000, 300_000);
        check("day", 86_400_000, 3_600_000);
    }

    private static void check(String window, long duration, long step) {
        var initial = rule(window, "sliding", 1, 1);
        var definition = initial.definition();
        assertThat(definition.toJson().path("window_type").textValue()).isEqualTo("sliding");
        assertThat(LlmQuotaPolicy.fromJson(definition.toJson().toString())).isEqualTo(definition);
        var a = new LlmLocalQuotaAdmission();
        var b = new LlmLocalQuotaAdmission();
        long first = duration - 1;
        assertThat(begin(a, "first", first, initial).rates()).isEmpty();
        assertThat(begin(b, "second", duration, initial).admission().admitted()).isTrue();
        a.finish(key("first"), null);
        assertThat(delay(a, duration, initial)).isEqualTo(duration / 1000);
        assertThat(delay(a, duration * 2 - 1, initial)).isEqualTo(1);
        assertThat(begin(a, "current", duration * 2, initial).admission().admitted())
                .isTrue();
        assertThat(delay(a, duration * 2, initial)).isEqualTo((duration + step) / 1000);
        assertThat(delay(b, duration * 2, initial)).isEqualTo(step / 1000);
        assertThat(begin(b, "after", duration * 2 + step, initial).admission().admitted())
                .isTrue();
    }

    @Test
    void retryWaitsForEnoughExpiredSubBucketsAndIgnoresLateCancellationOfReusedSlots() {
        var quota = new LlmLocalQuotaAdmission();
        var initial = rule("minute", "sliding", 1, 4);
        var revised = rule("minute", "sliding", 2, 2);
        begin(quota, "old", 1, initial);
        begin(quota, "middle", 10000, initial);
        begin(quota, "later", 20000, initial);
        begin(quota, "last", 30000, initial);
        assertThat(delay(quota, 30001, revised)).isEqualTo(60);
        assertThatThrownBy(() -> begin(quota, "stale", 30002, initial))
                .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        assertThatThrownBy(() -> begin(quota, "rollback", 29000, revised))
                .isInstanceOf(BoundedSnapshot.SnapshotUnavailableException.class);
        quota.cancel(key("middle"));
        assertThat(delay(quota, 39999, revised)).isEqualTo(51);
        quota.cancel(key("later"));
        assertThat(delay(quota, 40000, revised)).isEqualTo(30);
        begin(quota, "new", 70000, revised);
        quota.cancel(key("old"));
        assertThat(delay(quota, 70001, revised)).isEqualTo(30);
        quota.cancel(key("new"));
        assertThat(begin(quota, "new", 70002, revised).admission().admitted()).isTrue();
        assertThat(delay(quota, 70003, revised)).isEqualTo(30);
    }

    @Test
    void explicitFixedIsCompatibleAndWindowModeChangesDetachOldCharges() {
        var quota = new LlmLocalQuotaAdmission();
        var fixed = rule("minute", "fixed", 1, 1);
        assertThat(fixed.definition().toJson().has("window_type")).isFalse();
        var sliding = rule("minute", "sliding", 2, 1);
        var restored = rule("minute", "fixed", 3, 1);
        begin(quota, "fixed", 1000, fixed);
        assertThat(delay(quota, 2000, fixed)).isEqualTo(58);
        begin(quota, "sliding", 2000, sliding);
        quota.cancel(key("fixed"));
        assertThat(delay(quota, 2100, sliding)).isEqualTo(68);
        begin(quota, "restored", 3000, restored);
        quota.cancel(key("sliding"));
        assertThat(delay(quota, 4000, restored)).isEqualTo(56);
        begin(quota, "next", 60000, restored);
        assertThatThrownBy(() -> rule("second", "sliding", 1, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> rule("second", "rolling", 1, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> rule("day", "SLIDING", 1, 1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void noPartialReservationOnRejectionAndNoChargeOnDuplicateOrUnmatchedInput() {
        var quota = new LlmLocalQuotaAdmission();
        var sliding = rule("minute", "sliding", 1, 1);
        var fixed = new LlmQuotaPolicy("other", 1, rule("second", "fixed", 1, 1).definition());
        begin(quota, "first", 1000, fixed);
        assertThat(delay(quota, 1001, sliding, fixed)).isEqualTo(1);
        begin(quota, "second", 1002, sliding);
        assertThat(begin(quota, "second", 1002, sliding).admission().admitted()).isFalse();
        quota.cancel(key("second"));
        begin(quota, "third", 1003, sliding);
        assertThat(delay(quota, 1004, sliding)).isEqualTo(69);
        long dayLater = 86_400_000;
        begin(quota, "future", dayLater, sliding);
        assertThat(delay(quota, dayLater + 1, sliding)).isEqualTo(70);
    }

    private static long delay(LlmLocalQuotaAdmission quota, long now, LlmQuotaPolicy... rules) {
        var error = catchThrowableOfType(LlmQuotaStore.Exceeded.class, () -> begin(quota, "rejected", now, rules));
        assertThat(error).isNotNull();
        return error.retryAfter();
    }

    private static LlmLocalQuotaAdmission.Result begin(
            LlmLocalQuotaAdmission quota, String id, long now, LlmQuotaPolicy... policies) {
        var snapshot = new JdbcLlmQuotaSnapshot(Map.of(), Map.of("team", List.of(policies)), Map.of());
        return quota.begin(snapshot, key(id), "caller", MODEL, now, 200_000_000, false);
    }

    private static LlmUsageStore.Key key(String id) {
        return new LlmUsageStore.Key(id, 1);
    }

    private static LlmQuotaPolicy rule(String window, String mode, long version, long cap) {
        return new LlmQuotaPolicy(
                "rule",
                version,
                LlmQuotaPolicy.fromJson(
                        """
                {"name":"cap","window":"%s","window_type":"%s","max_requests":%d}"""
                                .formatted(window, mode, cap)));
    }
}

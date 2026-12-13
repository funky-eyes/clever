package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class LlmReplicaQuotaAdmissionTest {
    private static final LlmRegistry.Model MODEL =
            new LlmRegistry.Model("model", "team", "chat", "provider", "upstream", true, 0);
    private static final JdbcLlmQuotaSnapshot.Key CALLER =
            new JdbcLlmQuotaSnapshot.Key("team", LlmQuotaStore.Scope.CALLER, "caller");

    @Test
    void eachReplicaAppliesRevisedLimitsToItsOwnActiveWindow() {
        var a = new LlmLocalQuotaAdmission();
        var b = new LlmLocalQuotaAdmission();
        var initial = snapshot(1, 1, 10, 0, 0);
        var first = consumeMinute(a, initial, "a");
        var second = consumeMinute(b, initial, "b");
        a.finish(first, new LlmUsageStore.Counts(4, 1, null, 5));
        b.finish(second, new LlmUsageStore.Counts(1, 1, null, 2));

        // Raising RPM and lowering the token cap must preserve each replica's local usage.
        var revised = snapshot(2, 2, 5, 2, 7);
        assertThat(refusal(a, revised))
                .isEqualTo(new LlmQuotaStore.Refusal(LlmQuotaStore.Dimension.DAILY_TOKENS, 5, 86_399));
        assertThat(b.begin(revised, new LlmUsageStore.Key("b2", 1), "caller", MODEL, 1000, 10_000, true)
                        .admission()
                        .requests())
                .isEqualTo(new LlmQuotaStore.RequestWindow(2, 0, 59));

        // A fresh instance initializes from the supplied settled baseline.
        assertThat(refusal(new LlmLocalQuotaAdmission(), revised))
                .isEqualTo(new LlmQuotaStore.Refusal(LlmQuotaStore.Dimension.DAILY_TOKENS, 5, 86_399));
    }

    private static LlmUsageStore.Key consumeMinute(
            LlmLocalQuotaAdmission node, JdbcLlmQuotaSnapshot snapshot, String requestId) {
        var request = new LlmUsageStore.Key(requestId, 1);
        assertThat(node.begin(snapshot, request, "caller", MODEL, 1000, 10_000, true)
                        .admission()
                        .requests())
                .isEqualTo(new LlmQuotaStore.RequestWindow(1, 0, 59));
        assertThat(refusal(node, snapshot)).isEqualTo(new LlmQuotaStore.Refusal(LlmQuotaStore.Dimension.RPM, 1, 59));
        return request;
    }

    private static LlmQuotaStore.Refusal refusal(LlmLocalQuotaAdmission node, JdbcLlmQuotaSnapshot snapshot) {
        var denied = catchThrowableOfType(
                LlmQuotaStore.Exceeded.class,
                () -> node.begin(snapshot, new LlmUsageStore.Key("blocked", 1), "caller", MODEL, 1000, 10_000, true));
        assertThat(denied).isNotNull();
        return denied.refusal();
    }

    private static JdbcLlmQuotaSnapshot snapshot(long version, long rpm, long daily, long requests, long settled) {
        var tokens = BigDecimal.valueOf(settled);
        var limits = new LlmQuotaStore.Limits(rpm, null, null, daily);
        var window = new JdbcLlmQuotaSnapshot.Window(version, limits, 0, 0, requests, tokens, tokens);
        return new JdbcLlmQuotaSnapshot(Map.of(CALLER, window), Map.of(), Map.of());
    }
}

package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

class LlmUsageEventCodecTest {
    private static void verifyFormats(LlmUsageEvent.AttemptCompleted event, int version) throws IOException {
        var charged = LlmUsageEventCodec.Receipt.capture(event, LlmEstimatedQuota.CHARGE);
        var legacy = LlmUsageEventCodec.encode(charged);
        assertThat(legacy[3]).isEqualTo((byte) version);
        assertThat(LlmUsageEventCodec.decode(legacy)).isEqualTo(charged);
        var next = LlmUsageEventCodec.Receipt.capture(event, LlmEstimatedQuota.EXCLUDE);
        var encoded = LlmUsageEventCodec.encode(next);
        assertThat(encoded).hasSameSizeAs(legacy);
        if (event.counts() == null || !event.counts().estimated()) {
            assertThat(encoded).containsExactly(legacy);
            legacy[3] += 2;
            assertThatThrownBy(() -> LlmUsageEventCodec.decode(legacy)).isInstanceOf(IOException.class);
        } else {
            assertThat(encoded[3]).isEqualTo((byte) (version + 2));
            assertThat(next.estimates()).isEqualTo(LlmEstimatedQuota.EXCLUDE);
        }
        assertThat(LlmUsageEventCodec.decode(encoded)).isEqualTo(next);
        for (int invalid : List.of(0, 5)) {
            encoded[3] = (byte) invalid;
            assertThatThrownBy(() -> LlmUsageEventCodec.decode(encoded)).isInstanceOf(IOException.class);
        }
    }

    static LlmUsageEvent.AttemptCompleted sample(boolean full) {
        var model = new LlmRegistry.Model(
                "alias",
                "team",
                "研发版",
                "provider",
                "native",
                true,
                2,
                LlmRegistry.Capability.CHAT,
                "catalog",
                null,
                Map.of("tier", "a"),
                "account",
                Map.of("dept", "b"),
                "member");
        var price = new LlmSpendStore.Pricing(
                3,
                new LlmSpendStore.Price(
                        LlmSpendStore.Currency.CNY,
                        BigDecimal.TEN,
                        BigDecimal.ONE,
                        BigDecimal.ONE,
                        BigDecimal.ONE,
                        BigDecimal.valueOf(0.01)));
        var attempt = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 2, 5000, 3L, false, price, true)
                .withAttribution(new LlmUsageAttribution("1".repeat(64), "2".repeat(64), "3".repeat(64)));
        return new LlmUsageEvent.AttemptCompleted(
                new LlmUsageStore.Key("request", 2),
                "credential",
                model,
                false,
                100,
                5000,
                false,
                full ? attempt : null,
                full ? "account" : null,
                full ? price : null,
                List.of(LlmQuotaStore.Scope.MODEL),
                List.of(new JdbcLlmQuotaSnapshot.DeferredRate("policy", 1, "caller", LlmQuotaPolicy.Window.MINUTE, 10)),
                LlmStreamOutcome.SUCCESS,
                full ? new LlmUsageStore.Counts(70, 30, 1L, 100, 3L, true) : null,
                full ? 100L : null,
                120,
                null,
                false,
                false);
    }

    @Test
    void authenticatedJournalPreservesEffectiveTagsWithoutReevaluatingNewPolicy() throws Exception {
        var event = sample(true);
        var tags = new TreeMap<String, String>();
        for (int i = 0; i < 96; i++) tags.put("key" + i, "value");
        var tagged =
                event.model().withBudgetTags(new LlmBudgetTags(tags, Map.of("region", "东"), Map.of("region", "西")));
        var attempt = new LlmAccountingAttempt(
                event.key(), event.credentialId(), tagged, false, 100, 5000, false, event.route(), event.accountId());
        var completed = attempt.event(event.outcome(), event.counts(), null, 1, null, false, false);
        verifyFormats(completed, 2);
        tags.put("overflow", "extra");
        assertThatThrownBy(() -> new LlmBudgetTags(tags, Map.of(), Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void replayContainsTheOriginalAccountingInputs() throws Exception {
        for (boolean full : List.of(true, false)) {
            var value = sample(full);
            verifyFormats(value, 1);
            var bytes = LlmUsageEventCodec.encode(new LlmUsageEventCodec.Receipt(value, LlmEstimatedQuota.CHARGE));
            assertThat(LlmUsageEventCodec.decode(bytes).event()).isEqualTo(value);
            assertThatThrownBy(() -> LlmUsageEventCodec.decode(Arrays.copyOf(bytes, bytes.length + 1)))
                    .isInstanceOf(IOException.class);
            assertThatThrownBy(() -> LlmUsageEventCodec.decode(Arrays.copyOf(bytes, bytes.length - 1)))
                    .isInstanceOf(IOException.class);
            bytes[0]++;
            assertThatThrownBy(() -> LlmUsageEventCodec.decode(bytes)).isInstanceOf(IOException.class);
        }
    }

    @Test
    void unpricedAndFallbackAttemptsKeepTheirExactNullability() throws Exception {
        var model = new LlmRegistry.Model("alias", "team", "chat", "provider", "native", true, 1);
        var amount = BigDecimal.ONE;
        for (Boolean fallback : Arrays.asList(null, true)) {
            var price = new LlmSpendStore.Pricing(
                    11,
                    fallback == null
                            ? null
                            : new LlmSpendStore.Price(LlmSpendStore.Currency.USD, amount, null, amount, amount));
            var route = new LlmRoutingSignal.Attempt(LlmRoutingSignal.Kind.CHAT, 1, 10000, null, fallback, price);
            var event = new LlmUsageEvent.AttemptCompleted(
                    new LlmUsageStore.Key("id", 1),
                    "caller",
                    model,
                    true,
                    7,
                    10000,
                    false,
                    route,
                    null,
                    price,
                    List.of(),
                    List.of(),
                    LlmStreamOutcome.SUCCESS,
                    new LlmUsageStore.Counts(2, 3, null, 5),
                    null,
                    10,
                    1L,
                    false,
                    false);
            verifyFormats(event, 1);
        }
        assertThatThrownBy(() -> LlmUsageEventCodec.decode(new byte[256 * 1024]))
                .isInstanceOf(IOException.class);
    }
}

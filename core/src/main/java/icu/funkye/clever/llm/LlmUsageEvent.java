package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;

import java.util.List;
import java.util.Objects;

/** In-process usage data; transport serialization and durable delivery are not implied. */
public sealed interface LlmUsageEvent {
    String requestId();

    /** One completed attempt; requestId and attempt number form its durable idempotency key. */
    record AttemptCompleted(
            LlmUsageStore.Key key,
            String credentialId,
            LlmRegistry.Model model,
            boolean streaming,
            long startedMillis,
            long leaseMillis,
            boolean countOnly,
            LlmRoutingSignal.Attempt route,
            String accountId,
            LlmSpendStore.Pricing pricing,
            List<LlmQuotaStore.Scope> quotaScopes,
            List<JdbcLlmQuotaSnapshot.DeferredRate> rates,
            LlmStreamOutcome outcome,
            LlmUsageStore.Counts counts,
            Long audioMillis,
            long duration,
            Long first,
            boolean refundable,
            boolean audio)
            implements LlmUsageEvent {
        public AttemptCompleted {
            Objects.requireNonNull(key);
            Objects.requireNonNull(key.requestId());
            if (route != null && (route.quotas() != null || route.budgets() != null))
                throw new IllegalArgumentException("Usage event must not contain admission snapshots");
            quotaScopes = List.copyOf(quotaScopes);
            rates = List.copyOf(rates);
        }

        @Override
        public String requestId() {
            return key.requestId();
        }

        @Override
        public String toString() {
            return "LlmUsageEvent.AttemptCompleted[redacted]";
        }
    }

    record ExplanationCreated(
            String requestId, LlmUsageStore.ExplanationOwner owner, LlmUsageStore.RouteExplanation explanation)
            implements LlmUsageEvent {
        public ExplanationCreated {
            Objects.requireNonNull(requestId);
            Objects.requireNonNull(owner);
            Objects.requireNonNull(explanation);
        }

        @Override
        public String toString() {
            return "LlmUsageEvent.ExplanationCreated[redacted]";
        }
    }

    record ExplanationFinished(
            LlmUsageStore.ExplanationOwner owner, String requestId, LlmUsageStore.GuardedStreamOutcome outcome)
            implements LlmUsageEvent {
        public ExplanationFinished {
            Objects.requireNonNull(owner);
            Objects.requireNonNull(requestId);
            Objects.requireNonNull(outcome);
        }

        @Override
        public String toString() {
            return "LlmUsageEvent.ExplanationFinished[redacted]";
        }
    }
    /** Compatibility with the trusted legacy scope-only Java API. */
    record LegacyExplanationFinished(String scope, String requestId, LlmUsageStore.GuardedStreamOutcome outcome)
            implements LlmUsageEvent {
        public LegacyExplanationFinished {
            Objects.requireNonNull(scope);
            Objects.requireNonNull(requestId);
            Objects.requireNonNull(outcome);
        }

        @Override
        public String toString() {
            return "LlmUsageEvent.LegacyExplanationFinished[redacted]";
        }
    }
}

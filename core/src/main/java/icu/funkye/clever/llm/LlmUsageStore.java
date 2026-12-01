package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.List;

public interface LlmUsageStore {
    record Key(String requestId, int attempt) {
        public Key {
            if (requestId == null || requestId.isEmpty() || attempt < 1) throw new IllegalArgumentException();
        }
    }

    /** Cache reads and writes are included in input. Null cache counts were omitted by the provider. */
    record Counts(long input, long output, Long cached, long total, Long cacheCreation, boolean estimated) {
        public Counts(long input, long output, Long cached, long total, Long cacheCreation) {
            this(input, output, cached, total, cacheCreation, false);
        }

        public Counts(long input, long output, Long cached, long total) {
            this(input, output, cached, total, null);
        }
    }

    boolean begin(Key key, String credentialId, LlmRegistry.Model model, boolean streaming, long startedMillis)
            throws SQLException;

    default boolean begin(
            Key key,
            String credentialId,
            LlmRegistry.Model model,
            boolean streaming,
            long startedMillis,
            long leaseMillis)
            throws SQLException {
        return begin(key, credentialId, model, streaming, startedMillis);
    }

    /** Reserve request and concurrency capacity only. Finalize the attempt with null usage counts. */
    default boolean beginCount(
            Key key, String credentialId, LlmRegistry.Model model, long startedMillis, long leaseMillis)
            throws SQLException {
        throw new SQLException("Token-counting admission unavailable");
    }

    default boolean beginRouted(
            Key key,
            String credentialId,
            LlmRegistry.Model model,
            boolean streaming,
            long startedMillis,
            long leaseMillis,
            boolean countOnly,
            LlmRoutingSignal.Attempt attempt)
            throws SQLException {
        return countOnly
                ? beginCount(key, credentialId, model, startedMillis, leaseMillis)
                : begin(key, credentialId, model, streaming, startedMillis, leaseMillis);
    }

    boolean finish(Key key, LlmStreamOutcome outcome, Counts counts, long durationNanos, Long firstContentNanos)
            throws SQLException;

    default boolean finish(
            Key key,
            LlmStreamOutcome outcome,
            Counts counts,
            long durationNanos,
            Long firstContentNanos,
            boolean refundable)
            throws SQLException {
        return finish(key, outcome, counts, durationNanos, firstContentNanos);
    }

    record Attempt(
            int ordinal,
            String operation,
            String alias,
            String providerId,
            String providerModel,
            Boolean fallback,
            boolean streaming,
            long startedMillis,
            String outcome,
            String usageState,
            Long durationNanos,
            Long firstContentNanos,
            Long inputTokens,
            Long outputTokens,
            Long totalTokens) {}

    default List<Attempt> diagnostics(String scope, String requestId) throws SQLException {
        return List.of();
    }

    default LlmSpendStore spend() {
        return null;
    }

    record Aggregate(
            long requests,
            long attempts,
            long pending,
            long reported,
            long unavailable,
            long incomplete,
            long succeeded,
            long clientClosed,
            long timedOut,
            long upstreamErrors,
            long shutdown,
            long firstContentEvents,
            BigDecimal input,
            BigDecimal output,
            BigDecimal cached,
            BigDecimal total,
            BigDecimal cacheCreation,
            Estimates estimates) {}

    record Estimates(long successful, long attempts, BigDecimal input, BigDecimal output, BigDecimal total) {}

    default Aggregate aggregate(String team, String caller, String model) throws SQLException {
        return aggregate(team, caller, model, null);
    }

    Aggregate aggregate(String team, String caller, String model, String provider) throws SQLException;
}

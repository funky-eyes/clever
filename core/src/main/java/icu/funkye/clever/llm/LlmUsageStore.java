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

    default boolean beginRouted(
            Key key,
            String credentialId,
            LlmRegistry.Model model,
            boolean streaming,
            long startedMillis,
            long leaseMillis,
            boolean countOnly,
            LlmRoutingSignal.Attempt attempt,
            String accountId)
            throws SQLException {
        return beginRouted(key, credentialId, model, streaming, startedMillis, leaseMillis, countOnly, attempt);
    }

    record Admission(boolean admitted, LlmQuotaStore.RequestWindow requests) {
        public static final Admission ADMITTED = new Admission(true, null);
        public static final Admission DUPLICATE = new Admission(false, null);
    }

    default Admission beginRoutedAdmission(
            Key key,
            String credentialId,
            LlmRegistry.Model model,
            boolean streaming,
            long startedMillis,
            long leaseMillis,
            boolean countOnly,
            LlmRoutingSignal.Attempt attempt,
            String accountId)
            throws SQLException {
        return beginRouted(
                        key, credentialId, model, streaming, startedMillis, leaseMillis, countOnly, attempt, accountId)
                ? Admission.ADMITTED
                : Admission.DUPLICATE;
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

    /** Only a successful upload with an exact positive duration can release its provisional hold. */
    static boolean chargeableUpload(LlmStreamOutcome outcome, Long millis) {
        return outcome == LlmStreamOutcome.SUCCESS && millis != null && millis > 0 && millis <= 999_999_999_999L;
    }

    /** Duration-priced inference usage is reported in milliseconds independently of token counts. */
    default boolean finishAudio(
            Key key,
            LlmStreamOutcome outcome,
            Long audioDurationMillis,
            long durationNanos,
            Long firstContentNanos,
            boolean refundable)
            throws SQLException {
        return finish(key, outcome, null, durationNanos, firstContentNanos, refundable);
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
            Long totalTokens,
            String accountId,
            Long audioDurationMillis) {
        public Attempt(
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
                Long totalTokens,
                String accountId) {
            this(
                    ordinal,
                    operation,
                    alias,
                    providerId,
                    providerModel,
                    fallback,
                    streaming,
                    startedMillis,
                    outcome,
                    usageState,
                    durationNanos,
                    firstContentNanos,
                    inputTokens,
                    outputTokens,
                    totalTokens,
                    accountId,
                    null);
        }
    }

    default List<Attempt> diagnostics(String scope, String requestId) throws SQLException {
        return List.of();
    }

    /** Includes a semantic lookup slot in addition to the bounded inference attempts. */
    default List<Attempt> explanationAttempts(String scope, String requestId) throws SQLException {
        return diagnostics(scope, requestId);
    }

    record RouteSkip(String providerId, String reason) {}

    record RouteAttemptFailure(int ordinal, String reason) {}

    String GUARDED_STREAM_PENDING = "stream_guardrail_pending";

    enum GuardedStreamOutcome {
        COMPLETED("completed"),
        BLOCKED("guardrail_blocked"),
        UNAVAILABLE("guardrail_unavailable");

        private final String reason;

        GuardedStreamOutcome(String reason) {
            this.reason = reason;
        }

        public String reason() {
            return reason;
        }
    }

    record RouteExplanation(
            String alias,
            String strategy,
            int status,
            String reason,
            List<RouteSkip> skips,
            List<RouteAttemptFailure> attemptFailures) {
        public RouteExplanation {
            skips = List.copyOf(skips);
            attemptFailures = List.copyOf(attemptFailures);
        }
    }

    /** Metadata for the request explanation owner. The identity key is a digest, never a bearer. */
    record ExplanationOwner(String scope, String callerId, String identityKey, boolean localToken) {}

    default void saveExplanation(String requestId, ExplanationOwner owner, RouteExplanation explanation)
            throws SQLException {}

    default void finishGuardedStreamExplanation(String scope, String requestId, GuardedStreamOutcome outcome)
            throws SQLException {}

    default void finishGuardedStreamExplanation(ExplanationOwner owner, String requestId, GuardedStreamOutcome outcome)
            throws SQLException {
        finishGuardedStreamExplanation(owner.scope(), requestId, outcome);
    }

    /** With no owner filters, the request must already have operator authorization for the exact scope. */
    default RouteExplanation explanation(String scope, String requestId, String identityKey, String sessionSubject)
            throws SQLException {
        return null;
    }

    default int purgeExpiredExplanations() throws SQLException {
        return 0;
    }

    default LlmSpendStore spend() {
        return null;
    }

    enum AttributionGroup {
        IDENTITY,
        USER,
        ISSUER,
        MAPPING
    }

    record IdentityUsage(
            String userKey,
            String issuerKey,
            String mappingKey,
            long requests,
            long attempts,
            long reported,
            long estimated,
            BigDecimal input,
            BigDecimal output,
            BigDecimal total,
            BigDecimal estimatedTotal) {
        private static final java.util.regex.Pattern KEY = java.util.regex.Pattern.compile("[0-9a-f]{64}");

        public IdentityUsage {
            validateKey(userKey);
            validateKey(issuerKey);
            validateKey(mappingKey);
        }

        private static void validateKey(String key) {
            if (key != null && !KEY.matcher(key).matches()) {
                throw new IllegalStateException("Invalid stored usage attribution key");
            }
        }

        @Override
        public String toString() {
            return "IdentityUsage[redacted]";
        }
    }

    /** For an authorized team only. Use either [fromMs, toMs) by attempt start or one request ID. */
    default List<IdentityUsage> identityUsage(
            String team, long fromMs, long toMs, String requestId, AttributionGroup group, int limit)
            throws SQLException {
        throw new java.sql.SQLFeatureNotSupportedException("Usage attribution unavailable");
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
            Estimates estimates,
            BigDecimal audioDurationMillis) {}

    record Estimates(long successful, long attempts, BigDecimal input, BigDecimal output, BigDecimal total) {}

    default Aggregate aggregate(String team, String caller, String model) throws SQLException {
        return aggregate(team, caller, model, null);
    }

    Aggregate aggregate(String team, String caller, String model, String provider) throws SQLException;
}

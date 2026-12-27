package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;

import java.util.function.LongSupplier;

/**
 * Selected once per gateway. A backend owns its reservation and settlement contract.
 * Per-gateway limits are checked before capacity and backend admission.
 */
abstract class LlmAccountingStrategy {
    final LlmLocalQuotaAdmission quotas;

    LlmAccountingStrategy(LlmLocalQuotaAdmission quotas) {
        this.quotas = quotas;
    }

    final LlmUsageStore.Admission reserveRates(
            LlmAccountingAttempt attempt,
            LlmRoutingSignal.Attempt route,
            LongSupplier clock,
            LlmRequestQuota.Claim claim) {
        var snapshot = route == null ? null : route.quotas();
        var local = LlmUsageStore.Admission.ADMITTED;
        if (snapshot != null) {
            var reservation = quotas.begin(snapshot, attempt, metered(attempt), clock, claim);
            local = reservation.admission();
            if (!local.admitted()) return local;
            attempt.quotaScopes = reservation.scopes();
            attempt.rates = reservation.rates();
            // Sliding and combined limits need completion and cancellation even without a deferred SQL counter.
            attempt.quotaTracked = reservation.tracked();
        }
        return local;
    }

    abstract boolean metered(LlmAccountingAttempt attempt);

    /** Called after local rate admission. Refusal must not leave a partial backend reservation. */
    abstract boolean reserve(LlmAccountingAttempt attempt, LlmRoutingSignal.Attempt route);

    void cancelLocal(LlmAccountingAttempt attempt) {
        if (attempt.quotaTracked) quotas.cancel(attempt.key);
    }

    final void releaseRates(LlmAccountingAttempt attempt, LlmUsageStore.Counts counts) {
        if (attempt.quotaTracked) quotas.finish(attempt.key, counts);
    }

    abstract boolean settle(
            LlmAccountingAttempt attempt,
            LlmStreamOutcome outcome,
            LlmUsageStore.Counts counts,
            Long audioMillis,
            long duration,
            Long first,
            boolean refundable,
            boolean audio,
            LlmUsageJournal journal);

    /** Only best-effort local delivery may admit an attempt without a tracking slot. */
    boolean permitsUntracked() {
        return false;
    }

    void dropped(boolean countOnly) {
        throw new LlmBillingHealth.Unverified();
    }

    abstract boolean finishUntracked(
            LlmUsageStore.Key key,
            LlmStreamOutcome outcome,
            LlmUsageStore.Counts counts,
            Long audioMillis,
            long duration,
            Long first,
            boolean refundable,
            boolean audio);
}

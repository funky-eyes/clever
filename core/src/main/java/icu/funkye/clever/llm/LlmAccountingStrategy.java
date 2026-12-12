package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;

import java.sql.SQLException;

/**
 * Selected once per gateway. A backend owns its reservation, settlement and journal replay contract.
 * The common admission step owns per-gateway limits and rolls them back on any unsuccessful reservation.
 */
abstract class LlmAccountingStrategy {
    final LlmLocalQuotaAdmission quotas;

    LlmAccountingStrategy(LlmLocalQuotaAdmission quotas) {
        this.quotas = quotas;
    }

    final LlmUsageStore.Admission admit(LlmAccountingAttempt attempt, LlmRoutingSignal.Attempt route) {
        var snapshot = route == null ? null : route.quotas();
        var local = LlmUsageStore.Admission.ADMITTED;
        if (snapshot != null
                && (!snapshot.limits().isEmpty() || !snapshot.policies().isEmpty())) {
            local = quotas.begin(snapshot, attempt);
            if (!local.admitted()) return local;
        }
        boolean accepted = false;
        try {
            accepted = reserve(attempt, route);
            return accepted ? local : LlmUsageStore.Admission.DUPLICATE;
        } finally {
            if (!accepted && attempt.quotaTracked) quotas.cancel(attempt.key);
        }
    }

    /** Called after local rate admission. Refusal must not leave a partial backend reservation. */
    abstract boolean reserve(LlmAccountingAttempt attempt, LlmRoutingSignal.Attempt route);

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

    abstract String journalBinding(String backend);

    abstract void replay(LlmUsageEvent.AttemptCompleted event) throws SQLException;

    /** Only best-effort local delivery may admit an attempt without a tracking slot. */
    boolean permitsUntracked() {
        return false;
    }

    void dropped(boolean countOnly) {
        throw new LlmBillingHealth.Unverified();
    }

    boolean finishUntracked(LlmUsageStore.Key key, LlmUsageStore.Counts counts, Long audioMillis, boolean refundable) {
        return false;
    }
}

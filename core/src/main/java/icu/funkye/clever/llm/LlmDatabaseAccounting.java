package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;

import java.sql.SQLException;

/** Shared transactional token and spend reservations. Replay must never reserve a second time. */
final class LlmDatabaseAccounting extends LlmAccountingStrategy {
    private static final System.Logger LOG = System.getLogger(LlmDatabaseAccounting.class.getName());
    private final JdbcLlmUsageStore durable;
    private final PlatformRuntimeMetrics metrics;
    private final LlmUsageWriteQueue queue;

    LlmDatabaseAccounting(JdbcLlmUsageStore durable, PlatformRuntimeMetrics metrics, LlmUsageWriteQueue queue) {
        super(new LlmLocalQuotaAdmission(true));
        this.durable = durable;
        this.metrics = metrics;
        this.queue = queue;
    }

    @Override
    boolean reserve(LlmAccountingAttempt a, LlmRoutingSignal.Attempt route) {
        try {
            return durable.beginWithLocalRates(
                            a.key,
                            a.credential,
                            a.model,
                            a.streaming,
                            a.started,
                            a.leaseMillis,
                            a.countOnly,
                            route,
                            a.account)
                    .admitted();
        } catch (SQLException unavailable) {
            throw new LlmBillingHealth.Unverified();
        }
    }

    @Override
    boolean settle(
            LlmAccountingAttempt attempt,
            LlmStreamOutcome outcome,
            LlmUsageStore.Counts counts,
            Long audioMillis,
            long duration,
            Long first,
            boolean refundable,
            boolean audio,
            LlmUsageJournal journal) {
        try {
            persist(attempt.key, outcome, counts, audioMillis, duration, first, refundable, audio);
        } catch (SQLException | RuntimeException unavailable) {
            metrics.llmUsageWriteFailed();
            // Only failed writes need an event. Never retry inference to repair accounting.
            var event = attempt.event(outcome, counts, audioMillis, duration, first, refundable, audio);
            boolean scheduled = journal != null
                    ? journal.publish(event)
                    : queue.submitLocal(event.requestId(), () -> replay(event));
            LOG.log(
                    System.Logger.Level.ERROR,
                    scheduled
                            ? "LLM settlement unconfirmed, recovery scheduled"
                            : "LLM settlement and recovery unconfirmed");
            return false;
        }
        if (journal != null) journal.cancel();
        return true;
    }

    @Override
    String journalBinding(String backend) {
        return backend + "\0database";
    }

    @Override
    void replay(LlmUsageEvent.AttemptCompleted event) throws SQLException {
        persist(
                event.key(),
                event.outcome(),
                event.counts(),
                event.audioMillis(),
                event.duration(),
                event.first(),
                event.refundable(),
                event.audio());
    }

    private void persist(
            LlmUsageStore.Key key,
            LlmStreamOutcome outcome,
            LlmUsageStore.Counts counts,
            Long audioMillis,
            long duration,
            Long first,
            boolean refundable,
            boolean audio)
            throws SQLException {
        boolean settled = audio
                ? durable.finishAudio(key, outcome, audioMillis, duration, first, refundable)
                : durable.finish(key, outcome, counts, duration, first, refundable);
        if (!settled && !durable.isSettled(key)) throw new SQLException("Missing LLM admission");
    }
}

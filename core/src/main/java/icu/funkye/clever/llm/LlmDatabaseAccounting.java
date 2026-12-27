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
        this(durable, metrics, queue, LlmEstimatedQuota.CHARGE);
    }

    LlmDatabaseAccounting(
            JdbcLlmUsageStore durable,
            PlatformRuntimeMetrics metrics,
            LlmUsageWriteQueue queue,
            LlmEstimatedQuota estimates) {
        super(new LlmLocalQuotaAdmission(true, estimates));
        this.durable = durable;
        this.metrics = metrics;
        this.queue = queue;
    }

    @Override
    boolean metered(LlmAccountingAttempt attempt) {
        return false;
    }

    @Override
    boolean reserve(LlmAccountingAttempt a, LlmRoutingSignal.Attempt route) {
        try {
            boolean admitted = durable.beginAccounting(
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
            if (admitted && a.quotaTracked) quotas.activate(a.key);
            return admitted;
        } catch (SQLException unavailable) {
            // Never dispatch on an ambiguous commit. The JDBC store may already have a pending row.
            return false;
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
        return finishUntracked(attempt.key, outcome, counts, audioMillis, duration, first, refundable, audio);
    }

    // A lost commit acknowledgement may have left a durable reservation without a local owner.
    @Override
    boolean finishUntracked(
            LlmUsageStore.Key key,
            LlmStreamOutcome outcome,
            LlmUsageStore.Counts counts,
            Long audioMillis,
            long duration,
            Long first,
            boolean refundable,
            boolean audio) {
        try {
            return persist(key, outcome, counts, audioMillis, duration, first, refundable, audio);
        } catch (SQLException unavailable) {
            metrics.llmUsageWriteFailed();
            boolean scheduled = queue.submitLocal(
                    key.requestId(),
                    () -> persist(key, outcome, counts, audioMillis, duration, first, refundable, audio));
            LOG.log(
                    System.Logger.Level.ERROR,
                    scheduled
                            ? "LLM settlement unconfirmed, recovery scheduled"
                            : "LLM settlement and recovery unconfirmed");
            return false;
        }
    }

    private boolean persist(
            LlmUsageStore.Key key,
            LlmStreamOutcome outcome,
            LlmUsageStore.Counts counts,
            Long audioMillis,
            long duration,
            Long first,
            boolean refundable,
            boolean audio)
            throws SQLException {
        return audio
                ? durable.finishAudio(key, outcome, audioMillis, duration, first, refundable)
                : durable.finish(key, outcome, counts, duration, first, refundable, quotas.estimates);
    }
}

package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;

import java.sql.SQLException;

/** Synchronous settlement of a previously committed admission. Recovery must never reserve a second time. */
final class LlmDatabaseAccounting {
    private static final System.Logger LOG = System.getLogger(LlmDatabaseAccounting.class.getName());
    private final JdbcLlmUsageStore durable;
    private final PlatformRuntimeMetrics metrics;

    LlmDatabaseAccounting(JdbcLlmUsageStore durable, PlatformRuntimeMetrics metrics) {
        this.durable = durable;
        this.metrics = metrics;
    }

    boolean complete(LlmUsageEvent.AttemptCompleted event, LlmUsageJournal journal, LlmUsageWriteQueue queue) {
        try {
            recover(event);
            if (journal != null) journal.cancel();
            return true;
        } catch (SQLException | RuntimeException unavailable) {
            // Inference may already have produced output. Retry only the idempotent terminal write.
            metrics.llmUsageWriteFailed();
            LOG.log(System.Logger.Level.ERROR, "LLM settlement unconfirmed; scheduling recovery");
            if (journal != null) journal.publish(event);
            else queue.submitLocal(event.requestId(), () -> recover(event));
            // Do not start a retry or a fallback inference on an unconfirmed settlement.
            return false;
        }
    }

    void recover(LlmUsageEvent.AttemptCompleted event) throws SQLException {
        boolean settled = event.audio()
                ? durable.finishAudio(
                        event.key(),
                        event.outcome(),
                        event.audioMillis(),
                        event.duration(),
                        event.first(),
                        event.refundable())
                : durable.finish(
                        event.key(),
                        event.outcome(),
                        event.counts(),
                        event.duration(),
                        event.first(),
                        event.refundable());
        if (!settled && !durable.isSettled(event.key())) throw new SQLException("Missing LLM admission");
    }
}

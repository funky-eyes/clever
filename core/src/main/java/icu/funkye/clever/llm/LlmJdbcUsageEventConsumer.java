package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;

import java.sql.SQLException;
import java.util.Objects;

/** Adapts typed usage events to the existing idempotent JDBC operations. */
public final class LlmJdbcUsageEventConsumer implements LlmUsageEventConsumer {
    private final JdbcLlmUsageStore durable;

    public LlmJdbcUsageEventConsumer(JdbcLlmUsageStore durable) {
        this.durable = Objects.requireNonNull(durable);
    }

    @Override
    public void accept(LlmUsageEvent event) throws SQLException {
        switch (event) {
            case LlmUsageEvent.AttemptCompleted attempt -> {
                durable.recordDeferred(
                        attempt.key(),
                        attempt.credentialId(),
                        attempt.model(),
                        attempt.streaming(),
                        attempt.startedMillis(),
                        attempt.leaseMillis(),
                        attempt.countOnly(),
                        attempt.route(),
                        attempt.accountId(),
                        attempt.pricing(),
                        attempt.quotaScopes(),
                        attempt.rates());
                if (attempt.audio())
                    durable.finishAudio(
                            attempt.key(),
                            attempt.outcome(),
                            attempt.audioMillis(),
                            attempt.duration(),
                            attempt.first(),
                            attempt.refundable());
                else
                    durable.finish(
                            attempt.key(),
                            attempt.outcome(),
                            attempt.counts(),
                            attempt.duration(),
                            attempt.first(),
                            attempt.refundable());
            }
            case LlmUsageEvent.ExplanationCreated created ->
                durable.saveExplanation(created.requestId(), created.owner(), created.explanation());
            case LlmUsageEvent.ExplanationFinished finished ->
                durable.finishGuardedStreamExplanation(finished.owner(), finished.requestId(), finished.outcome());
            case LlmUsageEvent.LegacyExplanationFinished finished ->
                durable.finishGuardedStreamExplanation(finished.scope(), finished.requestId(), finished.outcome());
        }
    }
}

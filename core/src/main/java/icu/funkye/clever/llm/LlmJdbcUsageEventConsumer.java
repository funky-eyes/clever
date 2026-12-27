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
        accept(event, LlmEstimatedQuota.CHARGE);
    }

    void accept(LlmUsageEvent event, LlmEstimatedQuota estimates) throws SQLException {
        switch (event) {
            case LlmUsageEvent.AttemptCompleted attempt -> durable.recordCompleted(attempt, estimates);
            case LlmUsageEvent.ExplanationCreated created ->
                durable.saveExplanation(created.requestId(), created.owner(), created.explanation());
            case LlmUsageEvent.ExplanationFinished finished ->
                durable.finishGuardedStreamExplanation(finished.owner(), finished.requestId(), finished.outcome());
            case LlmUsageEvent.LegacyExplanationFinished finished ->
                durable.finishGuardedStreamExplanation(finished.scope(), finished.requestId(), finished.outcome());
        }
    }
}

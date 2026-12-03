package icu.funkye.clever.llm;

import java.sql.SQLException;

/** Consumes a usage event; implementations must preserve idempotency on retries. */
@FunctionalInterface
public interface LlmUsageEventConsumer {
    void accept(LlmUsageEvent event) throws SQLException;
}

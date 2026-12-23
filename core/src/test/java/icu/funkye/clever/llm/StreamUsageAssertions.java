package icu.funkye.clever.llm;

import java.sql.SQLException;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

final class StreamUsageAssertions {
    private StreamUsageAssertions() {}

    // The response may reach the client before the reserved attempt finishes settling.
    static LlmUsageStore.Attempt settled(LlmUsageStore usage, String team, String request)
            throws InterruptedException, SQLException {
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        do {
            var attempts = usage.diagnostics(team, request);
            assertThat(attempts).hasSize(1);
            var first = attempts.getFirst();
            if (!"pending".equals(first.outcome())) return first;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Missing terminal usage for request " + request + " after 3 seconds");
    }
}

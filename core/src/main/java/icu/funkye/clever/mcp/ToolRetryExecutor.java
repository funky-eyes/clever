package icu.funkye.clever.mcp;

import icu.funkye.clever.plugins.ToolRetryDirective;
import tools.jackson.databind.JsonNode;

/** Executes actual Tool attempts again when a post-invoke resilience plugin requests a bounded retry. */
public final class ToolRetryExecutor {
    private static final int HARD_MAX_RETRIES = 10;

    private ToolRetryExecutor() {}

    @FunctionalInterface
    public interface Attempt {
        JsonNode invoke() throws Exception;
    }

    @FunctionalInterface
    public interface RetryPolicy {
        ToolRetryDirective decide(JsonNode result, int retriesPerformed) throws Exception;
    }

    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    public static JsonNode execute(Attempt attempt, RetryPolicy policy) throws Exception {
        return execute(attempt, policy, Thread::sleep);
    }

    static JsonNode execute(Attempt attempt, RetryPolicy policy, Sleeper sleeper) throws Exception {
        java.util.Objects.requireNonNull(attempt, "attempt");
        java.util.Objects.requireNonNull(policy, "policy");
        java.util.Objects.requireNonNull(sleeper, "sleeper");
        int retriesPerformed = 0;
        while (true) {
            JsonNode result = attempt.invoke();
            ToolRetryDirective directive =
                    java.util.Objects.requireNonNull(policy.decide(result, retriesPerformed), "retry directive");
            if (!directive.retry() || retriesPerformed >= HARD_MAX_RETRIES) return result;
            if (directive.delayMillis() > 0) {
                try {
                    sleeper.sleep(directive.delayMillis());
                } catch (InterruptedException interrupted) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/mcp/ToolRetryExecutor.java:44", interrupted);
                    Thread.currentThread().interrupt();
                    throw interrupted;
                }
            }
            retriesPerformed++;
        }
    }
}

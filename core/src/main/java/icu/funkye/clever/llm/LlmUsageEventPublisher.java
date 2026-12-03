package icu.funkye.clever.llm;

/**
 * Nonblocking event admission; false means the event was not accepted. Implementations
 * must preserve publication order for the same request ID, including retries. This
 * interface does not itself provide persistence, acknowledgements, or delivery guarantees.
 */
@FunctionalInterface
public interface LlmUsageEventPublisher {
    boolean publish(LlmUsageEvent event);
}

package icu.funkye.clever.plugins;

/** Safe gateway action requested by a tool post-invoke resilience plugin. */
public record ToolRetryDirective(boolean retry, long delayMillis) {
    public ToolRetryDirective {
        if (delayMillis < 0 || delayMillis > 60_000L) {
            throw new IllegalArgumentException("retry delay must be between 0 and 60000 ms");
        }
        if (!retry && delayMillis != 0L) {
            throw new IllegalArgumentException("non-retry directive must have zero delay");
        }
    }

    public static ToolRetryDirective none() {
        return new ToolRetryDirective(false, 0L);
    }

    public static ToolRetryDirective retryAfter(long delayMillis) {
        return new ToolRetryDirective(true, delayMillis);
    }
}

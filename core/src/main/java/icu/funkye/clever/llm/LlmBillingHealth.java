package icu.funkye.clever.llm;

import icu.funkye.clever.config.RuntimeSettings;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** Per-replica delivery watchdog. Only confirmed billing deliveries clear failures. */
final class LlmBillingHealth {
    static final class Unverified extends RuntimeException {
        Unverified() {
            super("LLM billing delivery cannot be verified.");
        }
    }

    private static final long HEALTHY = Long.MIN_VALUE;
    private final long graceMillis;
    private final LongSupplier clock;
    private final AtomicLong unhealthySince = new AtomicLong(HEALTHY);

    LlmBillingHealth(long graceMillis, LongSupplier clock) {
        this.graceMillis = graceMillis;
        this.clock = clock;
    }

    static LlmBillingHealth fromSystem() {
        return configured(RuntimeSettings.getenv());
    }

    static LlmBillingHealth configured(Map<String, String> settings) {
        var mode = settings.getOrDefault("CLEVER_LLM_BUDGET_FAIL_MODE", "sticky");
        int seconds;
        try {
            seconds = Integer.parseInt(settings.getOrDefault("CLEVER_LLM_BUDGET_CLOSED_GRACE_SECONDS", "600"));
        } catch (NumberFormatException malformed) {
            throw new IllegalArgumentException("Invalid budget delivery grace period");
        }
        if (seconds < 1 || seconds > 86400)
            throw new IllegalArgumentException("Budget delivery grace period must be 1 to 86400 seconds");
        long millis =
                switch (mode) {
                    case "closed" -> seconds * 1000L;
                    case "sticky" -> -1L;
                    default -> throw new IllegalArgumentException("Expected sticky or closed budget fail mode");
                };
        return new LlmBillingHealth(millis, () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime()));
    }

    void failed() {
        if (graceMillis >= 0) unhealthySince.compareAndSet(HEALTHY, clock.getAsLong());
    }

    void delivered() {
        if (unhealthySince.get() != HEALTHY) unhealthySince.set(HEALTHY);
    }

    /** Called only after all matching blocking budgets have passed their exhaustion checks. */
    void requireVerified() {
        long start = unhealthySince.get();
        if (graceMillis >= 0 && start != HEALTHY && clock.getAsLong() - start >= graceMillis) throw new Unverified();
    }
}

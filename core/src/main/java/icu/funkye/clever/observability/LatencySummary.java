package icu.funkye.clever.observability;

import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/** A fixed-size, per-instance rolling percentile estimate with no exported histogram buckets. */
final class LatencySummary {
    private final Timer timer;

    LatencySummary() {
        timer = Timer.builder("clever.latency")
                .publishPercentiles(0.95, 0.99, 0.999)
                .publishPercentileHistogram(false)
                .percentilePrecision(2)
                .minimumExpectedValue(Duration.ofNanos(1_000))
                .maximumExpectedValue(Duration.ofHours(1))
                .distributionStatisticExpiry(Duration.ofSeconds(100))
                .distributionStatisticBufferLength(3)
                .register(new SimpleMeterRegistry());
    }

    void observe(double seconds) {
        if (!Double.isFinite(seconds) || seconds < 0) return;
        // Keep the estimator's numeric range bounded, including for indefinitely long streams.
        try {
            timer.record((long) (Math.min(seconds, 3600d) * 1_000_000_000d), TimeUnit.NANOSECONDS);
        } catch (RuntimeException ignored) {
            // Metrics must not change the outcome of a network or business operation.
        }
    }

    double[] percentilesSeconds() {
        var values = timer.takeSnapshot().percentileValues();
        double[] result = new double[values.length];
        for (int i = 0; i < values.length; i++) result[i] = values[i].value(TimeUnit.SECONDS);
        return result;
    }
}

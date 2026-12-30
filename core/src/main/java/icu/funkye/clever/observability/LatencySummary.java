package icu.funkye.clever.observability;

import org.HdrHistogram.Histogram;
import org.HdrHistogram.Recorder;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/** Fixed-cardinality rolling percentile estimate with no request-thread monitor or exported buckets. */
final class LatencySummary {
    private static final long LOWEST_NANOS = 1_000;
    private static final long MAX_NANOS = TimeUnit.HOURS.toNanos(1);
    private static final long SLOT_NANOS = TimeUnit.SECONDS.toNanos(100);
    private static final int SLOT_COUNT = 3;
    private static final int PRECISION = 2;

    private final AtomicReferenceArray<Window> windows = new AtomicReferenceArray<>(SLOT_COUNT);
    private final LongSupplier nanoClock;

    LatencySummary() {
        this(System::nanoTime);
    }

    LatencySummary(LongSupplier nanoClock) {
        this.nanoClock = java.util.Objects.requireNonNull(nanoClock, "nanoClock");
    }

    void observe(double seconds) {
        if (!Double.isFinite(seconds) || seconds < 0) return;
        try {
            long epoch = Math.floorDiv(nanoClock.getAsLong(), SLOT_NANOS);
            int index = (int) Math.floorMod(epoch, SLOT_COUNT);
            Window window = window(windows, index, epoch, windows.get(index));
            if (window == null) return;
            long nanos = (long) (Math.min(seconds, 3600d) * 1_000_000_000d);
            window.recorder.recordValue(Math.max(LOWEST_NANOS, nanos));
        } catch (RuntimeException ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/observability/LatencySummary.java:48", ignored);
            // Metrics must not change the outcome of a network or business operation.
        }
    }

    /**
     * Returns the window for the epoch, installing a new one when the slot holds an older epoch.
     * Returns null when the slot holds a newer epoch.
     *
     * @param expected the window the caller sampled from the slot, which may already be stale
     */
    static Window window(AtomicReferenceArray<Window> windows, int index, long epoch, Window expected) {
        for (; ; ) {
            if (expected != null && expected.epoch == epoch) return expected;
            if (expected != null && expected.epoch > epoch) return null;
            Window next = new Window(epoch);
            // Return the installed window rather than reading the slot back: a later thread may already
            // have replaced it, and recording into that window would attribute the value to its epoch.
            Window witness = windows.compareAndExchange(index, expected, next);
            if (witness == expected) return next;
            expected = witness;
        }
    }

    double[] percentilesSeconds() {
        long epoch = Math.floorDiv(nanoClock.getAsLong(), SLOT_NANOS);
        Histogram aggregate = new Histogram(LOWEST_NANOS, MAX_NANOS, PRECISION);
        for (int i = 0; i < SLOT_COUNT; i++) {
            Window window = windows.get(i);
            if (window != null && window.epoch >= epoch - SLOT_COUNT + 1 && window.epoch <= epoch) {
                window.collectInto(aggregate);
            }
        }
        if (aggregate.getTotalCount() == 0) return new double[] {Double.NaN, Double.NaN, Double.NaN};
        return new double[] {
            percentileSeconds(aggregate, 95), percentileSeconds(aggregate, 99), percentileSeconds(aggregate, 99.9)
        };
    }

    private static double percentileSeconds(Histogram histogram, double quantile) {
        return Math.min(3600d, histogram.getValueAtPercentile(quantile) / 1_000_000_000d);
    }

    static final class Window {
        private final ReentrantLock lock = new ReentrantLock();

        private final long epoch;
        private final Recorder recorder = new Recorder(LOWEST_NANOS, MAX_NANOS, PRECISION);
        private Histogram accumulated;
        private Histogram recyclable;

        Window(long epoch) {
            this.epoch = epoch;
        }

        // Only scrapes take this lock. Recorder.recordValue runs independently.
        private void collectInto(Histogram aggregate) {
            lock.lock();
            try {
                Histogram interval = recorder.getIntervalHistogram(recyclable);
                if (accumulated == null) accumulated = interval.copy();
                else accumulated.add(interval);
                recyclable = interval;
                aggregate.add(accumulated);
            } finally {
                lock.unlock();
            }
        }
    }
}

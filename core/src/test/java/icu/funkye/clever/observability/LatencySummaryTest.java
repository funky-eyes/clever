package icu.funkye.clever.observability;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class LatencySummaryTest {
    @Test
    void ignoresInvalidValuesAndCapsPercentileRange() {
        var summary = new LatencySummary(() -> 0L);
        summary.observe(-1);
        summary.observe(Double.NaN);
        summary.observe(Double.POSITIVE_INFINITY);
        assertThat(summary.percentilesSeconds()[0]).isNaN();
        summary.observe(7200);
        for (double value : summary.percentilesSeconds()) assertThat(value).isBetween(3590.0, 3600.0);
    }

    @Test
    void rotationKeepsOnlyTheThreeMostRecentWindows() {
        var now = new AtomicLong();
        var summary = new LatencySummary(now::get);
        assertThat(summary.percentilesSeconds()[0]).isNaN();
        for (int i = 0; i < 100; i++) summary.observe(1.0);
        now.set(TimeUnit.SECONDS.toNanos(100));
        summary.observe(0.01);
        now.set(TimeUnit.SECONDS.toNanos(299));
        assertThat(summary.percentilesSeconds()[0]).isBetween(0.99, 1.01);
        now.set(TimeUnit.SECONDS.toNanos(300));
        assertThat(summary.percentilesSeconds()[0]).isBetween(0.009, 0.011);
        now.set(TimeUnit.SECONDS.toNanos(400));
        assertThat(summary.percentilesSeconds()[0]).isNaN();
    }

    @Test
    void concurrentScrapesDoNotDrainOrBlockRequestRecording() throws Exception {
        var summary = new LatencySummary(() -> 0L);
        var start = new CountDownLatch(1);
        var tasks = new ArrayList<java.util.concurrent.Future<?>>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 8; i++) {
                tasks.add(executor.submit(() -> {
                    start.await();
                    for (int j = 0; j < 5_000; j++) summary.observe(j % 100 < 2 ? 1.0 : 0.01);
                    return null;
                }));
            }
            tasks.add(executor.submit(() -> {
                start.await();
                for (int i = 0; i < 100; i++) summary.percentilesSeconds();
                return null;
            }));
            start.countDown();
            for (var task : tasks) task.get(20, TimeUnit.SECONDS);
        }
        for (int scrape = 0; scrape < 2; scrape++) {
            double[] quantiles = summary.percentilesSeconds();
            assertThat(quantiles[0]).isBetween(0.009, 0.011);
            assertThat(quantiles[1]).isBetween(0.99, 1.01);
            assertThat(quantiles[2]).isBetween(0.99, 1.01);
        }
    }

    @Test
    void anOldDelayedWriterCannotReplaceTheCurrentWindow() throws Exception {
        var started = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var summary = new LatencySummary(() -> {
            if (Thread.currentThread().getName().equals("delayed-observer")) {
                started.countDown();
                try {
                    if (!resume.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("test timed out");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                return 0L;
            }
            return TimeUnit.SECONDS.toNanos(300);
        });
        Thread delayed = Thread.ofVirtual().name("delayed-observer").start(() -> summary.observe(1.0));
        try {
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            summary.observe(0.01);
        } finally {
            resume.countDown();
            delayed.join();
        }
        assertThat(summary.percentilesSeconds()[0]).isBetween(0.009, 0.011);
    }
}

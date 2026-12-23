package icu.funkye.clever.upstream;

import org.junit.jupiter.api.Test;

import java.lang.ref.Reference;
import java.util.ArrayList;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class OAuthCacheMaintenanceTest {
    @Test
    void oneFailureDoesNotSkipOtherCachesOrPreventTheNextSweep() {
        var owner = Thread.currentThread();
        var checks = new ArrayList<String>();
        // Only observe our explicit sweeps. The shared daemon can also visit these registrations.
        OAuthCacheMaintenance.Cache flaky = () -> {
            if (Thread.currentThread() != owner) return;
            checks.add("first");
            if (checks.size() == 1) throw new IllegalStateException("simulated cleanup failure");
        };
        OAuthCacheMaintenance.Cache healthy = () -> {
            if (Thread.currentThread() == owner) checks.add("second");
        };
        OAuthCacheMaintenance.register(flaky);
        OAuthCacheMaintenance.register(healthy);
        try {
            var sweep = cleanupTask();
            sweep.run();
            assertThat(checks).containsExactly("first", "second");
            sweep.run();
            assertThat(checks).containsExactly("first", "second", "first", "second");
        } finally {
            // The maintenance registry holds only weak references.
            Reference.reachabilityFence(flaky);
            Reference.reachabilityFence(healthy);
        }
    }

    static Runnable cleanupTask() {
        // Capture the actual scheduled callback and cancel its timer before running it on the test thread.
        try (var scheduler = new ScheduledThreadPoolExecutor(1) {
            private Runnable task;

            @Override
            public ScheduledFuture<?> scheduleWithFixedDelay(
                    Runnable command, long initialDelay, long delay, TimeUnit unit) {
                task = command;
                return super.scheduleWithFixedDelay(command, initialDelay, delay, unit);
            }
        }) {
            OAuthCacheMaintenance.scheduleCleanup(scheduler, 1, TimeUnit.DAYS);
            return scheduler.task;
        }
    }
}

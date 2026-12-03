package icu.funkye.clever.upstream;

import org.slf4j.LoggerFactory;

import java.lang.ref.WeakReference;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Shared best-effort expiry sweeper; registration does not keep a cache alive. */
final class OAuthCacheMaintenance {
    interface Cache {
        void evictExpired();
    }

    interface Periodic {
        void maintain();
    }

    private static final ConcurrentLinkedQueue<WeakReference<Cache>> CACHES = new ConcurrentLinkedQueue<>();
    private static final ConcurrentLinkedQueue<WeakReference<Periodic>> PERIODIC = new ConcurrentLinkedQueue<>();

    static {
        var cleaner = Executors.newSingleThreadScheduledExecutor(task -> Thread.ofPlatform()
                .daemon(true)
                .name("clever-oauth-cache-cleanup")
                .unstarted(task));
        scheduleCleanup(cleaner, 60, TimeUnit.SECONDS);
        cleaner.scheduleWithFixedDelay(OAuthCacheMaintenance::maintainPeriodic, 1, 1, TimeUnit.SECONDS);
    }

    private OAuthCacheMaintenance() {}

    static void register(Cache cache) {
        CACHES.add(new WeakReference<>(cache));
    }

    static void registerPeriodic(Periodic cache) {
        PERIODIC.add(new WeakReference<>(cache));
    }

    static void unregisterPeriodic(Periodic cache) {
        PERIODIC.removeIf(reference -> {
            Periodic value = reference.get();
            return value == null || value == cache;
        });
    }

    private static void maintainPeriodic() {
        PERIODIC.removeIf(reference -> {
            Periodic cache = reference.get();
            if (cache == null) return true;
            try {
                cache.maintain();
            } catch (RuntimeException ignored) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error("OAuth periodic maintenance", ignored);
            }
            return false;
        });
    }

    static void scheduleCleanup(ScheduledExecutorService cleaner, long interval, TimeUnit unit) {
        cleaner.scheduleWithFixedDelay(OAuthCacheMaintenance::cleanCaches, interval, interval, unit);
    }

    private static void cleanCaches() {
        CACHES.removeIf(reference -> {
            Cache cache = reference.get();
            if (cache == null) return true;
            try {
                cache.evictExpired();
            } catch (RuntimeException ignored) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/upstream/OAuthCacheMaintenance.java:43", ignored);
                LoggerFactory.getLogger(OAuthCacheMaintenance.class)
                        .warn("OAuth cache cleanup failed; the next scheduled run will retry");
            }
            return false;
        });
    }
}

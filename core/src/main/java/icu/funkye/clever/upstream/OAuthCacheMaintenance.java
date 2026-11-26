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

    private static final ConcurrentLinkedQueue<WeakReference<Cache>> CACHES = new ConcurrentLinkedQueue<>();

    static {
        var cleaner = Executors.newSingleThreadScheduledExecutor(task -> Thread.ofPlatform()
                .daemon(true)
                .name("clever-oauth-cache-cleanup")
                .unstarted(task));
        scheduleCleanup(cleaner, 60, TimeUnit.SECONDS);
    }

    private OAuthCacheMaintenance() {}

    static void register(Cache cache) {
        CACHES.add(new WeakReference<>(cache));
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

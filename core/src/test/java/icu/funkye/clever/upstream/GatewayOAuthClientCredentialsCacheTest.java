package icu.funkye.clever.upstream;

import org.junit.jupiter.api.Test;

import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class GatewayOAuthClientCredentialsCacheTest {
    @Test
    void expirySkewAndInvalidationFenceLateFetchesWithoutErasingReplacement() {
        var cache = new GatewayOAuthClientCredentialsCache();
        long now = System.nanoTime();
        var initial = cache.reserve("key", now);
        cache.publish(initial, "first", now, 120);
        assertThat(cache.reserve("key", now).cached(now)).isEqualTo("first");
        assertThat(cache.reserve("key", now).toString()).doesNotContain("first");
        long almostExpired = now + TimeUnit.SECONDS.toNanos(60);
        var oldFetch = cache.reserve("key", almostExpired);
        assertThat(oldFetch.cached(almostExpired)).isNull();
        cache.invalidate("key", "first");
        cache.publish(oldFetch, "late", almostExpired, 3600);
        assertThat(cache.reserve("key", almostExpired).cached(almostExpired)).isNull();
        var replacement = cache.reserve("key", almostExpired);
        cache.publish(replacement, "new", almostExpired, 3600);
        cache.invalidate("key", "first");
        assertThat(cache.reserve("key", almostExpired).cached(almostExpired)).isEqualTo("new");
        cache.invalidate("key", "new");
        assertThat(cache.reserve("key", almostExpired).cached(almostExpired)).isNull();
    }

    @Test
    void shortLivedTokensAreReturnedOnceButNotCached() {
        var cache = new GatewayOAuthClientCredentialsCache();
        long now = System.nanoTime();
        var reservation = cache.reserve("key", now);
        cache.publish(reservation, "short", now, 60);
        assertThat(cache.reserve("key", now).cached(now)).isNull();
    }

    @Test
    void largeValidTokensAreCached() {
        var cache = new GatewayOAuthClientCredentialsCache();
        long now = System.nanoTime();
        var reservation = cache.reserve("key", now);
        String token = "t".repeat(4097);
        cache.publish(reservation, token, now, 3600);
        assertThat(cache.reserve("key", now).cached(now)).isEqualTo(token);
    }

    @Test
    void retainsMoreThanTenThousandLiveConfigurationsAndCleansExpiredEntries() {
        var cache = new GatewayOAuthClientCredentialsCache();
        long now = System.nanoTime();
        for (int i = 0; i < 10_001; i++) {
            var reservation = cache.reserve("key-" + i, now);
            cache.publish(reservation, "token", now, i == 10_000 ? 3600 : 120);
        }
        assertThat(cache.size()).isEqualTo(10_001);
        cache.cleanExpired(now + TimeUnit.SECONDS.toNanos(61));
        assertThat(cache.size()).isEqualTo(1);
        assertThat(cache.reserve("key-10000", now).cached(now)).isEqualTo("token");
    }

    @Test
    void cleanupFencesAnInFlightFetchAndPreservesANewEntry() {
        var cache = new GatewayOAuthClientCredentialsCache();
        long now = System.nanoTime();
        var old = cache.reserve("key", now);
        cache.publish(old, "old", now, 120);
        long expired = now + TimeUnit.SECONDS.toNanos(61);
        var staleFetch = cache.reserve("key", expired);
        cache.cleanExpired(expired);
        var replacement = cache.reserve("key", expired);
        cache.publish(replacement, "new", expired, 3600);
        cache.publish(staleFetch, "late", expired, 3600);
        assertThat(cache.reserve("key", expired).cached(expired)).isEqualTo("new");
    }

    @Test
    void backgroundCleanupRemovesExpiredEntriesWithoutFurtherRequests() throws Exception {
        var cache = new GatewayOAuthClientCredentialsCache();
        long expired = System.nanoTime() - TimeUnit.SECONDS.toNanos(2);
        var reservation = cache.reserve("key", expired);
        cache.publish(reservation, "token", expired, 61);
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            OAuthCacheMaintenance.scheduleCleanup(scheduler, 10, TimeUnit.MILLISECONDS);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (cache.size() != 0 && System.nanoTime() - deadline < 0) Thread.sleep(10);
            assertThat(cache.size()).isZero();
        } finally {
            scheduler.shutdownNow();
        }
    }
}

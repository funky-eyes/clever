package icu.funkye.clever.upstream;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewayOAuthTokenExchangeCacheTest {

    @Test
    void interruptedOwnerDoesNotPoisonNegativeCache() throws Exception {
        GatewayOAuthTokenExchangeCache cache = new GatewayOAuthTokenExchangeCache(Duration.ofSeconds(30), 16);
        GatewayOAuthTokenExchangeCache.Key key = GatewayOAuthTokenExchangeCache.key(
                "gateway-1", "user-1", "https://downstream.example/mcp", "subject-token", "config-v1");
        AtomicInteger attempts = new AtomicInteger();

        try {
            assertThatThrownBy(() -> cache.getOrExchange(key, () -> {
                        attempts.incrementAndGet();
                        throw new InterruptedException("request cancelled");
                    }))
                    .isInstanceOf(InterruptedException.class)
                    .hasMessageContaining("request cancelled");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(cache.negativeSize()).isZero();
        } finally {
            Thread.interrupted();
        }

        long expiresAt = Instant.now().plusSeconds(300).getEpochSecond();
        GatewayOAuthTokenExchangeCache.Value recovered = cache.getOrExchange(key, () -> {
            attempts.incrementAndGet();
            return new GatewayOAuthTokenExchangeCache.Value("recovered-token", expiresAt);
        });
        assertThat(recovered.accessToken()).isEqualTo("recovered-token");
        assertThat(attempts.get()).isEqualTo(2);
        assertThat(cache.positiveSize()).isEqualTo(1);
        assertThat(cache.negativeSize()).isZero();
    }
}

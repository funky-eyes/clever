package icu.funkye.clever.upstream;

import icu.funkye.clever.oauth.GatewayOAuthStore;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class GatewayOAuthExchangeCleanupServiceTest {
    @Test
    void retriesFailedMaintenanceOnBackgroundThreadAndStopsOnClose() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        AtomicLong observedTime = new AtomicLong();
        AtomicReference<String> observedThread = new AtomicReference<>();
        CountDownLatch completed = new CountDownLatch(1);
        GatewayOAuthStore store = (GatewayOAuthStore) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {GatewayOAuthStore.class}, (proxy, method, args) -> {
                    return switch (method.getName()) {
                        case "available", "supportsTokenExchangeCache" -> true;
                        case "deleteExpiredExchangeTokens" -> {
                            observedTime.set((Long) args[0]);
                            observedThread.set(Thread.currentThread().getName());
                            if (attempts.incrementAndGet() == 1) throw new IllegalStateException("sensitive");
                            completed.countDown();
                            yield 0;
                        }
                        default -> throw new AssertionError("unexpected store method: " + method.getName());
                    };
                });
        GatewayOAuthExchangeCleanupService service =
                new GatewayOAuthExchangeCleanupService(store, () -> 1234, Duration.ofMillis(20));
        try {
            service.start();
            service.start();
            assertThat(completed.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            service.close();
        }
        assertThat(attempts.get()).isGreaterThanOrEqualTo(2);
        assertThat(observedTime.get()).isEqualTo(1234);
        assertThat(observedThread.get()).isEqualTo("clever-oauth-exchange-cleanup");
        int atClose = attempts.get();
        Thread.sleep(80);
        assertThat(attempts.get()).isEqualTo(atClose);
    }
}

package icu.funkye.clever.mcp;

import icu.funkye.clever.plugins.ToolRetryDirective;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.server.NettyHttp1TestServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class RetryThreadNettyE2ETest {
    @Test
    void retryWaitRunsOnVirtualThreadWithoutBlockingOtherRequests() throws Exception {
        var json = JsonMapper.builderWithJackson2Defaults().build();
        var attempts = new AtomicInteger();
        var policyEntered = new CountDownLatch(1);
        var allVirtual = new AtomicBoolean(true);
        var router = new Router();
        router.get("/retry", request -> {
            var result = ToolRetryExecutor.execute(
                    () -> {
                        allVirtual.compareAndSet(true, Thread.currentThread().isVirtual());
                        return json.createObjectNode().put("attempt", attempts.incrementAndGet());
                    },
                    (result1, retries) -> {
                        allVirtual.compareAndSet(true, Thread.currentThread().isVirtual());
                        if (retries == 0) {
                            policyEntered.countDown();
                            return ToolRetryDirective.retryAfter(1000);
                        }
                        return ToolRetryDirective.none();
                    });
            return GatewayResponse.json(200, result.toString());
        });
        router.get("/health", request -> GatewayResponse.text(200, "ok"));
        try (var server = new NettyHttp1TestServer(router)) {
            var retry = CompletableFuture.supplyAsync(() -> {
                try {
                    return server.get("/retry", null);
                } catch (Exception failure) {
                    throw new RuntimeException(failure);
                }
            });
            assertThat(policyEntered.await(3, TimeUnit.SECONDS)).isTrue();
            var health = CompletableFuture.supplyAsync(() -> {
                try {
                    return server.get("/health", null);
                } catch (Exception failure) {
                    throw new RuntimeException(failure);
                }
            });
            assertThat(health.get(500, TimeUnit.MILLISECONDS).statusCode()).isEqualTo(200);
            assertThat(retry.get(3, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
            assertThat(attempts).hasValue(2);
            assertThat(allVirtual).isTrue();
        }
    }
}

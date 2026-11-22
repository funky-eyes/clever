package icu.funkye.clever.server;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.HttpSecurityGuard;
import icu.funkye.clever.routing.Router;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class SharedRequestDispatchTest {
    @Test
    void protocolsShareUnlimitedVirtualThreadDispatch() throws Exception {
        int count = 144;
        var entered = new CountDownLatch(count);
        var release = new CountDownLatch(1);
        var allVirtual = new AtomicBoolean(true);
        var router = new Router();
        router.get("/hold", request -> {
            if (!Thread.currentThread().isVirtual()) allVirtual.set(false);
            entered.countDown();
            if (!release.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("request not released");
            return GatewayResponse.text(200, "ok");
        });
        var guard = new HttpSecurityGuard(CleverConfig.fromSystem());
        var metrics = PlatformRuntimeMetrics.disabled();
        var calls = new ArrayList<java.util.concurrent.CompletableFuture<GatewayResponse>>();
        try (var executor = new BusinessExecutor()) {
            try {
                var protocols = List.of(
                        PlatformRuntimeMetrics.Protocol.HTTP1,
                        PlatformRuntimeMetrics.Protocol.HTTP2,
                        PlatformRuntimeMetrics.Protocol.HTTP3);
                for (int i = 0; i < count; i++) {
                    var protocol = protocols.get(i % protocols.size());
                    calls.add(HttpRequestDispatch.submit(
                            executor,
                            metrics,
                            protocol,
                            router,
                            guard,
                            () -> {
                                if (!Thread.currentThread().isVirtual()) allVirtual.set(false);
                                return new GatewayRequest(
                                        "GET", "/hold", "", Map.of("host", List.of("localhost")), new byte[0], null);
                            },
                            "http"));
                }
                assertThat(entered.await(15, TimeUnit.SECONDS)).isTrue();
                assertThat(allVirtual).isTrue();
                release.countDown();
                for (var call : calls)
                    assertThat(call.get(10, TimeUnit.SECONDS).status()).isEqualTo(200);
            } finally {
                release.countDown();
            }
        }
    }
}

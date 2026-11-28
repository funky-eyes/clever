package icu.funkye.clever.server;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.ForwardedForContext;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.HttpSecurityGuard;
import icu.funkye.clever.routing.Router;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class SharedRequestDispatchTest {
    @Test
    void forwardedChainIsBoundOnTheBusinessWorkerForDownstreamRequestPreparation() throws Exception {
        var observed = new AtomicReference<String>();
        var router = new Router();
        router.get("/xff", request -> {
            HttpRequest outbound = HttpRequest.newBuilder()
                    .uri(URI.create("http://example.test/mcp"))
                    .header("X-Forwarded-For", "192.0.2.99")
                    .GET()
                    .build();
            observed.set(ForwardedForContext.prepare(outbound)
                    .headers()
                    .firstValue("X-Forwarded-For")
                    .orElse(null));
            return GatewayResponse.text(200, "ok");
        });
        try (var executor = new BusinessExecutor()) {
            var response = HttpRequestDispatch.submit(
                            executor,
                            PlatformRuntimeMetrics.disabled(),
                            PlatformRuntimeMetrics.Protocol.HTTP1,
                            router,
                            new HttpSecurityGuard(CleverConfig.fromSystem()),
                            () -> new GatewayRequest(
                                    "GET", "/xff", "", Map.of("host", List.of("localhost")), new byte[0], null),
                            "http",
                            ignored -> {},
                            "198.51.100.8, 10.1.0.4, 10.1.0.9")
                    .get(5, TimeUnit.SECONDS);

            assertThat(response.status()).isEqualTo(200);
            assertThat(observed.get()).isEqualTo("198.51.100.8, 10.1.0.4, 10.1.0.9");
        }
    }

    @Test
    void routeAndHandlerFallbacksUseProblemJson() throws Exception {
        var router = new Router();
        router.get("/null", request -> null);
        try (var executor = new BusinessExecutor()) {
            var missing = HttpRequestDispatch.submit(
                            executor,
                            PlatformRuntimeMetrics.disabled(),
                            PlatformRuntimeMetrics.Protocol.HTTP1,
                            router,
                            new HttpSecurityGuard(CleverConfig.fromSystem()),
                            () -> new GatewayRequest(
                                    "GET", "/missing", null, Map.of("host", List.of("localhost")), new byte[0], null),
                            "http")
                    .get(5, TimeUnit.SECONDS);
            var nullResponse = HttpRequestDispatch.submit(
                            executor,
                            PlatformRuntimeMetrics.disabled(),
                            PlatformRuntimeMetrics.Protocol.HTTP1,
                            router,
                            new HttpSecurityGuard(CleverConfig.fromSystem()),
                            () -> new GatewayRequest(
                                    "GET", "/null", null, Map.of("host", List.of("localhost")), new byte[0], null),
                            "http")
                    .get(5, TimeUnit.SECONDS);

            assertProblem(missing, 404, "route_not_found");
            assertProblem(nullResponse, 500, "internal_server_error");
        }
    }

    @Test
    void dispatchPublishesTheSameRequestsUpstreamWaitBeforeCompleting() throws Exception {
        var metrics = new PlatformRuntimeMetrics();
        var observed = new java.util.concurrent.atomic.AtomicLong(-1);
        var router = new Router();
        router.get("/timed", request -> {
            long started = metrics.startTimer();
            Thread.sleep(25);
            metrics.observeUpstreamRoundTrip(PlatformRuntimeMetrics.UpstreamKind.MCP, started);
            return GatewayResponse.text(200, "ok");
        });
        try (var executor = new BusinessExecutor()) {
            var response = HttpRequestDispatch.submit(
                            executor,
                            metrics,
                            PlatformRuntimeMetrics.Protocol.HTTP1,
                            router,
                            new HttpSecurityGuard(CleverConfig.fromSystem()),
                            () -> new GatewayRequest(
                                    "GET", "/timed", null, Map.of("host", List.of("localhost")), new byte[0], null),
                            "http",
                            observed::set)
                    .get(5, TimeUnit.SECONDS);
            assertThat(response.status()).isEqualTo(200);
            assertThat(observed.get()).isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(25));
        }
    }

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

    private static void assertProblem(GatewayResponse response, int status, String code) {
        assertThat(response.status()).isEqualTo(status);
        assertThat(response.headers()).containsEntry("content-type", "application/problem+json; charset=utf-8");
        assertThat(new String(response.body(), StandardCharsets.UTF_8))
                .contains("\"type\":\"about:blank\"")
                .contains("\"status\":" + status)
                .contains("\"code\":\"" + code + "\"");
    }
}

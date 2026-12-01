package icu.funkye.clever.server;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.HttpPostRequestContext;
import icu.funkye.clever.plugins.HttpPreRequestContext;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginExecutionSettings;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.plugins.PluginRegistry;
import icu.funkye.clever.routing.ForwardedForContext;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.HttpSecurityGuard;
import icu.funkye.clever.routing.Router;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class SharedRequestDispatchTest {
    @Test
    void internalTrafficSkipsConfiguredHttpHooksButStillChecksWireSecurity() throws Exception {
        var calls = new AtomicInteger();
        var plugin = new CleverPlugin() {
            @Override
            public String name() {
                return "http-observer";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.HTTP_PRE_REQUEST, PluginHook.HTTP_POST_REQUEST);
            }

            @Override
            public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
                calls.incrementAndGet();
                return PluginDecision.allow(context.headers());
            }

            @Override
            public PluginDecision onHttpPostRequest(HttpPostRequestContext context) {
                calls.incrementAndGet();
                return PluginDecision.allow(context.responseHeaders());
            }
        };
        var metrics = PlatformRuntimeMetrics.disabled();
        try (var pipeline = new PluginPipeline(
                        new PluginRegistry(true, List.of(plugin)),
                        new PluginExecutionSettings(Duration.ofSeconds(1), Duration.ofSeconds(2), 2));
                var executor = new BusinessExecutor()) {
            var router = new Router(metrics, TelemetryTracer.disabled(), pipeline, request -> "internal"
                    .equals(request.header("authorization")));
            router.post("/mcp", request -> GatewayResponse.empty(204));
            router.get("/health", request -> GatewayResponse.text(200, "UP"));
            router.get("/healthz", request -> GatewayResponse.empty(204));
            var guard = new HttpSecurityGuard(CleverConfig.fromSystem());
            var accepted = new GatewayRequest(
                    "POST",
                    "/mcp",
                    null,
                    Map.of("host", List.of("localhost"), "authorization", List.of("internal")),
                    new byte[0],
                    null);
            var badHost = accepted.withHeaders(
                    Map.of("host", List.of("localhost", "localhost"), "authorization", List.of("internal")));
            var ordinary = accepted.withHeaders(Map.of("host", List.of("localhost")));
            assertThat(HttpRequestDispatch.submit(
                                    executor,
                                    metrics,
                                    PlatformRuntimeMetrics.Protocol.HTTP1,
                                    router,
                                    guard,
                                    () -> accepted,
                                    "http")
                            .get(5, TimeUnit.SECONDS)
                            .status())
                    .isEqualTo(204);
            assertThat(HttpRequestDispatch.submit(
                                    executor,
                                    metrics,
                                    PlatformRuntimeMetrics.Protocol.HTTP1,
                                    router,
                                    guard,
                                    () -> badHost,
                                    "http")
                            .get(5, TimeUnit.SECONDS)
                            .status())
                    .isEqualTo(400);
            for (String path : List.of("/health", "/health/")) {
                var health =
                        new GatewayRequest("GET", path, null, Map.of("host", List.of("localhost")), new byte[0], null);
                var badHealthHost = health.withHeaders(Map.of("host", List.of("localhost", "localhost")));
                assertThat(HttpRequestDispatch.submit(
                                        executor,
                                        metrics,
                                        PlatformRuntimeMetrics.Protocol.HTTP1,
                                        router,
                                        guard,
                                        () -> health,
                                        "http")
                                .get(5, TimeUnit.SECONDS)
                                .status())
                        .isEqualTo(200);
                assertThat(HttpRequestDispatch.submit(
                                        executor,
                                        metrics,
                                        PlatformRuntimeMetrics.Protocol.HTTP1,
                                        router,
                                        guard,
                                        () -> badHealthHost,
                                        "http")
                                .get(5, TimeUnit.SECONDS)
                                .status())
                        .isEqualTo(400);
            }
            assertThat(calls).hasValue(0);
            assertThat(HttpRequestDispatch.submit(
                                    executor,
                                    metrics,
                                    PlatformRuntimeMetrics.Protocol.HTTP1,
                                    router,
                                    guard,
                                    () -> ordinary,
                                    "http")
                            .get(5, TimeUnit.SECONDS)
                            .status())
                    .isEqualTo(204);
            assertThat(calls).hasValue(2);
            var healthLookalike = new GatewayRequest(
                    "GET", "/healthz", null, Map.of("host", List.of("localhost")), new byte[0], null);
            assertThat(HttpRequestDispatch.submit(
                                    executor,
                                    metrics,
                                    PlatformRuntimeMetrics.Protocol.HTTP1,
                                    router,
                                    guard,
                                    () -> healthLookalike,
                                    "http")
                            .get(5, TimeUnit.SECONDS)
                            .status())
                    .isEqualTo(204);
            assertThat(calls).hasValue(4);
        }
    }

    @Test
    void forwardedChainIsBoundOnTheBusinessWorkerForDownstreamRequestPreparation() throws Exception {
        var observed = new AtomicReference<String>();
        var router = new Router();
        router.get("/xff", request -> {
            observed.set(ForwardedForContext.current());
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
    void onlyAnUnstartedRequestIsReportedAsServerShutdown() throws Exception {
        var handlerCalls = new AtomicInteger();
        var router = new Router();
        router.get("/test", request -> {
            handlerCalls.incrementAndGet();
            throw new RejectedExecutionException("downstream worker rejected the task");
        });
        var metrics = PlatformRuntimeMetrics.disabled();
        var guard = new HttpSecurityGuard(CleverConfig.fromSystem());
        var request = new GatewayRequest("GET", "/test", null, Map.of("host", List.of("localhost")), new byte[0], null);
        var executor = new BusinessExecutor();
        try (executor) {
            var failed = HttpRequestDispatch.submit(
                            executor,
                            metrics,
                            PlatformRuntimeMetrics.Protocol.HTTP2,
                            router,
                            guard,
                            () -> request,
                            "http")
                    .handle((response, error) -> HttpRequestDispatch.failureResponse(error))
                    .get(5, TimeUnit.SECONDS);
            assertProblem(failed, 500, "internal_server_error");
        }
        var declined = HttpRequestDispatch.submit(
                        executor, metrics, PlatformRuntimeMetrics.Protocol.HTTP2, router, guard, () -> request, "http")
                .handle((response, error) -> HttpRequestDispatch.failureResponse(error))
                .get(5, TimeUnit.SECONDS);
        assertProblem(declined, 503, "server_shutting_down");
        assertThat(declined.headers()).containsEntry("cache-control", "no-store");
        assertThat(handlerCalls).hasValue(1);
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

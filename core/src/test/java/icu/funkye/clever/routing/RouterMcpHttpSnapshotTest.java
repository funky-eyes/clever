package icu.funkye.clever.routing;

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
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class RouterMcpHttpSnapshotTest {
    @Test
    void observesSelectorRejectionOnlyWhenItBecomesTheResponse() throws Exception {
        var router = new Router();
        var observed = new AtomicInteger();
        router.mcpSnapshotCredentialRejected(observed::incrementAndGet);
        router.configureMcpHttpSnapshot((request, wireRejected) -> {
            throw new Router.McpHttpAuthenticationRejected();
        });
        var request = new GatewayRequest("POST", "/mcp", null, Map.of(), new byte[0], null);
        var wireRejection = GatewayResponse.empty(400);
        java.util.concurrent.Callable<GatewayResponse> forbiddenDispatch = () -> {
            throw new AssertionError("unexpected dispatch");
        };
        assertThat(router.withMcpHttpSnapshot(request, wireRejection, forbiddenDispatch))
                .isSameAs(wireRejection);
        assertThat(observed).hasValue(0);
        assertThat(router.withMcpHttpSnapshot(request, null, forbiddenDispatch).status())
                .isEqualTo(401);
        assertThat(observed).hasValue(1);
    }

    @Test
    void rootMcpRecognitionUsesTheSameSingleTrailingSlashAsRouting() {
        for (String path : List.of("/mcp", "/mcp/"))
            assertThat(Router.isRootMcpHttpEndpoint(
                            new GatewayRequest("POST", path, null, Map.of(), new byte[0], null)))
                    .as(path)
                    .isTrue();
        for (String path : List.of("/mcp//", "/servers/s/mcp", "/mcp/other"))
            assertThat(Router.isRootMcpHttpEndpoint(
                            new GatewayRequest("POST", path, null, Map.of(), new byte[0], null)))
                    .as(path)
                    .isFalse();
    }

    @Test
    void virtualMcpRecognitionMatchesParameterizedRouteForLegacyIds() {
        for (String path : List.of("/servers/id/mcp", "/servers//mcp", "/servers/ /mcp"))
            assertThat(Router.isMcpHttpEndpoint(new GatewayRequest("POST", path, null, Map.of(), new byte[0], null)))
                    .as(path)
                    .isTrue();
        for (String path : List.of("/servers/mcp", "/servers/id/extra/mcp", "/servers/id/mcp//"))
            assertThat(Router.isMcpHttpEndpoint(new GatewayRequest("POST", path, null, Map.of(), new byte[0], null)))
                    .as(path)
                    .isFalse();
    }

    @Test
    void unmatchedMcpAliasesUseFallbackAndNeverDispatchMcpAcrossPolicyChanges() throws Exception {
        var generation = new AtomicReference<Object>(new Object());
        var changeGeneration = new AtomicBoolean();
        var unavailable = new AtomicBoolean();
        var mcpCalls = new AtomicInteger();
        var fallbackCalls = new AtomicInteger();
        var router = new Router();
        router.configureLlmHttpSnapshot((request, rejected) -> {
            if (unavailable.get()) throw new SnapshotUnavailableException();
            return new Router.McpHttpSelection(
                    new Router.McpHttpSnapshot(generation.get(), generation::get), Router.McpMessageKind.LLM);
        });
        router.post("/mcp", request -> {
            mcpCalls.incrementAndGet();
            return GatewayResponse.json(200, "{}");
        });
        router.fallback(request -> {
            fallbackCalls.incrementAndGet();
            if (changeGeneration.get()) generation.set(new Object());
            return null;
        });
        try (var netty = new NettyHttp1TestServer(router)) {
            for (String path : List.of("/mcp//", "/mcp%2F%2F")) {
                changeGeneration.set(false);
                var missing = netty.post(path, null, "{}", Map.of());
                assertThat(missing.statusCode()).as(path).isEqualTo(404);
                assertThat(mcpCalls).hasValue(0);
                int beforeUnavailable = fallbackCalls.get();
                unavailable.set(true);
                var rejected = netty.post(path, null, "{}", Map.of());
                assertThat(rejected.statusCode()).as(path).isEqualTo(503);
                assertThat(rejected.body()).isEqualTo("{\"detail\":\"Data-plane snapshot unavailable\"}");
                assertThat(fallbackCalls).hasValue(beforeUnavailable);
                assertThat(mcpCalls).hasValue(0);
                unavailable.set(false);
                changeGeneration.set(true);
                var changed = netty.post(path, null, "{}", Map.of());
                assertThat(changed.statusCode()).as(path).isEqualTo(409);
                assertThat(changed.body())
                        .isEqualTo(
                                "{\"error\":{\"code\":\"policy_changed\",\"outcome\":\"unknown\",\"retryable\":false}}");
                assertThat(changed.headers().allValues("x-should-retry")).containsExactly("false");
                assertThat(mcpCalls).hasValue(0);
            }
            assertThat(fallbackCalls).hasValue(4);
            assertThat(netty.post("/mcp", null, "{}", Map.of()).statusCode()).isEqualTo(200);
            assertThat(mcpCalls).hasValue(1);
        }
    }

    @Test
    void existingThreeArgumentSelectionKeepsTheSuppliedStartedFlag() {
        var started = new AtomicBoolean();
        var selection = new Router.McpHttpSelection(null, Router.McpMessageKind.LLM, started);
        assertThat(selection.actionStarted()).isSameAs(started);
        started.set(true);
        assertThat(selection.actionStarted()).isTrue();
        assertThat(selection.mcpRequestId().get()).isNull();
    }

    @Test
    void rejectedSnapshotAuthenticationDoesNotDispatchOrOverrideAnEarlierHttpRejection() throws Exception {
        var hooks = new AtomicInteger();
        var dispatches = new AtomicInteger();
        var plugin = new CleverPlugin() {
            public String name() {
                return "snapshot-auth-rejection";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.HTTP_PRE_REQUEST);
            }

            public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
                hooks.incrementAndGet();
                return PluginDecision.allow(context.headers());
            }
        };
        try (var plugins = new PluginPipeline(
                new PluginRegistry(true, List.of(plugin)), new PluginExecutionSettings(Duration.ofSeconds(1)))) {
            var router = new Router(PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled(), plugins);
            router.configureMcpHttpSnapshot((request, rejected) -> {
                throw new Router.McpHttpAuthenticationRejected();
            });
            router.post("/mcp", request -> {
                dispatches.incrementAndGet();
                return GatewayResponse.json(200, "{}");
            });
            try (var netty = new NettyHttp1TestServer(router)) {
                assertThat(netty.post("/mcp", null, "{}", Map.of()).statusCode())
                        .isEqualTo(401);
                var rejected = netty.post("/mcp", null, "{}", Map.of("Origin", List.of("null")));
                assertThat(rejected.statusCode()).isEqualTo(403);
                assertThat(rejected.body()).contains("origin_not_allowed");
                assertThat(dispatches).hasValue(0);
                assertThat(hooks).hasValue(0);
            }
        }
    }

    @Test
    void mountedFallbackFencesPolicyAndAbortsUnsentStreamWithoutAffectingRegisteredPaths() throws Exception {
        var generation = new AtomicReference<Object>(new Object());
        var unavailable = new AtomicBoolean();
        var aborted = new AtomicInteger();
        var calls = new AtomicInteger();
        var plugin = new CleverPlugin() {
            public String name() {
                return "llm-mount";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.HTTP_PRE_REQUEST);
            }

            public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
                return PluginDecision.allow(context.headers());
            }
        };
        try (var plugins = new PluginPipeline(
                new PluginRegistry(false, List.of(plugin)), new PluginExecutionSettings(Duration.ofSeconds(1)))) {
            var router = new Router(PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled(), plugins);
            router.configureLlmHttpSnapshot((request, rejected) -> {
                if (unavailable.get()) throw new SnapshotUnavailableException();
                return new Router.McpHttpSelection(
                        new Router.McpHttpSnapshot(generation.get(), generation::get), Router.McpMessageKind.LLM);
            });
            router.get("/v1/plugins", request -> GatewayResponse.json(200, "{}"));
            router.fallback(request -> {
                calls.incrementAndGet();
                generation.set(new Object());
                return GatewayResponse.stream(
                        200,
                        Map.of("x-provider-secret", "private"),
                        output -> output.write("data: secret\n\n".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                        aborted::incrementAndGet);
            });
            try (var netty = new NettyHttp1TestServer(router)) {
                var result = netty.get("/mounted/provider", null);
                assertThat(result.statusCode()).isEqualTo(409);
                assertThat(result.body()).contains("\"outcome\":\"unknown\"", "\"retryable\":false");
                assertThat(result.headers().firstValue("x-provider-secret")).isEmpty();
                assertThat(result.headers().firstValue("x-should-retry")).contains("false");
                assertThat(calls).hasValue(1);
                assertThat(aborted).hasValue(1);
                unavailable.set(true);
                assertThat(netty.get("/unknown", null).statusCode()).isEqualTo(503);
                assertThat(netty.get("/v1/plugins", null).statusCode()).isEqualTo(200);
                assertThat(calls).hasValue(1);
            }
        }
    }

    @Test
    void llmHttpHooksRespectDatabaseEnablementAndDoNotRepeatOnGenerationChange() throws Exception {
        var pre = new AtomicInteger();
        var post = new AtomicInteger();
        var calls = new AtomicInteger();
        var generation = new AtomicReference<Object>(new Object());
        var change = new AtomicBoolean();
        var plugin = new CleverPlugin() {
            public String name() {
                return "llm-http-test";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.HTTP_PRE_REQUEST, PluginHook.HTTP_POST_REQUEST);
            }

            public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
                pre.incrementAndGet();
                if (change.get()) generation.set(new Object());
                return PluginDecision.allow(context.headers());
            }

            public PluginDecision onHttpPostRequest(HttpPostRequestContext context) {
                post.incrementAndGet();
                return PluginDecision.allow(context.responseHeaders());
            }
        };
        try (var plugins = new PluginPipeline(
                new PluginRegistry(false, List.of(plugin)), new PluginExecutionSettings(Duration.ofSeconds(1)))) {
            var router = new Router(PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled(), plugins);
            var enabled = new icu.funkye.clever.plugins.PluginRuntimeStore.Snapshot(true, Map.of(), 1);
            router.configureLlmHttpSnapshot((request, rejected) -> new Router.McpHttpSelection(
                    new Router.McpHttpSnapshot(generation.get(), generation::get, enabled), Router.McpMessageKind.LLM));
            router.get("/v1/models", request -> {
                calls.incrementAndGet();
                return GatewayResponse.json(200, "{}");
            });
            try (var netty = new NettyHttp1TestServer(router)) {
                assertThat(netty.get("/v1/models", null).statusCode()).isEqualTo(200);
                assertThat(pre).hasValue(1);
                assertThat(post).hasValue(1);
                assertThat(calls).hasValue(1);
                var rejected = netty.get("/v1/models", null, Map.of("Origin", List.of("null")));
                assertThat(rejected.statusCode()).isEqualTo(403);
                assertThat(rejected.body()).contains("origin_not_allowed");
                assertThat(pre).hasValue(1);
                assertThat(post).hasValue(2);
                change.set(true);
                assertThat(netty.get("/v1/models", null).statusCode()).isEqualTo(503);
                assertThat(pre).hasValue(2);
                assertThat(post).hasValue(2);
                assertThat(calls).hasValue(1);
            }
        }
    }

    @Test
    void realHttpPreservesRejectionAndFailsClosedAcrossDomainOrGenerationChanges() throws Exception {
        var pre = new AtomicInteger();
        var post = new AtomicInteger();
        var production = new AtomicReference<Object>(new Object());
        var mutateInPost = new AtomicBoolean();
        var plugin = new CleverPlugin() {
            public String name() {
                return "http-scope-probe";
            }

            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.HTTP_PRE_REQUEST, PluginHook.HTTP_POST_REQUEST);
            }

            public PluginDecision onHttpPreRequest(HttpPreRequestContext context) {
                pre.incrementAndGet();
                return PluginDecision.allow(context.headers());
            }

            public PluginDecision onHttpPostRequest(HttpPostRequestContext context) {
                post.incrementAndGet();
                if (mutateInPost.get()) production.set(new Object());
                return PluginDecision.allow(context.responseHeaders());
            }
        };
        try (var plugins = new PluginPipeline(
                new PluginRegistry(true, List.of(plugin)),
                new PluginExecutionSettings(Duration.ofMillis(250), Duration.ofMillis(500), 4))) {
            var router = new Router(PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled(), plugins);
            var resources = new AtomicReference<Object>(new Object());
            var unavailable = new AtomicBoolean();
            var enabled = new AtomicBoolean();
            var mutate = new AtomicBoolean();
            var crossDomain = new AtomicBoolean();
            router.configureMcpHttpSnapshot((request, rejected) -> {
                if (enabled.get() && !rejected) return null;
                if (unavailable.get()) throw new SnapshotUnavailableException();
                var selected = "resources/list".equals(request.header("mcp-method")) ? resources : production;
                var runtime = enabled.get()
                        ? new icu.funkye.clever.plugins.PluginRuntimeStore.Snapshot(true, Map.of(), 1)
                        : null;
                return new Router.McpHttpSelection(
                        new Router.McpHttpSnapshot(selected.get(), selected::get, runtime), null);
            });
            router.post("/mcp", request -> {
                if (crossDomain.get()) Router.requireMcpHttpSnapshot(resources.get());
                if (mutate.get()) production.set(new Object());
                return GatewayResponse.json(200, "{\"ok\":true}");
            });
            try (var netty = new NettyHttp1TestServer(router)) {
                assertThat(netty.post("/mcp", null, "{}", Map.of()).statusCode())
                        .isEqualTo(200);
                assertThat(pre).hasValue(0);
                assertThat(post).hasValue(0);
                var denied = netty.post("/mcp", null, "{}", Map.of("Origin", List.of("null")));
                assertThat(denied.statusCode()).isEqualTo(403);
                assertThat(denied.body()).contains("origin_not_allowed");
                assertThat(pre).hasValue(0);
                assertThat(post).hasValue(0);
                crossDomain.set(true);
                assertThat(netty.post("/mcp", null, "{}", Map.of()).statusCode())
                        .isEqualTo(503);
                crossDomain.set(false);
                mutate.set(true);
                var changed = netty.post("/mcp", null, "{}", Map.of());
                assertThat(changed.statusCode()).isEqualTo(503);
                assertThat(changed.body()).doesNotContain("\"ok\":true");
                mutate.set(false);
                unavailable.set(true);
                assertThat(netty.post("/mcp", null, "{}", Map.of()).statusCode())
                        .isEqualTo(503);
                assertThat(netty.post("/mcp", null, "{}", Map.of("Origin", List.of("null")))
                                .statusCode())
                        .isEqualTo(403);
                assertThat(pre).hasValue(0);
                assertThat(post).hasValue(0);
                unavailable.set(false);
                enabled.set(true);
                assertThat(netty.post("/mcp", null, "{}", Map.of()).statusCode())
                        .isEqualTo(200);
                assertThat(pre).hasValue(1);
                assertThat(post).hasValue(1);
                assertThat(netty.post("/mcp", null, "{}", Map.of("Origin", List.of("null")))
                                .statusCode())
                        .isEqualTo(403);
                assertThat(pre).hasValue(1);
                assertThat(post).hasValue(2);
                mutateInPost.set(true);
                var changedAfterReject = netty.post("/mcp", null, "{}", Map.of("Origin", List.of("null")));
                assertThat(changedAfterReject.statusCode()).isEqualTo(403);
                assertThat(changedAfterReject.body()).contains("origin_not_allowed");
                assertThat(pre).hasValue(1);
                assertThat(post).hasValue(3);
            }
        }
    }
}

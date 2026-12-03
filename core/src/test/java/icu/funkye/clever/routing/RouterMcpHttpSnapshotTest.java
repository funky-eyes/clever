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

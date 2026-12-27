package icu.funkye.clever.routing;

import icu.funkye.clever.server.NettyHttp1TestServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(30)
class RequestContextLifetimeTest {
    private static final int BATCH = 64;

    @Test
    void virtualThreadsKeepTheirSelectionAndUnwindBothRequestBindingsAfterSuspension() throws Exception {
        var router = new Router();
        var selections = new AtomicReferenceArray<Router.McpHttpSelection>(BATCH);
        router.configureLlmHttpSnapshot((request, ignored) -> selections.get(Integer.parseInt(request.query())));
        // Use bounded batches and a fresh virtual thread for each request. Exercise both fast and suspended paths.
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int batch = 0; batch < 1024; batch++) {
                var pending = new ArrayList<Future<Void>>(BATCH);
                for (int i = 0; i < BATCH; i++) {
                    int slot = i;
                    int sequence = batch * BATCH + slot;
                    var selection = selection();
                    selections.set(slot, selection);
                    pending.add(workers.submit(() -> {
                        exercise(router, slot, sequence, selection);
                        return null;
                    }));
                }
                for (var result : pending) result.get();
            }
        }
    }

    private static void exercise(Router router, int slot, int sequence, Router.McpHttpSelection selection)
            throws Exception {
        requireUnbound();
        var request = request(slot);
        var chain = "192.0.2." + (slot + 1) + ", 198.51.100." + (sequence % 251 + 1);
        ForwardedForContext.call(
                chain,
                () -> router.withMcpHttpSnapshot(request, null, () -> {
                    if (slot % 4 == 0) Thread.yield();
                    Router.markLlmHandlerStarted();
                    if (!selection.actionStarted().get() || Router.selectedLlmHttpSnapshot() != selection.snapshot())
                        throw new AssertionError("Request lost its selected snapshot or handler marker");
                    if (!chain.equals(ForwardedForContext.current()))
                        throw new AssertionError("Request lost its forwarded chain");
                    return null;
                }));
        requireUnbound();
    }

    private static void requireUnbound() {
        if (Router.mcpMessageKind() != null || ForwardedForContext.current() != null)
            throw new AssertionError("A request binding survived its invocation");
    }

    @Test
    void failedNestedWebSocketSetupRestoresTheHttpRequest() throws Exception {
        var router = new Router();
        var outer = selection();
        var inner = selection();
        router.configureLlmHttpSnapshot((request, ignored) -> request.query().equals("0") ? outer : inner);
        var failure = new IllegalStateException("abort");
        ForwardedForContext.call(
                "192.0.2.1",
                () -> router.withMcpHttpSnapshot(request(0), null, () -> {
                    assertThatThrownBy(() -> ForwardedForContext.call(
                                    "192.0.2.2",
                                    () -> router.withLlmHttpSnapshot(
                                            request(1),
                                            () -> {
                                                assertThat(ForwardedForContext.current())
                                                        .isEqualTo("192.0.2.2");
                                                assertThat(Router.selectedLlmHttpSnapshot())
                                                        .isSameAs(inner.snapshot());
                                                Router.markLlmHandlerStarted();
                                                throw failure;
                                            },
                                            ignored -> {
                                                throw new AssertionError();
                                            },
                                            ignored -> {
                                                throw new AssertionError();
                                            })))
                            .isSameAs(failure);
                    assertThat(inner.actionStarted().get()).isTrue();
                    assertThat(outer.actionStarted().get()).isFalse();
                    assertThat(Router.selectedLlmHttpSnapshot()).isSameAs(outer.snapshot());
                    assertThat(ForwardedForContext.call(null, ForwardedForContext::current))
                            .isEqualTo("192.0.2.1");
                    return null;
                }));
        requireUnbound();
    }

    @Test
    void staleHttpRepliesPreserveStartedLlmAndDirectToolOutcomes() throws Exception {
        var json = JsonMapper.builder().build();
        var router = new Router();
        var generation = new AtomicReference<>(new Object());
        var llmCalls = new AtomicInteger();
        var toolCalls = new AtomicInteger();
        router.configureLlmHttpSnapshot((request, ignored) -> new Router.McpHttpSelection(
                new Router.McpHttpSnapshot(generation.get(), generation::get), Router.McpMessageKind.LLM));
        router.configureMcpHttpSnapshot((request, ignored) -> new Router.McpHttpSelection(
                new Router.McpHttpSnapshot(generation.get(), generation::get), Router.McpMessageKind.DIRECT_TOOL_CALL));
        router.post("/v1/chat/completions", request -> {
            assertThat(Router.selectedLlmHttpSnapshot()).isNotNull();
            Router.markDirectToolCallStarted(json.readTree("99"));
            llmCalls.incrementAndGet();
            generation.set(new Object());
            return GatewayResponse.text(200, "stale");
        });
        router.post("/mcp", request -> {
            assertThat(Router.selectedLlmHttpSnapshot()).isNull();
            var id = json.readTree(request.body()).get("id");
            Router.markDirectToolCallStarted(id);
            if (id != null) toolCalls.incrementAndGet();
            generation.set(new Object());
            return GatewayResponse.text(200, "stale");
        });
        try (var server = new NettyHttp1TestServer(router)) {
            var llm = server.post("/v1/chat/completions", null, "{}");
            assertThat(llm.statusCode()).isEqualTo(409);
            assertThat(llm.headers().firstValue("x-should-retry")).contains("false");
            assertThat(llm.headers().firstValue("cache-control")).contains("no-store");
            var error = json.readTree(llm.body()).get("error");
            assertThat(error.get("code").textValue()).isEqualTo("policy_changed");
            assertThat(error.get("outcome").textValue()).isEqualTo("unknown");
            assertThat(error.get("retryable").booleanValue()).isFalse();

            var beforeStart = server.post("/mcp", null, "{}");
            assertThat(beforeStart.statusCode()).isEqualTo(503);
            assertThat(beforeStart.body()).doesNotContain("stale", "unknown");
            assertThat(toolCalls.get()).isZero();

            var mcp = server.post("/mcp", null, "{\"id\":\"call-7\"}");
            assertThat(mcp.statusCode()).isEqualTo(200);
            assertThat(mcp.headers().firstValue("x-should-retry")).contains("false");
            var envelope = json.readTree(mcp.body());
            assertThat(envelope.path("id").textValue()).isEqualTo("call-7");
            assertThat(envelope.at("/error/code").intValue()).isEqualTo(-32003);
            assertThat(envelope.at("/error/data/outcome").textValue()).isEqualTo("unknown");
            assertThat(envelope.at("/error/data/retryable").toString()).isEqualTo("false");
            assertThat(toolCalls.get()).isOne();
            assertThat(llmCalls.get()).isOne();
        }
    }

    private static Router.McpHttpSelection selection() {
        var generation = new Object();
        return new Router.McpHttpSelection(
                new Router.McpHttpSnapshot(generation, () -> generation), Router.McpMessageKind.LLM);
    }

    private static GatewayRequest request(int slot) {
        return new GatewayRequest("POST", "/v1/chat/completions", Integer.toString(slot), Map.of(), new byte[0], null);
    }
}

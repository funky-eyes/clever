package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.GatewayStreamSink;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.routing.RequestAbortSignal.NONE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmEnsembleStreamTest {
    private static final List<LlmRegistry.Route> ROUTES = List.of(route("a"), route("b"));
    private static final LlmChatEnsemble.Inspect ALLOW = (response, deadline, abort) -> response;

    private static LlmRegistry.Route route(String provider) {
        return new LlmRegistry.Route(
                "team",
                "chat",
                "id",
                1,
                provider,
                1,
                "https://example.invalid",
                0,
                "openai",
                LlmRegistry.RoutingStrategy.FAILOVER,
                1,
                LlmRetryPolicy.DEFAULT,
                null,
                "upstream-model",
                LlmRegistry.Capability.CHAT);
    }

    private static LlmChatEnsemble.Settings settings() {
        var raw = new LlmChatEnsemble.Settings(List.of("a"), "b", 1).toJson();
        return LlmChatEnsemble.Settings.parse(raw.put("stream_judge", true));
    }

    private static ObjectNode input(boolean stream) {
        var request = JSON.createObjectNode().put("model", "chat").put("stream", stream);
        request.putArray("messages").addObject().put("role", "user").put("content", "a question");
        return request;
    }

    private static GatewayResponse answer() {
        var json = JSON.createObjectNode().put("object", "chat.completion");
        json.putArray("choices")
                .addObject()
                .put("index", 0)
                .put("finish_reason", "stop")
                .putObject("message")
                .put("role", "assistant")
                .put("content", "answer");
        return OpenAiApi.json(200, json);
    }

    private static long deadline() {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
    }

    private static void assertAvailable(LlmChatEnsemble engine) throws Exception {
        long end = deadline();
        while (true) {
            try {
                var complete =
                        engine.run(settings(), input(false), ROUTES, end, NONE, (a, b, c, d, e) -> answer(), ALLOW);
                assertThat(complete.streaming()).isFalse();
                return;
            } catch (OpenAiApi.Failure busy) {
                if (!"ensemble_overloaded".equals(busy.code) || end - System.nanoTime() <= 0) throw busy;
                Thread.sleep(5);
            }
        }
    }

    @Test
    @Timeout(15)
    void unsupportedPromptsNeverStartAStreamingPanel() {
        var engine = new LlmChatEnsemble(2);
        var rich = input(true);
        ((ObjectNode) rich.path("messages").get(0))
                .putArray("content")
                .addObject()
                .put("type", "image_url")
                .put("image_url", "https://example.invalid");
        var unsafe = input(true).put("tools", true);
        var json = input(true);
        json.putObject("response_format").put("type", "json_object");
        for (var request : List.of(rich, unsafe, json)) {
            assertThatThrownBy(() -> engine.run(
                            settings(),
                            request,
                            ROUTES,
                            deadline(),
                            NONE,
                            (a, b, c, d, e) -> {
                                throw new AssertionError("Unexpected dispatch");
                            },
                            ALLOW))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                            .isEqualTo(400));
        }
    }

    @Test
    @Timeout(15)
    void omitsUsageWithoutOptInAndForwardsHeartbeatsAndFailures() throws Exception {
        for (boolean error : List.of(false, true)) {
            var engine = new LlmChatEnsemble(2);
            var request = input(true);
            if (!error) request.putObject("stream_options").put("include_usage", false);
            var response = engine.run(
                    settings(),
                    request,
                    ROUTES,
                    deadline(),
                    NONE,
                    (route, body, ordinal, end, abort) -> {
                        if (ordinal == 1) return answer();
                        return GatewayResponse.stream(200, Map.of(), out -> {
                            out.writeUtf8(": keep-alive\n\n");
                            var event = JSON.createObjectNode()
                                    .put("id", "id")
                                    .put("created", 1)
                                    .put("model", "chat")
                                    .put("object", "chat.completion.chunk");
                            var choice = event.putArray("choices")
                                    .addObject()
                                    .put("index", 0)
                                    .put("finish_reason", "stop");
                            choice.putObject("delta").put("content", "judged");
                            event.putObject("usage")
                                    .put("prompt_tokens", 1)
                                    .put("completion_tokens", 2)
                                    .put("total_tokens", 3);
                            out.write(OpenAiStreamChunks.frame(JSON.writeValueAsBytes(event)));
                            event.putArray("choices");
                            out.write(OpenAiStreamChunks.frame(JSON.writeValueAsBytes(event)));
                            if (error) out.writeUtf8("data: {\"error\":{\"code\":\"upstream_error\"}}\n\n");
                            else out.write(OpenAiStreamChunks.DONE);
                        });
                    },
                    ALLOW);
            var frames = new java.util.ArrayList<String>();
            response.stream().produce(new GatewayStreamSink() {
                @Override
                public void write(byte[] frame) {
                    frames.add(new String(frame, java.nio.charset.StandardCharsets.UTF_8));
                }

                @Override
                public boolean isOpen() {
                    return true;
                }
            });
            assertThat(frames).hasSize(3);
            assertThat(frames.getFirst()).isEqualTo(": keep-alive\n\n");
            assertThat(frames.get(1)).contains("judged").doesNotContain("usage");
            assertThat(frames.getLast()).contains(error ? "upstream_error" : "[DONE]");
            assertAvailable(engine);
        }
    }

    @Test
    @Timeout(15)
    void failedHandoffsReleaseTheProviderExactlyOnce() throws Exception {
        for (String scenario : List.of("null", "buffered", "status", "inspection")) {
            var engine = new LlmChatEnsemble(2);
            var closed = new AtomicInteger();
            var invalid = GatewayResponse.stream(
                    scenario.equals("status") ? 503 : 200,
                    Map.of(),
                    sink -> {
                        throw new AssertionError("Unexpected stream");
                    },
                    closed::incrementAndGet);
            LlmChatEnsemble.Dispatch dispatch = (route, request, ordinal, end, signal) -> {
                if (ordinal == 1) return answer();
                return switch (scenario) {
                    case "null" -> null;
                    case "buffered" -> answer();
                    default -> invalid;
                };
            };
            LlmChatEnsemble.Inspect inspect = (response, end, signal) -> {
                if (response.streaming() && scenario.equals("inspection")) throw new IOException("inspection refused");
                return response;
            };
            if (scenario.equals("inspection")) {
                assertThatThrownBy(
                                () -> engine.run(settings(), input(true), ROUTES, deadline(), NONE, dispatch, inspect))
                        .isInstanceOf(IOException.class)
                        .hasMessage("inspection refused");
            } else {
                assertThatThrownBy(
                                () -> engine.run(settings(), input(true), ROUTES, deadline(), NONE, dispatch, inspect))
                        .isInstanceOfSatisfying(OpenAiApi.Failure.class, error -> assertThat(error.status)
                                .isEqualTo(502));
            }
            assertThat(closed).hasValue(scenario.equals("null") || scenario.equals("buffered") ? 0 : 1);
            assertAvailable(engine);
        }
    }

    @Test
    @Timeout(15)
    void closingAnActiveStreamDoesNotReleaseItsPermitUntilTheProducerExits() throws Exception {
        var engine = new LlmChatEnsemble(2);
        var closed = new AtomicInteger();
        var reply = engine.run(
                settings(),
                input(true),
                ROUTES,
                deadline(),
                NONE,
                (route, body, ordinal, end, signal) -> ordinal == 1
                        ? answer()
                        : GatewayResponse.stream(
                                200, Map.of(), out -> out.write(OpenAiStreamChunks.DONE), closed::incrementAndGet),
                ALLOW);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var sink = new GatewayStreamSink() {
            @Override
            public void write(byte[] ignored) throws Exception {
                entered.countDown();
                if (!release.await(4, TimeUnit.SECONDS)) throw new AssertionError("Test consumer timed out");
                throw new IOException("client disconnected");
            }

            @Override
            public boolean isOpen() {
                return true;
            }
        };
        var drain = new FutureTask<>(() -> {
            reply.stream().produce(sink);
            return true;
        });
        Thread.startVirtualThread(drain);
        try {
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            reply.abortStream();
            reply.abortStream();
            assertThat(closed).hasValue(1);
            assertThatThrownBy(() -> engine.run(
                            settings(),
                            input(true),
                            ROUTES,
                            deadline(),
                            NONE,
                            (route, body, ordinal, end, signal) -> {
                                throw new AssertionError("Unexpected dispatch");
                            },
                            ALLOW))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.code)
                            .isEqualTo("ensemble_overloaded"));
        } finally {
            release.countDown();
        }
        assertThatThrownBy(() -> drain.get(2, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(IOException.class);
        assertThatThrownBy(() -> reply.stream().produce(sink)).isInstanceOf(IOException.class);
        assertThat(closed).hasValue(1);
        assertAvailable(engine);
    }
}

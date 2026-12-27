package icu.funkye.clever.llm;

import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.GatewayStreamSink;
import icu.funkye.clever.routing.RequestAbortSignal;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmProtocolGuardrailsTest {
    private static final Map<String, String> SSE = Map.of("content-type", "text/event-stream");

    @Test
    void checksOnlyDecodedVideoTextAndTreatsEnforcedMasksAsRejections() {
        var rules = policy(
                """
                [{"direction":"input","action":"redact","literal":"private 屏幕","case_sensitive":false}]
                """);
        var definition = new LlmGuardrailBindings.Definition("g", rules, null, List.of());
        var events = new ArrayList<LlmChatGuardrails.Event>();
        var guard = new LlmProtocolGuardrails(
                new LlmChatGuardrails(events::add),
                new LlmChatGuardrails.Scope(List.of(definition), null, null),
                LlmGuardrailBindings.Surface.VIDEO,
                Long.MAX_VALUE,
                RequestAbortSignal.NONE,
                () -> {
                    throw new AssertionError("A video rule cannot initiate an external inspection");
                });
        guard.videoInput("A public 屏幕");
        guard.videoInput("a".repeat(65536));
        assertThat(events).isEmpty();
        assertThatThrownBy(() -> guard.videoInput("A PRIVATE 屏幕"))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> {
                    assertThat(failure.status).isEqualTo(422);
                    assertThat(failure.code).isEqualTo("guardrail_blocked");
                    assertThat(failure.getMessage()).doesNotContain("PRIVATE", "屏幕");
                });
        assertThatThrownBy(() -> guard.videoInput("a".repeat(65537)))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> {
                    assertThat(failure.status).isEqualTo(503);
                    assertThat(failure.code).isEqualTo("guardrail_unavailable");
                });
        assertThat(events)
                .extracting(LlmChatGuardrails.Event::outcome)
                .containsExactly(LlmChatGuardrails.Outcome.BLOCK, LlmChatGuardrails.Outcome.ERROR);
    }

    @Test
    void joinsSelectedChatMessagesAndMasksOnlyOriginalSlots() {
        var rules = policy(
                """
                [{"direction":"input","action":"redact","literal":"SECR\\nET","case_sensitive":false,
                  "join_messages":true,"input_messages":"latest_turn"}]
                """);
        var body = (ObjectNode)
                OpenAiChatJson.JSON.readTree(
                        """
                {"messages":[{"role":"user","content":"secr"},{"role":"assistant","content":"et"},
                             {"role":"system","content":"excluded"},
                             {"role":"user","content":"visible SeCr"},{"role":"tool","content":"eT suffix"}]}
                """);
        assertThat(LlmChatGuardrails.Policy.parse(rules.toJson())).isEqualTo(rules);
        assertThat(new LlmChatGuardrails().inspectInput(rules, body)).isTrue();
        assertThat(body.at("/messages/0/content").asText()).isEqualTo("secr");
        assertThat(body.at("/messages/2/content").asText()).isEqualTo("excluded");
        assertThat(body.at("/messages/3/content").asText()).isEqualTo("visible [REDACTED]");
        assertThat(body.at("/messages/4/content").asText()).isEqualTo("[REDACTED] suffix");
    }

    @Test
    void joinedBlockObservesOriginalTextBeforeAnyRedactionAndLegacyRulesStayPerMessage() {
        var legacy = policy(
                """
                [{"direction":"input","action":"block","literal":"red\\nflag"}]
                """);
        var both = policy(
                """
                [{"direction":"input","action":"redact","literal":"red"},
                 {"direction":"input","action":"block","literal":"red\\nflag","join_messages":true}]
                """);
        var body = (ObjectNode)
                OpenAiChatJson.JSON.readTree(
                        """
                {"messages":[{"role":"user","content":"red"},{"role":"assistant","content":"flag"}]}
                """);
        var inspector = new LlmChatGuardrails();
        assertThat(inspector.inspectInput(legacy, body)).isFalse();
        assertThatThrownBy(() -> inspector.inspectInput(both, body.deepCopy()))
                .isInstanceOfSatisfying(
                        OpenAiApi.Failure.class, error -> assertThat(error.code).isEqualTo("guardrail_blocked"));
        assertThat(body.at("/messages/0/content").asText()).isEqualTo("red");
    }

    @Test
    void surfaceAndAuthoritySelectorsPreventCrossProtocolAndCrossTeamMatches() throws Exception {
        var binding = LlmGuardrailBindings.parse(
                """
                {"definitions":[{"id":"g","local":{"mode":"enforce","rules":[
                  {"direction":"both","action":"block","literal":"blocked"}]}}],
                 "bindings":[{"guardrail_id":"g","scope":"team","scope_id":"owner","surface":"mcp"},
                             {"guardrail_id":"g","scope":"model","scope_id":"alias"}]}
                """);
        var request = OpenAiChatJson.JSON.readTree("{\"secret\":\"blocked\"}");
        var owner = new Principal(
                "user",
                icu.funkye.clever.auth.CredentialType.API_TOKEN,
                Set.of("tools.execute"),
                Set.of("owner"),
                false);
        var outside = new Principal(
                "other",
                icu.funkye.clever.auth.CredentialType.API_TOKEN,
                Set.of("tools.execute"),
                Set.of("foreign"),
                false);
        assertThatThrownBy(() -> LlmProtocolGuardrails.mcp(binding, "gateway", null, "owner", owner)
                        .mcpInput(request))
                .isInstanceOfSatisfying(McpServiceException.class, error -> assertThat(error.code())
                        .isEqualTo(-32003));
        LlmProtocolGuardrails.mcp(binding, "gateway", null, "owner", outside).mcpInput(request);
        assertThat(binding.resolve(
                        LlmGuardrailBindings.Surface.PASSTHROUGH,
                        LlmGuardrailBindings.Context.model("alias", "owner", "caller", List.of())))
                .isEmpty();
        assertThat(binding.resolve("alias", "owner", "caller", List.of())).hasSize(1);
        assertThatThrownBy(
                        () -> LlmGuardrailBindings.parse(
                                """
                {"definitions":[{"id":"g","local":{"mode":"enforce","rules":[
                  {"direction":"input","action":"block","literal":"x","join_messages":true} ]}}],
                 "bindings":[{"guardrail_id":"g","scope":"mcp_server","scope_id":"gateway"}]}
                """))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void inspectsTranscriptionEventsTextAndSubtitlesWithStrictCompletion() throws Exception {
        var transcription = LlmGuardrailBindings.Surface.AUDIO_TRANSCRIPTION;
        var guard = protocol(transcription, "enforce", "private", () -> {});
        for (String media : List.of("text/plain", "application/x-subrip", "text/vtt")) {
            var denied =
                    new GatewayResponse(200, Map.of("content-type", media), "private".getBytes(StandardCharsets.UTF_8));
            assertThatThrownBy(() -> guard.output(denied))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, error -> assertThat(error.code)
                            .isEqualTo("guardrail_blocked"));
            var invalid = new GatewayResponse(200, Map.of("content-type", media), new byte[] {(byte) 0xc3});
            assertThatThrownBy(() -> guard.output(invalid))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, error -> assertThat(error.code)
                            .isEqualTo("guardrail_unavailable"));
            assertThat(protocol(transcription, "monitor", "private", () -> {}).output(invalid))
                    .isSameAs(invalid);
        }
        var delta = "data: {\"type\":\"transcript.text.delta\",\"delta\":\"pri\"}\n\n";
        var segment = "data: {\"type\":\"transcript.text.segment\",\"text\":\"one\"}\n\n";
        var done = "data: {\"type\":\"transcript.text.done\",\"text\":\"complete\"}\n\n";
        var end = "data: [DONE]\n\n";
        var clean = delta + segment + done + end;
        assertThat(guard.output(stream(clean)).body()).isEqualTo(clean.getBytes(StandardCharsets.UTF_8));
        for (var denied : List.of(
                delta + delta.replace("pri", "vate") + done,
                segment.replace("one", "private") + done,
                done.replace("complete", "private"),
                segment.replace("one", "pri") + segment.replace("one", "vate") + done)) {
            assertThatThrownBy(() -> guard.output(stream(denied)))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, error -> assertThat(error.code)
                            .isEqualTo("guardrail_blocked"));
        }
        for (var bad : List.of(
                delta,
                delta + end,
                done + delta,
                done + end + end,
                done.replace("text.done", "unknown"),
                done.replace("\"complete\"", "1"))) {
            assertThatThrownBy(() -> guard.output(stream(bad)))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, error -> assertThat(error.code)
                            .isEqualTo("guardrail_unavailable"));
        }
    }

    @Test
    void translatedAudioRequiresInspectableTextAndPreservesMonitorBytes() throws Exception {
        var translated = LlmGuardrailBindings.Surface.AUDIO_TRANSLATION;
        var authorized = new java.util.concurrent.atomic.AtomicInteger();
        var enforce = protocol(translated, "enforce", "secret", authorized::incrementAndGet);
        var monitor = protocol(translated, "monitor", "secret", () -> {});
        var json = Map.of("content-type", "application/json");
        var clean = new GatewayResponse(200, json, "{\"text\":\"東京\"}".getBytes(StandardCharsets.UTF_8));
        assertThat(enforce.output(clean)).isSameAs(clean);
        var text = new GatewayResponse(
                200, Map.of("content-type", "text/plain"), "translated".getBytes(StandardCharsets.UTF_8));
        assertThat(enforce.output(text)).isSameAs(text);
        var blocked = new GatewayResponse(
                200, json, "{\"text\":\"ok\",\"segments\":[{\"text\":\"secret\"}]}".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> enforce.output(blocked))
                .isInstanceOfSatisfying(
                        OpenAiApi.Failure.class, error -> assertThat(error.code).isEqualTo("guardrail_blocked"));
        assertThat(monitor.output(blocked)).isSameAs(blocked);
        for (var invalid : List.of(
                new GatewayResponse(200, json, "{\"text\":null}".getBytes(StandardCharsets.UTF_8)),
                new GatewayResponse(200, Map.of("content-type", "application/octet-stream"), new byte[] {1, 2, 3}),
                new GatewayResponse(200, json, "{}".getBytes(StandardCharsets.UTF_8)))) {
            assertThatThrownBy(() -> enforce.output(invalid))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, error -> assertThat(error.code)
                            .isEqualTo("guardrail_unavailable"));
            assertThat(monitor.output(invalid)).isSameAs(invalid);
        }
        assertThat(authorized).hasValue(2);
    }

    @Test
    void checksTextAcrossNativeSseFramesBeforeOneByteCanBeReleased() throws Exception {
        var calls = new AtomicInteger();
        var responses = stream(
                """
                data: {"type":"response.output_text.delta","output_index":0,"content_index":0,"delta":"se"}

                data: {"type":"response.output_text.delta","output_index":0,"content_index":0,"delta":"cret"}

                data: {"type":"response.completed","response":{"output":[]}}

                """);
        var messages = stream(
                """
                data: {"type":"message_start"}

                data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":"se"}}

                data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"cret"}}

                data: {"type":"message_stop"}

                """);
        var gemini = stream(
                """
                data: {"candidates":[{"index":0,"content":{"parts":[{"text":"se"}]}}]}

                data: {"candidates":[{"index":0,"content":{"parts":[{"text":"cret"}]},"finishReason":"STOP"}]}

                """);
        for (var surface : List.of(
                LlmGuardrailBindings.Surface.RESPONSES,
                LlmGuardrailBindings.Surface.MESSAGES,
                LlmGuardrailBindings.Surface.GEMINI)) {
            var inspector = protocol(surface, "enforce", "secret", calls::incrementAndGet);
            var response =
                    switch (surface) {
                        case RESPONSES -> responses;
                        case MESSAGES -> messages;
                        case GEMINI -> gemini;
                        default -> throw new AssertionError();
                    };
            assertThatThrownBy(() -> inspector.output(response))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, error -> assertThat(error.code)
                            .isEqualTo("guardrail_blocked"));
        }
        assertThat(calls).hasValue(0);
        var valid = protocol(LlmGuardrailBindings.Surface.RESPONSES, "enforce", "different", calls::incrementAndGet)
                .output(responses);
        assertThat(valid.status()).isEqualTo(200);
        assertThat(new String(valid.body(), StandardCharsets.UTF_8)).contains("response.completed");
        assertThat(calls).hasValue(1);
    }

    @Test
    void guardedPassthroughPreservesAnthropicPingFrames() throws Exception {
        String wire =
                """
                event: ping
                data: {"type":"ping"}

                event: message_start
                data: {"type":"message_start"}

                event: ping
                data: {"type":"ping"}

                event: message_stop
                data: {"type":"message_stop"}

                """;
        var inspector = protocol(LlmGuardrailBindings.Surface.PASSTHROUGH, "enforce", "blocked", () -> {});
        var response = inspector.output(stream(wire));
        assertThat(new String(response.body(), StandardCharsets.UTF_8)).isEqualTo(wire);
    }

    @Test
    void unknownOpaqueAndIncompleteOutputFailsClosedOnlyInEnforcement() throws Exception {
        var output = stream("data: {\"unknown\":\"hello\"}\n\n");
        var calls = new AtomicInteger();
        assertThatThrownBy(() -> protocol(
                                LlmGuardrailBindings.Surface.PASSTHROUGH, "enforce", "secret", calls::incrementAndGet)
                        .output(output))
                .isInstanceOfSatisfying(
                        OpenAiApi.Failure.class, error -> assertThat(error.code).isEqualTo("guardrail_unavailable"));
        var monitored = protocol(LlmGuardrailBindings.Surface.PASSTHROUGH, "monitor", "secret", calls::incrementAndGet)
                .output(output);
        var data = new ArrayList<String>();
        monitored.stream().produce(new GatewayStreamSink() {
            @Override
            public boolean isOpen() {
                return true;
            }

            @Override
            public void write(byte[] chunk) {
                data.add(new String(chunk, StandardCharsets.UTF_8));
            }
        });
        assertThat(String.join("", data)).isEqualTo("data: {\"unknown\":\"hello\"}\n\n");
        assertThat(calls).hasValue(0);
    }

    @Test
    void realtimeScansSerializedTextAndEscapedViewsAndOnlyUsesLocalRules() {
        var direction = LlmChatGuardrails.Direction.OUTPUT;
        for (String wire : List.of("private", "priv\\u0061te", "priv\\\\u0061te")) {
            var rules = protocol(LlmGuardrailBindings.Surface.REALTIME, "enforce", "private", () -> {
                throw new AssertionError();
            });
            assertThatThrownBy(() -> rules.realtime(direction, "{\"delta\":\"" + wire + "\"}"))
                    .isInstanceOfSatisfying(LlmProtocolGuardrails.FrameRefusal.class, failure -> {
                        assertThat(failure.code).isEqualTo("content_filtered");
                        assertThat(failure).hasNoCause().hasMessageNotContaining("private");
                    });
            rules.realtime(LlmChatGuardrails.Direction.INPUT, wire);
        }
    }

    @Test
    void funAsrInspectsDecodedTranscriptAndJoinedValuesWithoutRewriting() {
        var direction = LlmChatGuardrails.Direction.OUTPUT;
        var rules = protocol(LlmGuardrailBindings.Surface.FUN_ASR, "enforce", "red\\nflag", () -> {
            throw new AssertionError();
        });
        var event = OpenAiChatJson.JSON.readTree("{\"nested\":[\"red\",\"fl\\u0061g\"]}");
        assertThatThrownBy(() -> rules.funAsr(direction, event)).isInstanceOf(LlmProtocolGuardrails.FrameRefusal.class);
        var transcript = OpenAiChatJson.JSON.readTree(
                """
                {"header":{"event":"result-generated"},"payload":{"output":{"sentence":{"text":"red\\nflag"}}}}
                """);
        assertThatThrownBy(() -> rules.funAsr(direction, transcript))
                .isInstanceOf(LlmProtocolGuardrails.FrameRefusal.class);
        assertThat(transcript.at("/payload/output/sentence/text").stringValue()).isEqualTo("red\nflag");
        rules.funAsr(direction, OpenAiChatJson.JSON.readTree("{\"red\\nflag\":\"safe\"}"));
    }

    @Test
    void boundsDecodedSpeechTextDepthAndComplexityAndHonorsMonitorErrors() {
        var direction = LlmChatGuardrails.Direction.OUTPUT;
        var enforce = protocol(LlmGuardrailBindings.Surface.FUN_ASR, "enforce", "never", () -> {
            throw new AssertionError();
        });
        var monitor = protocol(LlmGuardrailBindings.Surface.FUN_ASR, "monitor", "never", () -> {
            throw new AssertionError();
        });
        enforce.funAsr(direction, OpenAiChatJson.JSON.createObjectNode().put("value", "a".repeat(65536)));
        for (var item : List.of(
                OpenAiChatJson.JSON.createObjectNode().put("value", "a".repeat(65537)),
                OpenAiChatJson.JSON.readTree("[".repeat(49) + "0" + "]".repeat(49)),
                OpenAiChatJson.JSON.readTree("[" + "0,".repeat(19999) + "0]"))) {
            assertThatThrownBy(() -> enforce.funAsr(direction, item))
                    .isInstanceOfSatisfying(LlmProtocolGuardrails.FrameRefusal.class, failure -> {
                        assertThat(failure.code).isEqualTo("guardrail_unavailable");
                        assertThat(failure).hasNoCause();
                    });
            monitor.funAsr(direction, item);
        }
    }

    private static LlmProtocolGuardrails protocol(
            LlmGuardrailBindings.Surface surface,
            String mode,
            String literal,
            LlmExternalChatInspector.BeforeDispatch check) {
        var rules = LlmChatGuardrails.Policy.parse(OpenAiChatJson.JSON.readTree(
                """
                {"mode":"%s","rules":[{"direction":"output","action":"block","literal":"%s"}]}
                """
                        .formatted(mode, literal)));
        var definition = new LlmGuardrailBindings.Definition("g", rules, null, List.of());
        var scope = new LlmChatGuardrails.Scope(List.of(definition), null, null);
        return new LlmProtocolGuardrails(
                new LlmChatGuardrails(), scope, surface, Long.MAX_VALUE, RequestAbortSignal.NONE, check);
    }

    private static GatewayResponse stream(String value) {
        byte[] content = value.getBytes(StandardCharsets.UTF_8);
        return GatewayResponse.stream(200, SSE, sink -> {
            for (byte part : content) sink.write(new byte[] {part});
        });
    }

    private static LlmChatGuardrails.Policy policy(String rules) {
        return LlmChatGuardrails.Policy.parse(
                OpenAiChatJson.JSON.readTree("{\"mode\":\"enforce\",\"rules\":" + rules + "}"));
    }
}

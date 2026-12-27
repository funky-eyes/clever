package icu.funkye.clever.llm;

import icu.funkye.clever.llm.BedrockBatchHttpTest.Client;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.stream.Collectors;

import static icu.funkye.clever.llm.BedrockBatchHttpTest.fixture;
import static icu.funkye.clever.llm.BedrockBatchHttpTest.signed;
import static icu.funkye.clever.llm.LlmRegistry.Capability.CHAT;
import static icu.funkye.clever.llm.LlmRegistry.Capability.RESPONSES_BRIDGE;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

@Timeout(30)
class BedrockConversationHttpTest {
    @Test
    void checksTheDecodedMessageInsideASuccessfulInvokeChunk() throws Exception {
        fixture(CLAUDE, CHAT, false, 65536, client -> {
            var frames = invoke(false);
            var start = JSON.createObjectNode().put("type", "message_start");
            var inner = message();
            start.set("message", inner);
            inner.putObject("error").put("message", "b19-private-detail");
            frames.set(0, chunk(start));
            Surface.INVOKE.rejected(client, encode(frames), true, false);

            inner.putNull("error");
            frames.set(0, chunk(start));
            var ok = Surface.INVOKE.send(client, encode(frames));
            assertThat(ok.statusCode()).as(ok.body()).isEqualTo(200);
            assertThat(ok.body()).contains("fixture-391", "event: message_stop").doesNotContain("b19-private-detail");
            usage(client, ok, true, "SUCCESS", 46L, 119L);
        });
    }

    @Test
    void checksTheReturnedMessageBeforeAcceptingAValidInvokeResponse() throws Exception {
        fixture(CLAUDE, CHAT, false, 65536, client -> {
            var body = request(false).put("max_tokens", 2048);
            body.putObject("thinking").put("type", "enabled").put("budget_tokens", 1024);
            var mixed = (ObjectNode) JSON.readTree(bufferedInvoke());
            mixed.putObject("error").put("message", "b19-private-detail");
            client.nextReply().set(JSON.writeValueAsBytes(mixed));
            var result = client.gateway().post("/v1/messages?beta=true", client.bearer(), body.toString());
            takeCall(client, CLAUDE, "invoke");
            assertThat(result.statusCode()).as(result.body()).isEqualTo(502);
            assertThat(result.body()).doesNotContain("msg_b19", "b19-private-detail", SIGNATURE, REDACTED);
            usage(client, result, false, "UPSTREAM_ERROR", null, null);
        });
    }

    private static final String CLAUDE = "us.anthropic.claude-haiku-4-5-20251001-v1:0";
    private static final String DEEPSEEK = "us.deepseek.r1-v1:0";
    private static final String PROMPT = "What is 17 * 23?";
    private static final List<String> STEPS =
            List.of("17", " * 23", "\n\nBreak it down:\n17 * 20", " + 17 * 3", "\n= 340 + 51", "\n= 391", "");
    private static final List<String> ANSWER = List.of("17", " × 23 = 391");
    private static final String SIGNATURE = "SIGNATURE_FIXTURE_c41f";
    private static final String REDACTED = Base64.getEncoder().encodeToString("REDACTED_FIXTURE_9b2e".getBytes(UTF_8));
    private static final String HISTORY =
            """
            {"model":"alias","stream":%b,"messages":[
               {"role":"user","content":"Weather in Paris?"},
               {"role":"assistant","content":null,"tool_calls":[
                 {"id":"tooluse_1","type":"function","function":{"name":"get_weather","arguments":"{}"}}]},
               {"role":"tool","content":"sunny"%s}],
             "tools":[{"type":"function","function":{"name":"get_weather","parameters":{"type":"object","properties":{}}}}]}
            """;

    @Test
    void toolResultsMustNameThePendingCallOnBothConverseWires() throws Exception {
        for (String profile : List.of("us.amazon.nova-lite-v1:0", CLAUDE)) {
            fixture(profile, CHAT, false, 65536, client -> {
                for (boolean stream : List.of(false, true)) {
                    for (String id : List.of("", ",\"tool_call_id\":\"unrelated\"")) {
                        var denied = client.chat(HISTORY.formatted(stream, id));
                        assertThat(denied.statusCode()).as(denied.body()).isEqualTo(400);
                        assertThat(client.calls()).isEmpty();
                    }
                    client.nextReply()
                            .set(
                                    stream
                                            ? encode(converse(false, List.of("It is sunny."), 20, 4))
                                            : bufferedConverse(false, "It is sunny.", 20, 4));
                    var result = client.chat(HISTORY.formatted(stream, ",\"tool_call_id\":\"tooluse_1\""));
                    assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
                    assertThat(result.body()).contains("It is sunny.").doesNotContain(profile, "tooluse_1");
                    var sent = takeCall(client, profile, stream ? "converse-stream" : "converse");
                    assertThat(sent.at("/messages/1/content/0/toolUse/toolUseId")
                                    .textValue())
                            .isEqualTo("tooluse_1");
                    assertThat(sent.at("/messages/2/role").textValue()).isEqualTo("user");
                    var tool = sent.at("/messages/2/content/0/toolResult");
                    assertThat(tool.path("toolUseId").textValue()).isEqualTo("tooluse_1");
                    assertThat(tool.at("/content/0/text").textValue()).isEqualTo("sunny");
                    usage(client, result, stream, "SUCCESS", 20L, 4L);
                }
                assertThat(client.usage()
                                .aggregate(client.team(), null, client.model())
                                .attempts())
                        .isEqualTo(2);
            });
        }
    }

    @Test
    void converseChatPublishesOnlyReadableReasoningAndAnswer() throws Exception {
        for (var profile : List.of(DEEPSEEK, CLAUDE)) {
            fixture(profile, CHAT, false, 65536, client -> {
                for (boolean stream : List.of(false, true)) {
                    var chat = request(stream);
                    chat.putObject("thinking").put("type", "enabled").put("budget_tokens", 1024);
                    assertThat(client.chat(chat.toString()).statusCode()).isEqualTo(400);
                    assertThat(client.calls()).isEmpty();
                    reasoningReply(client, stream);
                    var result = client.chat(request(stream).toString());
                    noOpaqueReasoning(result, profile);
                    takeCall(client, profile, stream ? "converse-stream" : "converse");
                    if (stream) {
                        var events = events(result);
                        assertThat(join(events, "/choices/0/delta/reasoning_content"))
                                .isEqualTo(String.join("", STEPS));
                        assertThat(join(events, "/choices/0/delta/content")).isEqualTo(String.join("", ANSWER));
                        assertThat(events).noneMatch(event -> event.hasNonNull("usage"));
                        assertThat(result.body()).contains("data: [DONE]");
                    } else {
                        var choice = JSON.readTree(result.body()).at("/choices/0/message");
                        assertThat(choice.path("reasoning_content").textValue()).isEqualTo(String.join("", STEPS));
                        assertThat(choice.path("content").textValue()).isEqualTo(String.join("", ANSWER));
                    }
                    usage(client, result, stream, "SUCCESS", 46L, 119L);
                }
                if (profile.equals(DEEPSEEK)) {
                    var body = request(false).put("max_tokens", 2048);
                    assertThat(client.gateway()
                                    .post("/v1/messages", client.bearer(), body.toString())
                                    .statusCode())
                            .isEqualTo(403);
                    assertThat(client.calls()).isEmpty();
                }
            });
        }
    }

    @Test
    void responsesBridgeReturnsReasoningItemsWithoutOpaqueReplay() throws Exception {
        fixture(CLAUDE, RESPONSES_BRIDGE, false, 65536, client -> {
            for (boolean stream : List.of(false, true)) {
                var body = JSON.createObjectNode()
                        .put("model", "alias")
                        .put("input", PROMPT)
                        .put("stream", stream);
                body.putObject("reasoning").put("effort", "low");
                var rejected = client.gateway().post("/v1/responses", client.bearer(), body.toString());
                assertThat(rejected.statusCode()).as(rejected.body()).isEqualTo(400);
                assertThat(client.calls()).isEmpty();
                body.remove("reasoning");
                reasoningReply(client, stream);
                var result = client.gateway().post("/v1/responses", client.bearer(), body.toString());
                noOpaqueReasoning(result, CLAUDE);
                takeCall(client, CLAUDE, stream ? "converse-stream" : "converse");
                var reply = stream ? events(result).getLast().path("response") : JSON.readTree(result.body());
                assertThat(reply.path("status").textValue()).isEqualTo("completed");
                assertThat(reply.at("/output/0/type").textValue()).isEqualTo("reasoning");
                assertThat(reply.at("/output/0/content/0/text").textValue()).isEqualTo(String.join("", STEPS));
                assertThat(reply.at("/output/1/content/0/text").textValue()).isEqualTo(String.join("", ANSWER));
                usage(client, result, stream, "SUCCESS", 46L, 119L);
            }
        });
    }

    @Test
    void nativeBetaMessagesPreserveSignedAndRedactedBlocks() throws Exception {
        fixture(CLAUDE, CHAT, false, 65536, client -> {
            for (boolean stream : List.of(false, true)) {
                var body = request(stream).put("max_tokens", 2048);
                body.putObject("thinking").put("type", "enabled").put("budget_tokens", 1024);
                assertThat(client.gateway()
                                .post("/v1/messages", client.bearer(), body.toString())
                                .statusCode())
                        .isEqualTo(400);
                assertThat(client.calls()).isEmpty();
                client.nextReply().set(stream ? encode(invoke(true)) : bufferedInvoke());
                var result = client.gateway().post("/v1/messages?beta=true", client.bearer(), body.toString());
                assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
                assertThat(result.body())
                        .contains("\"model\":\"alias\"")
                        .doesNotContain("claude-haiku", "event: error");
                var sent = takeCall(client, CLAUDE, stream ? "invoke-with-response-stream" : "invoke");
                assertThat(sent.at("/thinking/budget_tokens").intValue()).isEqualTo(1024);
                assertThat(sent.path("anthropic_version").textValue()).isEqualTo("bedrock-2023-05-31");
                if (stream) {
                    var events = events(result);
                    assertThat(join(events, "/delta/thinking")).isEqualTo(String.join("", STEPS));
                    assertThat(join(events, "/delta/signature")).isEqualTo(SIGNATURE);
                    assertThat(join(events, "/content_block/data")).isEqualTo(REDACTED);
                    assertThat(join(events, "/delta/text")).isEqualTo(String.join("", ANSWER));
                    assertThat(events.getLast().path("type").textValue()).isEqualTo("message_stop");
                } else {
                    var blocks = JSON.readTree(result.body()).path("content");
                    assertThat(blocks.at("/0/thinking").textValue()).isEqualTo(String.join("", STEPS));
                    assertThat(blocks.at("/0/signature").textValue()).isEqualTo(SIGNATURE);
                    assertThat(blocks.at("/1/data").textValue()).isEqualTo(REDACTED);
                    assertThat(blocks.at("/2/text").textValue()).isEqualTo(String.join("", ANSWER));
                }
                usage(client, result, stream, "SUCCESS", 46L, 119L);
            }
        });
    }

    @Test
    void corruptPreludeOrMessageFailsBeforeServingAnyChunk() throws Exception {
        for (var wire : Surface.values()) {
            fixture(wire.profile, CHAT, false, 65536, client -> {
                for (int position : List.of(8, -1)) {
                    var first = wire.frames().getFirst().encode();
                    first[position == -1 ? first.length - 1 : position] ^= 1;
                    wire.rejected(client, first, true, false);
                }
            });
        }
    }

    @Test
    void truncatedFrameOrExceptionAfterStartNeverReplaysToFallback() throws Exception {
        for (var wire : Surface.values()) {
            fixture(wire.profile, CHAT, true, 65536, client -> {
                var frames = wire.frames();
                var start = frames.getFirst().encode();
                var second = frames.get(1).encode();
                var exception =
                        BedrockLlmTest.exception("modelStreamErrorException", "{\"message\":\"b19-private-detail\"}");
                for (var failure : List.of(Arrays.copyOf(second, second.length - 2), exception)) {
                    var combined = new ByteArrayOutputStream();
                    combined.writeBytes(start);
                    combined.writeBytes(failure);
                    wire.rejected(client, combined.toByteArray(), false, false);
                }
            });
        }
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    void explicitNullErrorsPreserveTextAndFinalUsage(Surface wire) throws Exception {
        fixture(wire.profile, CHAT, false, 65536, client -> {
            var frames = wire.frames();
            for (var frame : frames) frame.body().putNull("error");
            var result = wire.send(client, encode(frames));
            assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
            assertThat(result.body())
                    .contains("fixture-391")
                    .contains(wire == Surface.INVOKE ? "event: message_stop" : "data: [DONE]")
                    .doesNotContain("event: error", "upstream_error");
            if (wire == Surface.CONVERSE)
                assertThat(events(result).getLast().at("/usage/total_tokens").intValue())
                        .isEqualTo(165);
            usage(client, result, true, "SUCCESS", 46L, 119L);
        });
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    void rejectsMixedFirstFrameBeforeSendingSuccessHeaders(Surface wire) throws Exception {
        fixture(wire.profile, CHAT, false, 65536, client -> wire.rejected(client, mixed(wire, 0), true, false));
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    void mixedDeltaSendsNoRejectedContentOrFallback(Surface wire) throws Exception {
        fixture(
                wire.profile,
                CHAT,
                true,
                65536,
                client -> wire.rejected(client, mixed(wire, wire == Surface.INVOKE ? 2 : 1), false, false));
    }

    @ParameterizedTest
    @EnumSource(Surface.class)
    void mixedUsageCannotReplaceCountsConfirmedBeforeTheError(Surface wire) throws Exception {
        fixture(wire.profile, CHAT, true, 65536, client -> wire.rejected(client, mixed(wire, 4), false, true));
    }

    @Test
    void mixedInvokeStopKeepsPreviouslyConfirmedFinalUsage() throws Exception {
        var wire = Surface.INVOKE;
        fixture(wire.profile, CHAT, true, 65536, client -> {
            var result = wire.send(client, mixed(wire, 5));
            assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
            assertThat(result.body())
                    .contains("fixture-391", "event: error")
                    .doesNotContain("b19-private-detail", "event: message_stop");
            usage(client, result, true, "UPSTREAM_ERROR", 46L, 119L);
        });
    }

    private static byte[] mixed(Surface wire, int index) throws Exception {
        var frames = wire.frames();
        frames.get(index).body().putObject("error").put("message", "b19-private-detail");
        return encode(frames);
    }

    private enum Surface {
        CONVERSE(DEEPSEEK, "converse-stream"),
        INVOKE(CLAUDE, "invoke-with-response-stream");
        final String profile;
        final String operation;

        Surface(String profile, String operation) {
            this.profile = profile;
            this.operation = operation;
        }

        List<Frame> frames() {
            return this == INVOKE ? invoke(false) : converse(false, List.of("fixture-391"), 46, 119);
        }

        HttpResponse<String> send(Client client, byte[] bytes) throws Exception {
            var body = request(true);
            client.nextReply().set(bytes);
            HttpResponse<String> result;
            if (this == INVOKE) {
                body.put("max_tokens", 2048);
                result = client.gateway().post("/v1/messages", client.bearer(), body.toString());
            } else {
                body.putObject("stream_options").put("include_usage", true);
                result = client.chat(body.toString());
            }
            takeCall(client, profile, operation);
            return result;
        }

        void rejected(Client client, byte[] bytes, boolean first, boolean textSent) throws Exception {
            var result = send(client, bytes);
            assertThat(result.body())
                    .doesNotContain(profile, "b19-private-detail", "event: message_stop", "data: [DONE]");
            assertThat(result.statusCode()).as(result.body()).isEqualTo(first ? 502 : 200);
            if (!first) assertThat(result.body()).contains(this == INVOKE ? "event: error" : "upstream_error");
            assertThat(result.body().contains("fixture-391")).isEqualTo(textSent);
            boolean known = !first && this == INVOKE;
            usage(client, result, true, "UPSTREAM_ERROR", known ? 46L : null, known ? 1L : null);
        }
    }

    private static ObjectNode request(boolean stream) {
        var body = JSON.createObjectNode().put("model", "alias").put("stream", stream);
        body.putArray("messages").addObject().put("role", "user").put("content", PROMPT);
        return body;
    }

    private static JsonNode takeCall(Client client, String profile, String operation) {
        assertThat(client.calls()).hasSize(1);
        var call = client.calls().removeFirst();
        signed(call, "/fixture/model/" + profile.replace(":", "%3A") + "/" + operation);
        assertThat(call.body().has("model")).isFalse();
        assertThat(call.body().has("stream")).isFalse();
        return call.body();
    }

    private static void noOpaqueReasoning(HttpResponse<String> result, String profile) {
        assertThat(result.statusCode()).as(result.body()).isEqualTo(200);
        assertThat(result.body())
                .contains("\"model\":\"alias\"")
                .doesNotContain(
                        profile,
                        SIGNATURE,
                        REDACTED,
                        "REDACTED_FIXTURE_9b2e",
                        "encrypted_content",
                        "thinking_blocks",
                        "event: error",
                        "upstream_error");
    }

    private static void usage(
            Client client, HttpResponse<String> result, boolean stream, String outcome, Long input, Long output)
            throws Exception {
        var id = result.headers().firstValue("x-clever-request-id").orElseThrow();
        var row = StreamUsageAssertions.settled(client.usage(), client.team(), id);
        assertThat(row.alias()).isEqualTo("alias");
        assertThat(row.streaming()).isEqualTo(stream);
        assertThat(row.outcome()).isEqualTo(outcome);
        assertThat(row.inputTokens()).isEqualTo(input);
        assertThat(row.outputTokens()).isEqualTo(output);
        assertThat(row.totalTokens()).isEqualTo(input == null ? null : input + output);
    }

    private static List<JsonNode> events(HttpResponse<String> result) {
        return result.body()
                .lines()
                .filter(line -> line.startsWith("data: ") && !line.equals("data: [DONE]"))
                .map(line -> JSON.readTree(line.substring(6)))
                .toList();
    }

    private static String join(List<JsonNode> parts, String pointer) {
        return parts.stream().map(part -> part.at(pointer).stringValue("")).collect(Collectors.joining());
    }

    private record Frame(String type, ObjectNode body) {
        byte[] encode() throws Exception {
            return BedrockLlmTest.event(type, body.toString());
        }
    }

    private static byte[] encode(List<Frame> frames) throws Exception {
        var result = new ByteArrayOutputStream();
        for (var frame : frames) result.writeBytes(frame.encode());
        return result.toByteArray();
    }

    private static void reasoningReply(Client client, boolean stream) throws Exception {
        client.nextReply()
                .set(
                        stream
                                ? encode(converse(true, ANSWER, 46, 119))
                                : bufferedConverse(true, String.join("", ANSWER), 46, 119));
    }

    private static byte[] bufferedConverse(boolean thinking, String answer, int input, int output) {
        var root = converseUsage(input, output).put("stopReason", "end_turn");
        var blocks = root.putObject("output")
                .putObject("message")
                .put("role", "assistant")
                .putArray("content");
        if (thinking) {
            blocks.addObject()
                    .putObject("reasoningContent")
                    .putObject("reasoningText")
                    .put("text", String.join("", STEPS))
                    .put("signature", SIGNATURE);
            blocks.addObject().putObject("reasoningContent").put("redactedContent", REDACTED);
        }
        blocks.addObject().put("text", answer);
        return JSON.writeValueAsBytes(root);
    }

    private static ObjectNode converseUsage(int input, int output) {
        var body = JSON.createObjectNode();
        body.putObject("usage")
                .put("inputTokens", input)
                .put("outputTokens", output)
                .put("totalTokens", input + output);
        body.putObject("metrics").put("latencyMs", input == 20 ? 5 : 1045);
        return body;
    }

    private static List<Frame> converse(boolean thinking, List<String> text, int input, int output) {
        var frames = new ArrayList<Frame>();
        frames.add(new Frame("messageStart", JSON.createObjectNode().put("role", "assistant")));
        if (thinking) {
            for (var part : STEPS) frames.add(reasoning(0, "text", part));
            frames.add(reasoning(0, "signature", SIGNATURE));
            frames.add(new Frame("contentBlockStop", index(0)));
            frames.add(reasoning(1, "redactedContent", REDACTED));
            frames.add(new Frame("contentBlockStop", index(1)));
        }
        int block = thinking ? 2 : 0;
        for (var part : text) {
            var body = index(block);
            body.putObject("delta").put("text", part);
            frames.add(new Frame("contentBlockDelta", body));
        }
        frames.add(new Frame("contentBlockStop", index(block)));
        frames.add(new Frame("messageStop", JSON.createObjectNode().put("stopReason", "end_turn")));
        frames.add(new Frame("metadata", converseUsage(input, output)));
        return frames;
    }

    private static ObjectNode index(int block) {
        return JSON.createObjectNode().put("contentBlockIndex", block);
    }

    private static Frame reasoning(int block, String field, String text) {
        var body = index(block);
        body.putObject("delta").putObject("reasoningContent").put(field, text);
        return new Frame("contentBlockDelta", body);
    }

    private static ObjectNode message() {
        var root = JSON.createObjectNode()
                .put("type", "message")
                .put("id", "msg_b19")
                .put("model", "claude-haiku-4-5-20251001")
                .put("role", "assistant")
                .putNull("stop_reason");
        root.putArray("content");
        root.putObject("usage").put("input_tokens", 46).put("output_tokens", 1);
        return root;
    }

    private static byte[] bufferedInvoke() {
        var root = message().put("stop_reason", "end_turn");
        root.putObject("usage").put("input_tokens", 46).put("output_tokens", 119);
        var blocks = root.withArrayProperty("content");
        blocks.addObject()
                .put("type", "thinking")
                .put("thinking", String.join("", STEPS))
                .put("signature", SIGNATURE);
        blocks.addObject().put("type", "redacted_thinking").put("data", REDACTED);
        blocks.addObject().put("type", "text").put("text", String.join("", ANSWER));
        return JSON.writeValueAsBytes(root);
    }

    private static List<Frame> invoke(boolean thinking) {
        var frames = new ArrayList<Frame>();
        var start = JSON.createObjectNode().put("type", "message_start");
        start.set("message", message());
        frames.add(chunk(start));
        if (thinking) {
            frames.add(blockStart(
                    0,
                    JSON.createObjectNode()
                            .put("type", "thinking")
                            .put("thinking", "")
                            .put("signature", "")));
            for (var part : STEPS) frames.add(delta(0, "thinking", part));
            frames.add(delta(0, "signature", SIGNATURE));
            frames.add(stop(0));
            frames.add(blockStart(
                    1, JSON.createObjectNode().put("type", "redacted_thinking").put("data", REDACTED)));
            frames.add(stop(1));
        }
        int block = thinking ? 2 : 0;
        frames.add(blockStart(block, JSON.createObjectNode().put("type", "text").put("text", "")));
        for (var part : thinking ? ANSWER : List.of("fixture-391")) frames.add(delta(block, "text", part));
        frames.add(stop(block));
        var finish = JSON.createObjectNode().put("type", "message_delta");
        finish.putObject("delta").put("stop_reason", "end_turn");
        finish.putObject("usage").put("output_tokens", 119);
        frames.add(chunk(finish));
        frames.add(chunk(JSON.createObjectNode().put("type", "message_stop")));
        return frames;
    }

    private static Frame chunk(ObjectNode part) {
        String bytes = Base64.getEncoder().encodeToString(JSON.writeValueAsBytes(part));
        return new Frame("chunk", JSON.createObjectNode().put("bytes", bytes));
    }

    private static Frame blockStart(int index, ObjectNode content) {
        var frame = JSON.createObjectNode().put("type", "content_block_start").put("index", index);
        frame.set("content_block", content);
        return chunk(frame);
    }

    private static Frame delta(int index, String field, String text) {
        var frame = JSON.createObjectNode().put("type", "content_block_delta").put("index", index);
        frame.putObject("delta").put("type", field + "_delta").put(field, text);
        return chunk(frame);
    }

    private static Frame stop(int index) {
        return chunk(JSON.createObjectNode().put("type", "content_block_stop").put("index", index));
    }
}

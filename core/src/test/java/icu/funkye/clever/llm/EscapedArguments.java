package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.GatewayStreamSink;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static icu.funkye.clever.llm.LlmChatGuardrails.Action.BLOCK;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.INPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.OUTPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Mode.ENFORCE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Building blocks of the tests for #458 and #456: a word hidden behind JSON string escapes inside a tool call's
 * arguments.
 *
 * <p>No text here is written with a Java escape for a backslash: the compiler would resolve it before the test
 * runs. Every backslash is built from its character code.
 */
final class EscapedArguments {
    static final String BS = String.valueOf((char) 92);
    static final String WORD = "FORBIDDENWORD";
    static final Map<String, String> STREAM_HEADERS = Map.of("content-type", "text/event-stream");

    private EscapedArguments() {}

    /** A backslash, "u" and four hex digits for every character of the word: six characters per character. */
    static String escaped(String word) {
        var result = new StringBuilder();
        for (char c : word.toCharArray()) result.append(BS).append('u').append(String.format("%04x", (int) c));
        return result.toString();
    }

    /** The wire form of a JSON string value: each backslash and quote inside it is escaped once. */
    static String wire(String value) {
        return value.replace(String.valueOf(BS), String.valueOf(BS) + BS).replace("\"", BS + "\"");
    }

    /** The arguments of one tool call: a JSON document whose "q" holds {@code value}. */
    static String arguments(String value) {
        return "{\"q\":\"" + value + "\"}";
    }

    /** A request: one user message, then one assistant message with the given tool calls. */
    static ObjectNode request(String... arguments) {
        var calls = new StringBuilder();
        for (int i = 0; i < arguments.length; i++) {
            if (i > 0) calls.append(',');
            calls.append("{\"id\":\"c")
                    .append(i)
                    .append("\",\"type\":\"function\",\"function\":{\"name\":\"lookup\",\"arguments\":\"")
                    .append(wire(arguments[i]))
                    .append("\"}}");
        }
        return parse("{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"},"
                + "{\"role\":\"assistant\",\"content\":null,\"tool_calls\":["
                + calls
                + "]}]}");
    }

    /** A request parsed from JSON text without request validation, so shapes the gateway refuses can be inspected. */
    static ObjectNode parse(String json) {
        return OpenAiChatJson.requestObject(json.getBytes(StandardCharsets.UTF_8));
    }

    /** A buffered completion whose message has the given fields, as (name, value) pairs. */
    static GatewayResponse completion(String... fields) {
        var body = OpenAiChatJson.JSON.createObjectNode().put("object", "chat.completion");
        var choice = body.putArray("choices").addObject().put("index", 0).put("finish_reason", "stop");
        var message = choice.putObject("message").put("role", "assistant");
        for (int i = 0; i < fields.length; i += 2) {
            if (fields[i].equals("audio.transcript")) message.putObject("audio").put("transcript", fields[i + 1]);
            else message.put(fields[i], fields[i + 1]);
        }
        return GatewayResponse.json(200, body.toString());
    }

    /** A buffered completion whose single tool call has the given arguments. */
    static GatewayResponse toolCall(String arguments) {
        var body = OpenAiChatJson.JSON.createObjectNode().put("object", "chat.completion");
        body.putArray("choices")
                .addObject()
                .put("index", 0)
                .put("finish_reason", "tool_calls")
                .putObject("message")
                .put("role", "assistant")
                .putNull("content")
                .putArray("tool_calls")
                .addObject()
                .put("id", "call_1")
                .put("type", "function")
                .putObject("function")
                .put("name", "lookup")
                .put("arguments", arguments);
        return GatewayResponse.json(200, body.toString());
    }

    /** A stream frame carrying one arguments delta for the tool call at {@code index}. */
    static byte[] argumentsFrame(int index, String arguments, boolean terminal) {
        var root = OpenAiChatJson.JSON.createObjectNode().put("object", "chat.completion.chunk");
        var choice = root.putArray("choices").addObject().put("index", 0);
        choice.put("finish_reason", terminal ? "tool_calls" : null);
        choice.putObject("delta")
                .putArray("tool_calls")
                .addObject()
                .put("index", index)
                .putObject("function")
                .put("arguments", arguments);
        return OpenAiStreamChunks.frame(OpenAiChatJson.JSON.writeValueAsBytes(root));
    }

    /** A stream delivering the frames, then the end marker. */
    static GatewayResponse stream(byte[]... frames) {
        return GatewayResponse.stream(200, STREAM_HEADERS, out -> {
            for (var frame : frames) out.write(frame);
            out.write(OpenAiStreamChunks.DONE);
        });
    }

    /** A stream delivering the pieces of one tool call's arguments, the last piece closing the call. */
    static GatewayResponse argumentStream(String... pieces) {
        var frames = new byte[pieces.length][];
        for (int i = 0; i < pieces.length; i++) frames[i] = argumentsFrame(0, pieces[i], i == pieces.length - 1);
        return stream(frames);
    }

    static LlmChatGuardrails.Policy enforce(LlmChatGuardrails.Rule... rules) {
        return new LlmChatGuardrails.Policy(ENFORCE, List.of(rules));
    }

    /** An enforcing input rule that blocks one literal word. */
    static LlmChatGuardrails.Policy inputBlocks(String literal) {
        return enforce(new LlmChatGuardrails.Rule(INPUT, BLOCK, literal));
    }

    /** An enforcing output rule that blocks one literal word. */
    static LlmChatGuardrails.Policy outputBlocks(String literal) {
        return enforce(new LlmChatGuardrails.Rule(OUTPUT, BLOCK, literal));
    }

    /** Require that the inspection refuses the content with {@code guardrail_blocked} and without echoing the word. */
    static void assertBlocked(org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> {
            assertThat(failure.status).isEqualTo(422);
            assertThat(failure.code).isEqualTo("guardrail_blocked");
            assertThat(failure.getMessage()).doesNotContain(WORD);
        });
    }

    /** Produce an enforced stream and require that the caller receives only the refusal. */
    static void assertRefused(LlmChatGuardrails.Output inspected) throws Exception {
        var sink = new Sink();
        inspected.response().stream().produce(sink);
        assertThat(sink.frames)
                .singleElement()
                .asString()
                .contains("guardrail_blocked")
                .doesNotContain("tool_calls", WORD, "[DONE]");
    }

    static long deadline() {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    }

    /** A stream consumer that keeps every frame it receives as text. */
    static final class Sink implements GatewayStreamSink {
        final List<String> frames = new ArrayList<>();

        @Override
        public void write(byte[] chunk) {
            frames.add(new String(chunk, StandardCharsets.UTF_8));
        }

        @Override
        public boolean isOpen() {
            return true;
        }
    }
}

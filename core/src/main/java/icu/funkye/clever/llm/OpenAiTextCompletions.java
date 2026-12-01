package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Set;

/** The legacy OpenAI wire format for a single prompt and up to four choices. */
final class OpenAiTextCompletions {
    private static final Set<String> FIELDS = Set.of(
            "model",
            "prompt",
            "max_tokens",
            "temperature",
            "top_p",
            "frequency_penalty",
            "presence_penalty",
            "stop",
            "n",
            "stream",
            "stream_options",
            "echo",
            "suffix",
            "seed",
            "user");
    private static final Set<String> FINISH_REASONS = Set.of("stop", "length", "content_filter");
    private static final int MAX_PROMPT_TOKENS = 8192;
    private static final int MAX_CHOICES = 4;
    private static final byte[] DONE_MARKER = "[DONE]".getBytes(StandardCharsets.US_ASCII);

    record Request(ObjectNode body, int choices, boolean stream, boolean includeUsage) {}

    private OpenAiTextCompletions() {}

    static Request request(byte[] bytes) {
        var body = OpenAiChatJson.requestObject(bytes);
        if (body == null) throw Failure.invalid(null, "Expected a single UTF-8 JSON object.");
        if (!FIELDS.containsAll(body.propertyNames()))
            throw Failure.invalid(null, "Unsupported text completions request field.");
        var model = body.path("model");
        if (!OpenAiChatJson.nonempty(model) || model.textValue().length() > 128)
            throw Failure.invalid("model", "Expected a model alias.");
        var prompt = body.path("prompt");
        if (!prompt.isTextual() && !tokenPrompt(prompt))
            throw Failure.invalid("prompt", "Expected one text prompt or an array of up to 8192 token IDs.");
        integer(body, "max_tokens", 0, Integer.MAX_VALUE);
        integer(body, "n", 1, MAX_CHOICES);
        integer(body, "seed", Long.MIN_VALUE, Long.MAX_VALUE);
        OpenAiChatJson.range(body, "temperature", 0, 2);
        OpenAiChatJson.range(body, "top_p", 0, 1);
        OpenAiChatJson.range(body, "presence_penalty", -2, 2);
        OpenAiChatJson.range(body, "frequency_penalty", -2, 2);
        if (body.has("echo") && !body.get("echo").isBoolean()) throw Failure.invalid("echo", "Expected a boolean.");
        if (body.has("suffix") && !body.get("suffix").isTextual())
            throw Failure.invalid("suffix", "Expected a string.");
        if (body.has("user")
                && (!OpenAiChatJson.nonempty(body.get("user"))
                        || body.get("user").textValue().length() > 128))
            throw Failure.invalid("user", "Expected a nonblank string of up to 128 characters.");
        if (body.has("stop")) OpenAiChatJson.validateStop(body.get("stop"));
        if (body.has("stream") && !body.get("stream").isBoolean())
            throw Failure.invalid("stream", "Expected a boolean.");
        boolean stream = body.path("stream").asBoolean(false);
        var options = body.path("stream_options");
        if (!options.isMissingNode()
                && (!stream
                        || !options.isObject()
                        || options.size() != 1
                        || !options.path("include_usage").isBoolean()))
            throw Failure.invalid("stream_options", "Expected include_usage with streaming enabled.");
        boolean includeUsage = options.path("include_usage").asBoolean(false);
        if (!includeUsage) body.remove("stream_options");
        return new Request(body, body.path("n").asInt(1), stream, includeUsage);
    }

    private static boolean tokenPrompt(JsonNode prompt) {
        if (!prompt.isArray() || prompt.isEmpty() || prompt.size() > MAX_PROMPT_TOKENS) return false;
        for (var token : prompt) if (!OpenAiChatJson.whole(token) || !token.canConvertToInt()) return false;
        return true;
    }

    private static void integer(ObjectNode body, String key, long min, long max) {
        var value = body.get(key);
        if (value != null
                && (!value.isIntegralNumber()
                        || !value.canConvertToLong()
                        || value.longValue() < min
                        || value.longValue() > max))
            throw Failure.invalid(key, "Integer option outside its supported range.");
    }

    static ObjectNode response(byte[] bytes, String alias, Request request) {
        var source = OpenAiChatJson.object(bytes);
        var output = envelope(source, alias);
        var choices = source.get("choices");
        if (choices.size() != request.choices()) throw Failure.provider();
        var ordered = new ObjectNode[request.choices()];
        for (var choice : choices) {
            int position = position(choice, ordered.length);
            if (ordered[position] != null) throw Failure.provider();
            ordered[position] = choice(choice, position, false);
        }
        var result = output.putArray("choices");
        for (var choice : ordered) result.add(choice);
        if (!OpenAiTools.absent(source.path("usage"))) usage(source.get("usage"), output);
        return output;
    }

    private static ObjectNode envelope(ObjectNode source, String alias) {
        if (source == null
                || source.has("error")
                || !OpenAiChatJson.textEquals(source.path("object"), "text_completion")
                || !OpenAiChatJson.nonempty(source.path("id"))
                || !OpenAiChatJson.whole(source.path("created"))
                || !OpenAiChatJson.nonempty(source.path("model"))
                || !source.path("choices").isArray()) throw Failure.provider();
        return OpenAiChatJson.JSON
                .createObjectNode()
                .put("id", source.get("id").textValue())
                .put("object", "text_completion")
                .put("created", source.get("created").longValue())
                .put("model", alias);
    }

    private static int position(JsonNode choice, int choiceCount) {
        var index = choice.path("index");
        if (!OpenAiChatJson.whole(index) || index.longValue() >= choiceCount) throw Failure.provider();
        return index.intValue();
    }

    private static ObjectNode choice(JsonNode source, int position, boolean stream) {
        var text = source.path("text");
        var finish = source.path("finish_reason");
        if (!text.isTextual()
                || !(stream && OpenAiTools.absent(finish)
                        || finish.isTextual() && FINISH_REASONS.contains(finish.textValue()))) throw Failure.provider();
        return OpenAiChatJson.JSON
                .createObjectNode()
                .put("index", position)
                .put("text", text.textValue())
                .putNull("logprobs")
                .put("finish_reason", finish.textValue());
    }

    private static LlmUsageStore.Counts usage(JsonNode source, ObjectNode output) {
        OpenAiChatJson.copyUsage(source, output);
        var counts = OpenAiChatJson.reported(output.get("usage"));
        if (counts.input() > counts.total() || counts.total() - counts.input() != counts.output())
            throw Failure.provider();
        return counts;
    }

    static final class Stream implements OpenAiStreams.CompletionChunks {
        private final String alias;
        private final boolean includeUsage;
        private final LlmUsageAttempt attempt;
        private final int eventLimit;
        private final boolean[] finished;
        private int unfinished;
        private String id;
        private boolean markedContent;
        private volatile LlmUsageStore.Counts counts;

        Stream(String alias, Request spec, LlmUsageAttempt attempt, int eventLimit) {
            this.alias = alias;
            this.includeUsage = spec.includeUsage();
            this.attempt = attempt;
            this.eventLimit = eventLimit;
            this.finished = new boolean[spec.choices()];
            this.unfinished = spec.choices();
        }

        @Override
        public LlmUsageStore.Counts counts() {
            return counts;
        }

        @Override
        public byte[] project(byte[] data) {
            if (Arrays.equals(data, DONE_MARKER)) {
                if (unfinished != 0) throw Failure.provider();
                return OpenAiStreamChunks.DONE;
            }
            var source = OpenAiChatJson.object(data);
            var output = envelope(source, alias);
            String receivedId = source.get("id").textValue();
            if (id != null && !id.equals(receivedId)) throw Failure.provider();
            id = receivedId;
            var choices = source.get("choices");
            var items = output.putArray("choices");
            var reported = source.path("usage");
            boolean hasUsage = !OpenAiTools.absent(reported);
            if (choices.isEmpty() && (unfinished != 0 || !hasUsage)) throw Failure.provider();

            int seen = 0;
            boolean hasContent = false;
            for (var item : choices) {
                int position = position(item, finished.length);
                int bit = 1 << position;
                if (finished[position] || (seen & bit) != 0) throw Failure.provider();
                seen |= bit;
                var normalized = choice(item, position, true);
                items.add(normalized);
                if (!normalized.get("text").textValue().isEmpty()) hasContent = true;
                if (!normalized.get("finish_reason").isNull()) {
                    finished[position] = true;
                    unfinished--;
                }
            }
            if (hasUsage && unfinished == 0) {
                if (counts != null) throw Failure.provider();
                counts = usage(reported, output);
                if (!includeUsage) output.remove("usage");
            } else if (includeUsage) output.putNull("usage");
            if (choices.isEmpty() && !includeUsage) return null;
            var frame = OpenAiStreamChunks.frame(OpenAiChatJson.JSON.writeValueAsBytes(output));
            if (frame.length > eventLimit) throw Failure.provider();
            if (hasContent && !markedContent && attempt != null) {
                markedContent = true;
                attempt.content();
            }
            return frame;
        }
    }
}

package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;

import java.util.Locale;
import java.util.Set;

/** Bounded token approximation. Operation-local state contains counts only, including for Chat SSE. */
final class LlmUsageEstimator {
    private static final int MAX_UNITS = 65_536;
    private static final int MAX_NODES = 4_096;
    private static final int MAX_DEPTH = 32;
    private static final Set<String> MEDIA_BLOCKS =
            Set.of("image", "document", "input_image", "input_file", "input_audio", "output_audio", "audio", "video");
    private final int divisor;
    private final long input;
    private final Meter output = new Meter();

    private LlmUsageEstimator(int divisor, long input) {
        this.divisor = divisor;
        this.input = input;
    }

    private static int chatDivisor(String model, boolean azure) {
        String name = model.substring(model.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        return azure || name.startsWith("gpt-") || name.matches("o[1-9](-.*)?") ? 4 : 3;
    }

    static LlmUsageEstimator chat(JsonNode body, String model, boolean azure) {
        int divisor = chatDivisor(model, azure);
        var prompt = new Meter();
        if (!prompt.add(3 * divisor)) return null;
        for (var message : body.path("messages")) {
            var content = message.path("content");
            if (content.isArray()) {
                if (content.size() > MAX_NODES) return null;
                for (var part : content) if (!OpenAiChatJson.textEquals(part.path("type"), "text")) return null;
            }
            if (!prompt.add(3 * divisor) || !prompt.node(message, 0)) return null;
        }
        for (String key : new String[] {"tools", "response_format", "functions", "function_call"}) {
            var value = body.get(key);
            if (value != null && !prompt.node(value, 0)) return null;
        }
        return new LlmUsageEstimator(divisor, rounded(prompt.units(), divisor));
    }

    static LlmUsageStore.Counts headroom(
            LlmHeadroomTranscript.Wire wire,
            JsonNode request,
            JsonNode response,
            boolean azure,
            boolean needsInput,
            boolean needsOutput) {
        if (wire == LlmHeadroomTranscript.Wire.CHAT) {
            String model = request.path("model").asText("");
            var meter = needsInput ? chat(request, model, azure) : new LlmUsageEstimator(chatDivisor(model, azure), 0);
            if (meter == null) return null;
            if (!needsOutput) return new LlmUsageStore.Counts(meter.input, 0, null, meter.input, null, true);
            for (var choice : response.path("choices")) meter.observe(choice.path("message"));
            return meter.counts();
        }
        var prompt = new Meter();
        if (needsInput) {
            for (String key : new String[] {wire.history, "instructions", "system", "tools"}) {
                var part = request.get(key);
                if (part != null && !prompt.node(part, 0, true)) return null;
            }
        }
        var generated = new Meter();
        if (needsOutput
                && !generated.node(
                        response.path(wire == LlmHeadroomTranscript.Wire.MESSAGES ? "content" : "output"), 0, true))
            return null;
        int divisor = wire == LlmHeadroomTranscript.Wire.RESPONSES ? 4 : 3;
        long input = rounded(prompt.units(), divisor);
        long output = rounded(generated.units(), divisor);
        return new LlmUsageStore.Counts(input, output, null, input + output, null, true);
    }

    static LlmUsageStore.Counts embedding(OpenAiEmbeddings.Request request) {
        if (!request.textInput()) return null;
        var input = request.body().path("input");
        var meter = new Meter();
        if (input.isTextual()) {
            if (!meter.text(input)) return null;
        } else {
            for (var text : input) if (!meter.visit() || !meter.text(text)) return null;
        }
        long tokens = Math.max(1, rounded(meter.units(), 3));
        return new LlmUsageStore.Counts(tokens, 0, null, tokens, null, true);
    }

    void observe(JsonNode message) {
        if (!output.visit()) return;
        if (!output.text(message.path("content"))
                || !output.text(message.path("refusal"))
                || !output.text(message.path("reasoning_content"))) return;
        for (var call : message.path("tool_calls")) {
            if (!output.visit()) return;
            var function = call.path("function");
            var name = function.path("name");
            if (name.isTextual() && !name.textValue().isEmpty() && !output.add(divisor)) return;
            if (!output.text(name) || !output.text(function.path("arguments"))) return;
        }
        var legacy = message.path("function_call");
        if (legacy.isObject()) {
            if (!output.visit()) return;
            var name = legacy.path("name");
            if (name.isTextual() && !name.textValue().isEmpty() && !output.add(divisor)) return;
            if (!output.text(name) || !output.text(legacy.path("arguments"))) return;
        }
    }

    LlmUsageStore.Counts counts() {
        if (output.remaining < 0 || output.units() == 0) return null;
        long generated = rounded(output.units(), divisor);
        return new LlmUsageStore.Counts(input, generated, null, input + generated, null, true);
    }

    private static int rounded(int units, int divisor) {
        return (units + divisor - 1) / divisor;
    }

    private static final class Meter {
        private int remaining = MAX_UNITS;
        private int nodes = MAX_NODES;

        int units() {
            return MAX_UNITS - remaining;
        }

        boolean visit() {
            if (--nodes < 0) remaining = -1;
            return remaining >= 0;
        }

        boolean add(int units) {
            if (units > remaining) remaining = -1;
            else remaining -= units;
            return remaining >= 0;
        }

        boolean text(JsonNode value) {
            return !value.isTextual() || text(value.textValue());
        }

        private boolean text(String value) {
            if (value.length() > remaining) {
                remaining = -1;
                return false;
            }
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                // Per-code-unit weighting stays invariant when the provider splits deltas.
                if (!add(c < 0x80 ? 1 : c < 0x800 ? 2 : 3)) return false;
            }
            return true;
        }

        boolean node(JsonNode value, int depth) {
            return node(value, depth, false);
        }

        private boolean node(JsonNode value, int depth, boolean nativeContent) {
            if (depth > MAX_DEPTH || !visit() || !add(1)) return false;
            if (value.isObject()) {
                // Inline media and references have a different metering contract from text.
                if (nativeContent && MEDIA_BLOCKS.contains(value.path("type").stringValue(""))) return false;
                for (var field : value.properties())
                    if (!text(field.getKey()) || !node(field.getValue(), depth + 1, nativeContent)) return false;
            } else if (value.isArray()) {
                for (var item : value) if (!node(item, depth + 1, nativeContent)) return false;
            } else if (!text(value.asText())) return false;
            return true;
        }
    }
}

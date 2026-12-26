package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;

import static icu.funkye.clever.llm.LlmHeadroomTranscript.Wire;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.whole;

/** One opt-in, buffered CCR turn. Each physical dispatch owns its own usage decision. */
final class LlmHeadroomEstimates {
    private boolean current;
    private boolean any;

    void beginAttempt() {
        current = false;
    }

    // Fill only omissions before the existing wire-specific validators run. Use the actual upstream
    // payload, including any retrieved excerpt and model defaults, never the original client history.
    static byte[] complete(Wire wire, byte[] input, byte[] reply, boolean azure) {
        var turn = LlmUsageAttempt.headroomEstimates();
        if (turn == null) return reply;
        var response = OpenAiChatJson.object(reply);
        if (response == null) throw OpenAiApi.Failure.provider();
        if (!turn.fill(wire, OpenAiChatJson.requestObject(input), response, azure)) return reply;
        return JSON.writeValueAsBytes(response);
    }

    boolean fill(Wire wire, ObjectNode input, ObjectNode response, boolean azure) {
        String in = wire == Wire.CHAT ? "prompt_tokens" : "input_tokens";
        String out = wire == Wire.CHAT ? "completion_tokens" : "output_tokens";
        var raw = response.get("usage");
        ObjectNode usage;
        if (raw == null || raw.isNull()) usage = response.putObject("usage");
        else if (raw instanceof ObjectNode counts) usage = counts;
        else throw OpenAiApi.Failure.provider();
        boolean needsInput = missing(usage, in);
        boolean needsOutput = missing(usage, out);
        boolean needsTotal = wire != Wire.MESSAGES && missing(usage, "total_tokens");
        if (!needsInput && !needsOutput && !needsTotal) return false;
        if (needsInput || needsOutput) {
            // A supplied total with missing components is ambiguous in the presence of reasoning tokens.
            if (usage.has("total_tokens") || input == null) throw OpenAiApi.Failure.provider();
            var estimate = LlmUsageEstimator.headroom(wire, input, response, azure, needsInput, needsOutput);
            if (estimate == null) throw OpenAiApi.Failure.provider();
            if (needsInput) usage.put(in, estimate.input());
            if (needsOutput) usage.put(out, estimate.output());
        }
        if (needsTotal) {
            try {
                usage.put(
                        "total_tokens",
                        Math.addExact(
                                usage.path(in).longValue(), usage.path(out).longValue()));
            } catch (ArithmeticException overflow) {
                throw OpenAiApi.Failure.provider();
            }
        }
        // Summing two reported counters changes the wire payload but not its billing provenance.
        current = needsInput || needsOutput;
        any |= current;
        return true;
    }

    private static boolean missing(JsonNode source, String key) {
        if (!source.has(key)) return true;
        if (!whole(source.get(key))) throw OpenAiApi.Failure.provider();
        return false;
    }

    static LlmUsageStore.Counts metered(LlmUsageStore.Counts counts) {
        var turn = LlmUsageAttempt.headroomEstimates();
        if (turn == null || !turn.current) return counts;
        return new LlmUsageStore.Counts(
                counts.input(), counts.output(), counts.cached(), counts.total(), counts.cacheCreation(), true);
    }

    static ObjectNode forRelay(LlmHeadroomEstimates turn, ObjectNode response) {
        if (turn == null || !turn.current) return response;
        // This is a shallow projection. Do not send synthetic counters to the sidecar as provider reports.
        var visible = JSON.createObjectNode().setAll(response);
        visible.remove("usage");
        return visible;
    }

    boolean estimated() {
        return any;
    }

    static GatewayResponse mark(LlmHeadroomEstimates turn, GatewayResponse response) {
        if (turn == null || !turn.any) return response;
        var headers = new LinkedHashMap<>(response.headers());
        headers.put("x-clever-usage-estimated", "true");
        return response.withHeaders(headers);
    }
}

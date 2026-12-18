package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Legacy {@code functions} / {@code function_call} compatibility boundaries: the deprecated
 * function-calling wire is incompatible with Chat audio output and disqualifies a request from
 * headroom (CCR) retrieval, while ordinary audio, explicit null legacy fields and modern tooling
 * remain unaffected.
 */
class OpenAiLegacyCompatibilityTest {

    private static ObjectNode baseRequest() {
        var body = JSON.createObjectNode();
        body.put("model", "gpt-test");
        body.putArray("messages").addObject().put("role", "user").put("content", "hello");
        return body;
    }

    private static ObjectNode withFunctions(ObjectNode body) {
        body.putArray("functions")
                .addObject()
                .put("name", "lookup")
                .putObject("parameters")
                .put("type", "object");
        return body;
    }

    private static ObjectNode withAudio(ObjectNode body, String format) {
        body.putArray("modalities").add("text").add("audio");
        body.putObject("audio").put("voice", "alloy").put("format", format);
        return body;
    }

    private static void assertRequestRejected(ObjectNode body) {
        assertThatThrownBy(() -> OpenAiChatJson.request(JSON.writeValueAsBytes(body)))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                        .isEqualTo(400));
    }

    @Test
    void rejectsLegacyFunctionsWithAudioOutput() {
        // Omitted function_call.
        assertRequestRejected(withFunctions(withAudio(baseRequest(), "wav")));

        // Streamed pcm16 audio.
        var streamed = withFunctions(withAudio(baseRequest(), "pcm16"));
        streamed.put("stream", true);
        assertRequestRejected(streamed);

        // Explicit legacy function_call.
        var explicit = withFunctions(withAudio(baseRequest(), "wav"));
        explicit.put("function_call", "auto");
        assertRequestRejected(explicit);
    }

    @Test
    void rejectsLegacyFunctionCallInAudioValidation() {
        var body = withAudio(baseRequest(), "wav");
        body.put("function_call", "auto");
        assertThatThrownBy(() -> OpenAiChatAudio.validateRequest(body))
                .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                        .isEqualTo(400));
    }

    @Test
    void legacyFunctionsMakeChatRequestIneligibleForHeadroom() {
        var parsed = OpenAiChatJson.request(JSON.writeValueAsBytes(withFunctions(baseRequest())));
        // CCR retrieval tool injection would mix a modern tool with the legacy functions wire.
        assertThat(LlmHeadroomTurn.eligible(parsed, LlmHeadroomTranscript.Wire.CHAT))
                .isFalse();
    }

    @Test
    void preservesOrdinaryAudioNullLegacyAndModernEligibility() {
        // Ordinary audio Chat remains valid.
        var parsedAudio = OpenAiChatJson.request(JSON.writeValueAsBytes(withAudio(baseRequest(), "wav")));
        assertThat(parsedAudio.path("audio").path("format").asText()).isEqualTo("wav");

        // Explicitly null legacy options are dropped and remain valid.
        var nulled = baseRequest();
        nulled.putNull("functions");
        nulled.putNull("function_call");
        var parsedNulled = OpenAiChatJson.request(JSON.writeValueAsBytes(nulled));
        assertThat(parsedNulled.has("functions")).isFalse();
        assertThat(parsedNulled.has("function_call")).isFalse();

        // Plain text Chat and eligible modern tools remain eligible for CHAT.
        var plain = baseRequest();
        assertThat(LlmHeadroomTurn.eligible(plain, LlmHeadroomTranscript.Wire.CHAT))
                .isTrue();

        var modern = baseRequest();
        modern.putArray("tools")
                .addObject()
                .put("type", "function")
                .putObject("function")
                .put("name", "lookup")
                .putObject("parameters")
                .put("type", "object");
        assertThat(LlmHeadroomTurn.eligible(modern, LlmHeadroomTranscript.Wire.CHAT))
                .isTrue();

        // Wire.MESSAGES and Wire.RESPONSES eligibility logic is unchanged for a plain body.
        assertThat(LlmHeadroomTurn.eligible(plain.deepCopy(), LlmHeadroomTranscript.Wire.MESSAGES))
                .isTrue();
        assertThat(LlmHeadroomTurn.eligible(plain.deepCopy(), LlmHeadroomTranscript.Wire.RESPONSES))
                .isTrue();
    }
}

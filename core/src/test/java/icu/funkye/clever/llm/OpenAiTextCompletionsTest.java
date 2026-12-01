package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiTextCompletionsTest {
    @Test
    void rejectsOutOfRangeExactDecimalAndMalformedTokenPrompts() {
        for (String json : new String[] {
            """
            {"model":"alias","prompt":"one","top_p":1.000000000000000000000001}
            """,
            """
            {"model":"alias","prompt":[0,2147483648]}
            """,
            """
            {"model":"alias","prompt":[0,1.0]}
            """,
            """
            {"model":"alias","prompt":"one","stream_options":{"include_usage":true}}
            """
        }) {
            assertThatThrownBy(() -> OpenAiTextCompletions.request(bytes(json))).isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    @Test
    void requiresEveryStreamChoiceToFinishAndRejectsDuplicatePositions() {
        var spec = OpenAiTextCompletions.request(
                bytes("""
                {"model":"alias","prompt":"one","n":2,"stream":true}
                """));
        var stream = new OpenAiTextCompletions.Stream("alias", spec, null, 4096);
        assertThat(stream.project(event(
                        """
                [{"index":1,"text":"prefix","finish_reason":"stop"}]
                """)))
                .isNotNull();
        assertThatThrownBy(() -> stream.project(bytes("[DONE]"))).isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() ->
                        stream.project(event("""
                [{"index":1,"text":"repeated"}]
                """)))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThat(stream.project(event(
                        """
                [{"index":0,"text":"","finish_reason":"length"}]
                """)))
                .isNotNull();
        assertThat(stream.project(bytes("[DONE]"))).isSameAs(OpenAiStreamChunks.DONE);
    }

    private static byte[] event(String choices) {
        return bytes(
                """
                {"object":"text_completion","created":1,"id":"id","model":"upstream","choices":%s}
                """
                        .formatted(choices));
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}

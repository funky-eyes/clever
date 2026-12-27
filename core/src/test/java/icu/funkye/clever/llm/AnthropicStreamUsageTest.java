package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AnthropicStreamUsageTest {
    private static final String STOP = "{\"type\":\"message_stop\"}";
    private static final String COUNTS =
            """
        {"input_tokens":5,"output_tokens":3,"cache_read_input_tokens":2,"cache_creation_input_tokens":4}
        """;
    private static final String TYPED = "\"type\":\"message\",";

    private static String start(String fields) {
        return """
            {"type":"message_start","message":{%s"id":"msg_12","model":"private",
            "role":"assistant","content":[],"stop_reason":null}}
            """
                .formatted(fields);
    }

    private static String delta(String usage) {
        return """
            {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":%s}
            """
                .formatted(usage);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aCompleteLateReportIsEnoughForTypedAndRelayStarts(boolean nativeOutput) {
        for (String metadata : List.of(TYPED, "")) {
            var stream = new Stream(nativeOutput);
            var header = stream.next(start(metadata));
            assertThat(header).contains("\"model\":\"public\"").doesNotContain("private", "usage");
            if (nativeOutput) assertThat(header).contains("\"type\":\"message\"");
            assertThat(stream.counts()).isNull();
            stream.next(delta(COUNTS));
            assertThat(stream.counts()).isEqualTo(new LlmUsageStore.Counts(11, 3, 2L, 14, 4L));
            assertThat(stream.done()).isFalse();
            String last = stream.next(STOP);
            if (nativeOutput) assertThat(last).contains("event: message_stop");
            else assertThat(last).contains("\"total_tokens\":14", "\"cached_tokens\":2", "\"cache_write_tokens\":4");
            assertThat(stream.done()).isTrue();
            assertThatThrownBy(() -> stream.next(STOP)).isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void inputAndCacheSnapshotsDoNotAddOrRegressAndOnlyNativeOutputHasAnInitialFloor(boolean nativeOutput) {
        var stream = new Stream(nativeOutput);
        stream.next(start(TYPED + "\"usage\":" + COUNTS + ","));
        var frame = stream.next(
                delta(
                        """
            {"input_tokens":1,"output_tokens":0,"cache_read_input_tokens":2,"cache_creation_input_tokens":5}
            """));
        long output = nativeOutput ? 3 : 0;
        assertThat(stream.counts()).isEqualTo(new LlmUsageStore.Counts(12, output, 2L, 12 + output, 5L));
        if (nativeOutput) assertThat(frame).contains("\"input_tokens\":1", "\"output_tokens\":0");
        String last = stream.next(STOP);
        if (!nativeOutput) assertThat(last).contains("\"total_tokens\":12", "\"completion_tokens\":0");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsBadStartsAndRequiresAFullReportWhenTheStartOmittedUsage(boolean nativeOutput) {
        for (String fields : List.of(
                "\"type\":null,",
                "\"type\":\"error\",",
                TYPED + "\"usage\":null,",
                TYPED + "\"usage\":{},",
                TYPED + "\"usage\":{\"input_tokens\":1},",
                TYPED + "\"usage\":{\"output_tokens\":1},")) {
            var stream = new Stream(nativeOutput);
            assertThatThrownBy(() -> stream.next(start(fields))).isInstanceOf(OpenAiApi.Failure.class);
            assertThat(stream.counts()).isNull();
        }
        for (String malformed : List.of(
                "null",
                "[]",
                "{}",
                "{\"output_tokens\":0}",
                "{\"input_tokens\":2}",
                "{\"input_tokens\":0,\"output_tokens\":null}",
                "{\"input_tokens\":0,\"output_tokens\":\"0\"}",
                "{\"input_tokens\":2,\"output_tokens\":-1}",
                "{\"input_tokens\":null,\"output_tokens\":1}",
                "{\"input_tokens\":1.5,\"output_tokens\":1}",
                "{\"input_tokens\":1,\"output_tokens\":9223372036854775808}",
                "{\"input_tokens\":9223372036854775807,\"output_tokens\":1}",
                "{\"input_tokens\":1,\"output_tokens\":1,\"cache_read_input_tokens\":-1}",
                "{\"input_tokens\":1,\"output_tokens\":1,\"cache_creation_input_tokens\":false}")) {
            var stream = new Stream(nativeOutput);
            stream.next(start(TYPED));
            assertThatThrownBy(() -> stream.next(delta(malformed))).isInstanceOf(OpenAiApi.Failure.class);
            assertThat(stream.counts()).isNull();
            assertThat(stream.done()).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anEarlierTotalCannotHideALaterMalformedFieldAndOnlyOneFinishIsAccepted(boolean nativeOutput) {
        for (String invalid : List.of(
                "{\"output_tokens\":-1}",
                "{\"output_tokens\":1,\"input_tokens\":-1}",
                "{\"output_tokens\":1,\"cache_read_input_tokens\":\"0\"}",
                "{\"output_tokens\":1,\"cache_creation_input_tokens\":-1}")) {
            var stream = new Stream(nativeOutput);
            stream.next(start(TYPED + "\"usage\":" + COUNTS + ","));
            var initial = stream.counts();
            assertThatThrownBy(() -> stream.next(delta(invalid))).isInstanceOf(OpenAiApi.Failure.class);
            assertThat(stream.counts()).isEqualTo(initial);
        }
        var stream = new Stream(nativeOutput);
        stream.next(start(""));
        assertThatThrownBy(() -> stream.next(start(""))).isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() -> stream.next(STOP)).isInstanceOf(OpenAiApi.Failure.class);
        stream.next(delta("{\"input_tokens\":0,\"output_tokens\":0,\"cache_read_input_tokens\":null}"));
        assertThat(stream.counts()).isEqualTo(new LlmUsageStore.Counts(0, 0, null, 0));
        assertThatThrownBy(() -> stream.next(delta(COUNTS))).isInstanceOf(OpenAiApi.Failure.class);
        assertThat(stream.counts()).isEqualTo(new LlmUsageStore.Counts(0, 0, null, 0));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void validatesTheEnvelopeBeforeAcceptingDelayedUsage(boolean nativeOutput) {
        for (String event : List.of(
                "false",
                "{}",
                "{\"type\":\"other\"}",
                "{\"type\":\"message_start\",\"message\":null}",
                start("").replace("\"assistant\"", "\"user\""),
                start("").replace("\"stop_reason\":null", "\"stop_reason\":\"end_turn\""),
                start(TYPED).replace("\"stop_reason\":null", "\"stop_reason\":\"end_turn\""),
                start(TYPED).replace(",\"stop_reason\":null", ""),
                start("").replace("\"content\":[]", "\"content\":{}"),
                start("").replace("\"content\":[]", "\"content\":[{}]"),
                start("").replace("\"msg_12\"", "\"\""),
                start("").replace("\"private\"", "42"))) {
            var stream = new Stream(nativeOutput);
            assertThatThrownBy(() -> stream.next(event)).isInstanceOf(OpenAiApi.Failure.class);
            assertThat(stream.counts()).isNull();
        }
        var stream = new Stream(nativeOutput);
        stream.next(start(""));
        stream.next(
                "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"data\"}}");
        assertThatThrownBy(() -> stream.next(delta(COUNTS))).isInstanceOf(OpenAiApi.Failure.class);
        assertThat(stream.counts()).isNull();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void mixedErrorsCannotReleaseContentOrCreditAndDoNotEraseEarlierReports(boolean nativeOutput) {
        String initial = start(TYPED + "\"usage\":" + COUNTS + ",");
        String report = delta("{\"output_tokens\":6}");
        for (String error : List.of("{\"message\":\"private-error\"}", "\"private-error\"", "false")) {
            var stream = new Stream(nativeOutput);
            String extra = "{\"error\":" + error + ",";
            assertThatThrownBy(() -> stream.next(extra + initial.substring(1))).isInstanceOf(OpenAiApi.Failure.class);
            assertThat(stream.counts()).isNull();

            stream.next("{\"error\":null," + initial.substring(1));
            var first = stream.counts();
            assertThatThrownBy(() -> stream.next(extra + report.substring(1))).isInstanceOf(OpenAiApi.Failure.class);
            assertThat(stream.counts()).isEqualTo(first);
            stream.next("{\"error\":null," + report.substring(1));
            assertThatThrownBy(() -> stream.next(extra + STOP.substring(1))).isInstanceOf(OpenAiApi.Failure.class);
            assertThat(stream.counts()).isEqualTo(new LlmUsageStore.Counts(11, 6, 2L, 17, 4L));
            assertThat(stream.done()).isFalse();
            stream.next("{\"error\":null," + STOP.substring(1));
            assertThat(stream.done()).isTrue();
        }
    }

    @Test
    void theChatBridgeRejectsErrorsNestedInAnOtherwiseCompleteMessageStart() {
        String report = "\"usage\":" + COUNTS + ",";
        for (String error : List.of("false", "\"private\"", "{\"message\":\"private\"}")) {
            var stream = new Stream(false);
            assertThatThrownBy(() -> stream.next(start(TYPED + report + "\"error\":" + error + ",")))
                    .isInstanceOf(OpenAiApi.Failure.class);
            assertThat(stream.counts()).isNull();
            assertThat(stream.done()).isFalse();
            assertThat(stream.next(start(TYPED + report + "\"error\":null,")))
                    .contains("assistant")
                    .doesNotContain("private");
        }
    }

    @Test
    void missingTypeIsOnlyRepairedOnAStreamStartWithoutUsage() {
        var message = OpenAiChatJson.object(start("").getBytes(StandardCharsets.UTF_8))
                .path("message");
        assertThatThrownBy(() -> AnthropicMessages.message(message, "public")).isInstanceOf(OpenAiApi.Failure.class);
        for (boolean nativeOutput : List.of(true, false)) {
            var stream = new Stream(nativeOutput);
            assertThatThrownBy(() -> stream.next(start("\"usage\":" + COUNTS + ",")))
                    .isInstanceOf(OpenAiApi.Failure.class);
            assertThatThrownBy(() -> stream.next(start("").replace(",\"stop_reason\":null", "")))
                    .isInstanceOf(OpenAiApi.Failure.class);
            assertThatThrownBy(() -> stream.next("{\"type\":\"message_start\",\"message\":42}"))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    private static final class Stream {
        private final AnthropicMessageEvents messages;
        private final AnthropicEvents chat;

        Stream(boolean nativeOutput) {
            messages = nativeOutput ? new AnthropicMessageEvents("public", Set.of(), null, false) : null;
            chat = nativeOutput ? null : new AnthropicEvents(new OpenAiStreamChunks("public", true));
        }

        String next(String value) {
            byte[] body = value.getBytes(StandardCharsets.UTF_8);
            return new String(messages == null ? chat.project(body) : messages.project(body), StandardCharsets.UTF_8);
        }

        boolean done() {
            return messages == null ? chat.donePending() : messages.terminal() == SUCCESS;
        }

        LlmUsageStore.Counts counts() {
            return messages == null ? chat.counts() : messages.counts();
        }
    }
}

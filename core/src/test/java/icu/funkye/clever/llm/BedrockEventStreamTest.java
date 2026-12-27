package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.ByteBuffer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BedrockEventStreamTest {
    @ParameterizedTest
    @ValueSource(strings = {"{\"message\":\"private-provider-error\"}", "false", "0", "[]", "\"\""})
    void successfulFrameHeadersCannotOverrideANonNullError(String error) throws Exception {
        var frame = BedrockLlmTest.event("messageStart", "{\"role\":\"assistant\",\"error\":" + error + "}");
        rejected(frame);
    }

    @Test
    void acceptsAnAbsentOrNullEnvelopeErrorAndPreservesNestedValuesAcrossEveryByteBoundary() throws Exception {
        for (var suffix : new String[] {"", ",\"error\":null"}) {
            var frame = BedrockLlmTest.event(
                    "metadata", "{\"usage\":{\"totalTokens\":1},\"metrics\":{\"error\":\"nested\"}" + suffix + "}");
            var decoded = BedrockEventStream.event(assembled(frame));
            assertThat(decoded.type()).isEqualTo("metadata");
            assertThat(decoded.body().at("/metrics/error").textValue()).isEqualTo("nested");
            assertThat(decoded.body().at("/usage/totalTokens").intValue()).isEqualTo(1);
            assertThat(decoded.body().has("error")).isEqualTo(!suffix.isEmpty());
        }
    }

    @Test
    void rejectsInvalidJsonShapeAndExceptionHeadersRegardlessOfSuccessFields() throws Exception {
        rejected(BedrockLlmTest.exception("modelStreamErrorException", "{\"bytes\":\"e30=\"}"));
        for (var invalid : new String[] {"[]", "null", "{} {}", "{\"error\":null,\"error\":null}"})
            rejected(BedrockLlmTest.event("chunk", invalid));
    }

    private static void rejected(byte[] frame) {
        var assembled = assembled(frame);
        var failure = assertThrows(OpenAiApi.Failure.class, () -> BedrockEventStream.event(assembled));
        assertThat(failure.status).isEqualTo(502);
        assertThat(failure).hasNoCause().hasMessageNotContaining("private-provider-error");
    }

    private static byte[] assembled(byte[] frame) {
        var decoder = new BedrockEventStream(frame.length);
        for (int offset = 0; offset < frame.length - 1; offset++) {
            assertThat(decoder.next(ByteBuffer.wrap(frame, offset, 1))).isNull();
            assertThat(decoder.ended()).isFalse();
        }
        var result = decoder.next(ByteBuffer.wrap(frame, frame.length - 1, 1));
        assertThat(decoder.ended()).isTrue();
        assertThat(result).containsExactly(frame);
        return result;
    }
}

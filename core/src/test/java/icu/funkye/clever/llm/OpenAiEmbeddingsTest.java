package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiEmbeddingsTest {
    @Test
    void acceptsAllFourInputShapesAndChecksTheirBounds() {
        assertThat(input("\"文字\"").count()).isOne();
        assertThat(input("[\"one\",\"two\"]").count()).isEqualTo(2);
        assertThat(input("[1,0,2147483647]").count()).isOne();
        assertThat(input("[[1],[2,3]]").count()).isEqualTo(2);
        assertThat(input("[" + "0,".repeat(8191) + "0]").count()).isOne();
        assertThat(input("[" + "\"x\",".repeat(2047) + "\"x\"]").count()).isEqualTo(2048);

        for (var bad : new String[] {
            "[]",
            "\" \"",
            "true",
            "null",
            "[1,2.5]",
            "[1,-1]",
            "[2147483648]",
            "[\"a\",1]",
            "[[1],2]",
            "[[]]",
            "[\"ok\",\"\"]",
            "[" + "0,".repeat(8192) + "0]",
            "[" + "\"x\",".repeat(2048) + "\"x\"]"
        }) {
            assertThatThrownBy(() -> input(bad)).isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    @Test
    void validatesRequestShapeAndReturnsOrderedVectorsWithThePublicAlias() {
        var request = OpenAiEmbeddings.request(
                bytes(
                        """
                {"model":"public","input":["a","b"],"dimensions":2,"encoding_format":"float"}
                """));
        var result = OpenAiEmbeddings.response(
                bytes(
                        """
                {"object":"list","model":"private","data":[
                  {"object":"embedding","index":1,"embedding":[3,4],"extra":"private"},
                  {"object":"embedding","index":0,"embedding":[1,2]}],
                 "usage":{"prompt_tokens":6,"total_tokens":6,"vendor_field":1},"extra":"private"}
                """),
                "public",
                request);
        assertThat(result.path("model").asText()).isEqualTo("public");
        assertThat(result.path("data").get(0).path("embedding").get(0).intValue())
                .isOne();
        assertThat(result.path("data").get(1).path("index").intValue()).isOne();
        assertThat(result.path("usage").size()).isEqualTo(2);
        assertThat(result.toString()).doesNotContain("private", "vendor_field");

        for (var suffix : new String[] {
            "\"dimensions\":0",
            "\"dimensions\":8193",
            "\"dimensions\":2.0",
            "\"dimensions\":\"2\"",
            "\"encoding_format\":null",
            "\"encoding_format\":\"unknown\"",
            "\"user\":123",
            "\"input\":\"duplicate\"",
            "\"stream\":true"
        }) {
            assertThatThrownBy(() ->
                            OpenAiEmbeddings.request(bytes("{\"model\":\"public\",\"input\":\"x\"," + suffix + "}")))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    @Test
    void rejectsMalformedFloatAndBinaryVectors() {
        var base64 = OpenAiEmbeddings.request(
                bytes(
                        """
                {"model":"public","input":"a","encoding_format":"base64","dimensions":1}
                """));
        var floats = input("\"test\"");
        assertThat(vector("\"AACAPw==\"", base64)
                        .path("data")
                        .get(0)
                        .path("embedding")
                        .asText())
                .isEqualTo("AACAPw==");
        for (var bad : new String[] {"\"bad!\"", "\"AA==\"", "\"AADAfw==\"", "\"AACAfw==\"", "[1.0]"})
            assertThatThrownBy(() -> vector(bad, base64)).isInstanceOf(OpenAiApi.Failure.class);
        for (var bad :
                new String[] {"[]", "[\"1\"]", "[true]", "[3.5e38]", "\"AACAPw==\"", "[" + "0,".repeat(8192) + "0]"})
            assertThatThrownBy(() -> vector(bad, floats)).isInstanceOf(OpenAiApi.Failure.class);

        var badResponse =
                """
                {"object":"list","model":"private","data":[
                  {"object":"embedding","index":0,"embedding":[1]},
                  {"object":"embedding","index":0,"embedding":[2]}]}
                """;
        assertThatThrownBy(() -> OpenAiEmbeddings.response(bytes(badResponse), "public", input("[\"a\",\"b\"]")))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void rejectsLoneSurrogateEscapesInInputBatchUserAndModel() {
        String high = "\\ud83d";
        String low = "\\udde80";
        for (var bad : new String[] {
            "\"" + high + "\"", "\"" + low + "\"", "[\"ok\",\"" + low + "\"]", "[\"" + high + "\",\"ok\"]"
        }) assertThatThrownBy(() -> input(bad)).as(bad).isInstanceOf(OpenAiApi.Failure.class);
        for (var suffix : new String[] {"\"user\":\"" + high + "\"", "\"user\":\"" + low + "\""}) {
            assertThatThrownBy(() ->
                            OpenAiEmbeddings.request(bytes("{\"model\":\"public\",\"input\":\"x\"," + suffix + "}")))
                    .as(suffix)
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
        for (var model : new String[] {high, low}) {
            assertThatThrownBy(() -> OpenAiEmbeddings.request(bytes("{\"model\":\"" + model + "\",\"input\":\"x\"}")))
                    .as(model)
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
        assertThat(input("\"" + high + low + "\"").count()).isOne();
        assertThat(input("[\"" + high + low + "\",\"文字\"]").count()).isEqualTo(2);
        assertThat(input("\"文字📚\"").count()).isOne();
        OpenAiEmbeddings.request(bytes("{\"model\":\"public\",\"input\":\"x\",\"user\":\"" + high + low + "文字\"}"));
    }

    private static tools.jackson.databind.JsonNode vector(String vector, OpenAiEmbeddings.Request request) {
        return OpenAiEmbeddings.response(
                bytes(
                        """
                {"object":"list","model":"private","data":[{"object":"embedding","index":0,"embedding":%s}]}
                """
                                .formatted(vector)),
                "public",
                request);
    }

    private static OpenAiEmbeddings.Request input(String json) {
        return OpenAiEmbeddings.request(bytes("{\"model\":\"public\",\"input\":" + json + "}"));
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}

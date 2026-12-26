package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiEmbeddingsTest {
    @Test
    void selectsTheRequestedCohereWireEncodingAndChecksNativeBase64() {
        var text = "{\"model\":\"public\",\"input\":\"x\",\"dimensions\":2,";
        for (String suffix : new String[] {
            "\"encoding_format\":\"base64\"",
            "\"embedding_types\":[\"base64\"]",
            "\"encoding_format\":\"base64\",\"embedding_types\":[\"base64\"]"
        }) {
            var request = OpenAiEmbeddings.request(bytes(text + suffix + "}"));
            assertThat(request.base64()).isTrue();
            var wire = AzureCohere.embeddingsRequest(request, "deployment");
            assertThat(wire.path("embedding_types").toString()).isEqualTo("[\"base64\"]");
            assertThat(wire.has("encoding_format")).isFalse();
            String nativeBody =
                    """
                {"embeddings":{"base64":["AAAAPwAAwL8="]},"meta":{"billed_units":{"input_tokens":2}}}
                """;
            var result = AzureCohere.embeddingsResponse(bytes(nativeBody), "public", request);
            assertThat(result.body().at("/data/0/embedding").asText()).isEqualTo("AAAAPwAAwL8=");
            assertThat(result.counts().input()).isEqualTo(2);
            for (String vectors : new String[] {
                "\"float\":[[0.5,-1.5]]",
                "\"base64\":[]",
                "\"base64\":[[0.5,-1.5]]",
                "\"base64\":[\"invalid!!!\"]",
                "\"base64\":[\"AACAPw==\"]",
                "\"base64\":[\"AADAfwAAwL8=\"]"
            }) {
                assertThatThrownBy(() -> AzureCohere.embeddingsResponse(
                                bytes("{\"embeddings\":{" + vectors + "}}"), "public", request))
                        .as(vectors)
                        .isInstanceOf(OpenAiApi.Failure.class);
            }
        }
        for (String suffix : new String[] {
            "\"embedding_types\":[\"float\"]", "\"encoding_format\":\"float\",\"embedding_types\":[\"float\"]"
        }) {
            var request = OpenAiEmbeddings.request(bytes(text + suffix + "}"));
            assertThat(request.base64()).isFalse();
            assertThat(AzureCohere.embeddingsRequest(request, "deployment")
                            .at("/embedding_types/0")
                            .asText())
                    .isEqualTo("float");
        }
        for (String suffix : new String[] {
            "\"embedding_types\":null",
            "\"embedding_types\":false",
            "\"embedding_types\":[]",
            "\"embedding_types\":[\"float\",\"float\"]",
            "\"embedding_types\":[\"base64\",\"float\"]",
            "\"embedding_types\":[5]",
            "\"embedding_types\":[\"int8\"]",
            "\"embedding_types\":\"float\"",
            "\"encoding_format\":\"base64\",\"embedding_types\":[\"float\"]",
            "\"encoding_format\":\"float\",\"embedding_types\":[\"base64\"]"
        }) {
            assertThatThrownBy(() -> OpenAiEmbeddings.request(bytes(text + suffix + "}")))
                    .as(suffix)
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    @Test
    void rejectsAzureCohereErrorsBeforeConvertingVectors() {
        var request = input("\"text\"");
        checkNativeEnvelope(
                """
                {"embeddings":{"float":[[0.5,-1.5]]}}
                """,
                body -> AzureCohere.embeddingsResponse(body, "alias", request).body());
    }

    @Test
    void rejectsVertexErrorsBeforeConvertingVectors() {
        var request = input("\"text\"");
        var vertex = new VertexLlm();
        checkNativeEnvelope(
                """
                {"predictions":[{"embeddings":{"values":[0.5,-1.5],"statistics":{"token_count":2}}}]}
                """,
                body -> vertex.embeddingsResponse(body, request, "gemini-embedding-001"));
    }

    @Test
    void rejectsBedrockErrorsBeforeConvertingVectors() {
        var request = OpenAiEmbeddings.request(
                bytes("""
                {"model":"alias","input":"text","dimensions":256}
                """));
        var bedrock = new BedrockLlm();
        String row = "0.5,".repeat(255) + "0.5";
        checkNativeEnvelope(
                "{\"embedding\":[" + row + "],\"inputTextTokenCount\":7}",
                body -> bedrock.embeddingsResponse(body, request, "amazon.titan-embed-text-v2:0"));
        checkNativeEnvelope(
                "{\"embeddings\":{\"float\":[[" + row + "]]}}",
                body -> bedrock.embeddingsResponse(body, request, "cohere.embed-v4:0"));
    }

    private static void checkNativeEnvelope(
            String valid, java.util.function.Function<byte[], tools.jackson.databind.node.ObjectNode> decode) {
        assertThat(decode.apply(bytes(valid)).at("/data/0/embedding/0").doubleValue())
                .isEqualTo(0.5);
        for (String error : new String[] {"{\"message\":\"private-native-error\"}", "null"}) {
            var mixed = "{\"error\":" + error + "," + valid.strip().substring(1);
            assertThatThrownBy(() -> decode.apply(bytes(mixed)))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> {
                        assertThat(failure.status).isEqualTo(502);
                        assertThat(failure.getMessage()).doesNotContain("private-native-error");
                    });
        }
        assertThatThrownBy(() -> decode.apply(bytes("[]"))).isInstanceOf(OpenAiApi.Failure.class);
    }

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

    @Test
    void acceptsOnlyConsistentInputOnlyUsageAliases() {
        var request = input("\"text\"");
        String response =
                """
                {"object":"list","model":"private","data":[{"object":"embedding","index":0,"embedding":[1,2]}],"usage":%s}
                """;
        for (var accepted : new String[] {
            "{\"prompt_tokens\":6,\"total_tokens\":6}",
            "{\"prompt_tokens\":6,\"total_tokens\":6,\"input_tokens\":6}",
            "{\"prompt_tokens\":6,\"total_tokens\":6,\"completion_tokens\":0,\"output_tokens\":0}",
            "{\"prompt_tokens\":6,\"total_tokens\":6,\"input_tokens\":6,\"completion_tokens\":0,\"output_tokens\":0}",
            "{\"prompt_tokens\":6,\"total_tokens\":6,\"vendor_field\":\"private\"}"
        }) {
            var result = OpenAiEmbeddings.response(bytes(response.formatted(accepted)), "public", request);
            assertThat(result.path("usage").size()).as(accepted).isEqualTo(2);
            assertThat(result.path("usage").path("prompt_tokens").intValue()).isEqualTo(6);
            assertThat(result.path("usage").path("total_tokens").intValue()).isEqualTo(6);
            assertThat(result.toString()).as(accepted).doesNotContain("vendor_field", "private");
        }
        for (var rejected : new String[] {
            "{\"total_tokens\":6,\"input_tokens\":6}",
            "{\"prompt_tokens\":6,\"input_tokens\":6}",
            "{\"prompt_tokens\":6,\"total_tokens\":7}",
            "{\"prompt_tokens\":-1,\"total_tokens\":-1}",
            "{\"prompt_tokens\":6,\"total_tokens\":6.0}",
            "{\"prompt_tokens\":6,\"total_tokens\":6,\"input_tokens\":5}",
            "{\"prompt_tokens\":6,\"total_tokens\":6,\"input_tokens\":\"6\"}",
            "{\"prompt_tokens\":6,\"total_tokens\":6,\"input_tokens\":null}",
            "{\"prompt_tokens\":6,\"total_tokens\":6,\"input_tokens\":-6}",
            "{\"prompt_tokens\":6,\"total_tokens\":6,\"input_tokens\":6.0}",
            "{\"prompt_tokens\":6,\"total_tokens\":6,\"input_tokens\":9223372036854775808}",
            "{\"prompt_tokens\":6,\"total_tokens\":6,\"completion_tokens\":1}",
            "{\"prompt_tokens\":6,\"total_tokens\":6,\"output_tokens\":1}",
            "{\"prompt_tokens\":6,\"total_tokens\":6,\"completion_tokens\":\"0\"}",
            "{\"prompt_tokens\":6,\"total_tokens\":6,\"output_tokens\":null}",
            "{\"prompt_tokens\":6,\"total_tokens\":6,\"completion_tokens\":-1}",
            "{\"prompt_tokens\":6,\"total_tokens\":6,\"output_tokens\":0.5}",
            "{\"prompt_tokens\":6,\"total_tokens\":6,\"completion_tokens\":9223372036854775808}"
        }) {
            assertThatThrownBy(() -> OpenAiEmbeddings.response(bytes(response.formatted(rejected)), "public", request))
                    .as(rejected)
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    @Test
    void rejectsTopLevelErrorMixedWithAValidResponse() {
        var request = input("\"text\"");
        String response =
                """
                {"error":%s,"object":"list","model":"private","data":[{"object":"embedding","index":0,"embedding":[1,2]}],"usage":{"prompt_tokens":6,"total_tokens":6}}
                """;
        // Control: the same document without an error member is a valid response.
        String clean = response.formatted("null").replace("\"error\":null,", "");
        assertThat(OpenAiEmbeddings.response(bytes(clean), "public", request)
                        .path("data")
                        .size())
                .isOne();
        // An otherwise valid embedding list that also carries a top-level error member is not a success,
        // whether the error is an object or null.
        for (String error : new String[] {"null", "{\"message\":\"private-error-marker\"}"}) {
            assertThatThrownBy(() -> OpenAiEmbeddings.response(bytes(response.formatted(error)), "public", request))
                    .as("error %s", error)
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> {
                        assertThat(failure.status).isEqualTo(502);
                        assertThat(failure.getMessage()).doesNotContain("private-error-marker", "private");
                    });
        }
        // Malformed roots fail the same way: a non-object document, a wrong object type, or an empty model.
        for (String malformed : new String[] {
            "[]",
            clean.replace("\"object\":\"list\"", "\"object\":\"other\""),
            clean.replace("\"model\":\"private\"", "\"model\":\"\"")
        }) {
            assertThatThrownBy(() -> OpenAiEmbeddings.response(bytes(malformed), "public", request))
                    .as(malformed)
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                            .isEqualTo(502));
        }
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

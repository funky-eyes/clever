package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayResponse;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BedrockTitanBatchTest {
    private static final String V2 = "amazon.titan-embed-text-v2:0";
    private static final String G1 = "amazon.titan-embed-text-v1";

    private static LlmRegistry.Route route(String adapter, String model) {
        return new LlmRegistry.Route(
                "team",
                "alias",
                "model",
                1,
                "provider",
                1,
                "https://example.invalid",
                0,
                adapter,
                LlmRegistry.RoutingStrategy.FAILOVER,
                1,
                LlmRetryPolicy.DEFAULT,
                null,
                model,
                LlmRegistry.Capability.EMBEDDINGS);
    }

    private static OpenAiEmbeddings.Request request(String input, String options) {
        return OpenAiEmbeddings.request(("""
                {"model":"alias","input":%s%s}
                """)
                .formatted(input, options)
                .getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void requiresABedrockTitanBatchOnly() {
        var route = route("bedrock", V2);
        var two = request("[\"one\",\"two\"]", "");
        assertThat(BedrockTitanBatch.select(route, null)).isNull();
        assertThat(BedrockTitanBatch.select(route, request("[\"first\"]", ""))).isNull();
        assertThat(BedrockTitanBatch.select(route("openai", V2), two)).isNull();
        assertThat(BedrockTitanBatch.select(route("bedrock", "cohere.embed-english-v3"), two))
                .isNull();
        assertThat(BedrockTitanBatch.select(route("bedrock", G1), two)).isNotNull();
    }

    @Test
    void keepsDimensionsEncodingAndOriginalRequestAndHonorsThePhysicalAttemptCap() {
        var route = route("bedrock", V2);
        var bedrock = new BedrockLlm();
        for (int dimensions : List.of(256, 512, 1024)) {
            var input = request("[\"one\",\"two\"]", ",\"encoding_format\":\"base64\",\"dimensions\":" + dimensions);
            var original = input.body().deepCopy();
            var batch = BedrockTitanBatch.select(route, input);
            assertThat(batch.supported(bedrock, V2)).isTrue();
            assertThat(batch.supported(bedrock, G1)).isFalse();
            assertThat(batch.fits(8)).isTrue();
            assertThat(batch.fits(9)).isFalse();
            var second = batch.item(1);
            assertThat(second.count()).isOne();
            assertThat(second.body().get("input").textValue()).isEqualTo("two");
            assertThat(second.base64()).isTrue();
            assertThat(second.dimensions()).isEqualTo(dimensions);
            second.body().put("model", "physical");
            assertThat(input.body()).isEqualTo(original);
        }
        for (String invalid : List.of(
                "[[1,2],[3,4]]", "[\"ok\",\"" + "😀".repeat(50001) + "\"]", "[" + "\"one\",".repeat(9) + "\"ten\"]")) {
            assertThat(BedrockTitanBatch.select(route, request(invalid, "")).supported(bedrock, V2))
                    .isFalse();
        }
        var boundary = request("[\"ok\",\"" + "😀".repeat(50000) + "\"]", "");
        assertThat(BedrockTitanBatch.select(route, boundary).supported(bedrock, V2))
                .isTrue();
    }

    @Test
    void rejectsNegativeAndOverflowingTokenTotalsWithoutWrappingOrReturningAPrefix() {
        var batch = BedrockTitanBatch.select(route("bedrock", V2), request("[\"one\",\"two\"]", ""));
        for (long first : List.of(-1L, Long.MAX_VALUE)) {
            assertThatThrownBy(() -> batch.complete(single(first), 2048, index -> single(1)))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> assertThat(failure.status)
                            .isEqualTo(502));
        }
    }

    private static GatewayResponse single(long tokens) {
        var body = JSON.createObjectNode().put("object", "list").put("model", "alias");
        body.putArray("data")
                .addObject()
                .put("object", "embedding")
                .put("index", 0)
                .putArray("embedding")
                .add(0.25);
        body.putObject("usage").put("prompt_tokens", tokens).put("total_tokens", tokens);
        return OpenAiApi.json(200, body);
    }
}

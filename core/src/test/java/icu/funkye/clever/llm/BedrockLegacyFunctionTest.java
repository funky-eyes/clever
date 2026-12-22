package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Deprecated {@code functions} / {@code function_call} requests must reach Bedrock Converse as toolConfig. */
class BedrockLegacyFunctionTest {
    private static final String FUNCTIONS =
            """
            "functions":[{"name":"weather","description":"Current weather","parameters":{
              "type":"object","properties":{"city":{"type":"string"}},"required":["city"]}}]
            """;

    private static ObjectNode converse(String body) {
        return BedrockConverse.request(OpenAiChatJson.request(body.getBytes(StandardCharsets.UTF_8)), false);
    }

    private static JsonNode spec(ObjectNode result) {
        return result.path("toolConfig").path("tools").path(0).path("toolSpec");
    }

    @Test
    void legacyFunctionsBecomeToolSpecWithAutoChoice() {
        var result = converse(
                "{%s,\"function_call\":\"auto\",\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"
                        .formatted(FUNCTIONS));

        assertEquals(1, result.path("toolConfig").path("tools").size());
        assertEquals("weather", spec(result).path("name").textValue());
        assertEquals("Current weather", spec(result).path("description").textValue());
        assertEquals(
                "city",
                spec(result)
                        .path("inputSchema")
                        .path("json")
                        .path("required")
                        .get(0)
                        .textValue());
        assertTrue(result.path("toolConfig").path("toolChoice").has("auto"));
        assertFalse(result.has("tools"));
        assertFalse(result.has("functions"));
    }

    @Test
    void legacyNamedChoiceSelectsThatTool() {
        var result = converse(
                "{%s,\"function_call\":{\"name\":\"weather\"},\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"
                        .formatted(FUNCTIONS));

        assertEquals(
                "weather",
                result.path("toolConfig")
                        .path("toolChoice")
                        .path("tool")
                        .path("name")
                        .textValue());
        assertFalse(result.path("toolConfig").path("toolChoice").has("auto"));
    }

    @Test
    void legacyNoneChoiceOmitsToolConfigWithoutHistory() {
        var result = converse(
                "{%s,\"function_call\":\"none\",\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"
                        .formatted(FUNCTIONS));

        assertFalse(result.has("toolConfig"));
    }

    @Test
    void legacyStrictFunctionIsRejected() {
        var failure = assertThrows(
                OpenAiApi.Failure.class,
                () -> converse(
                        """
                        {"functions":[{"name":"weather","strict":true,"parameters":{"type":"object"}}],
                         "model":"m","messages":[{"role":"user","content":"hi"}]}
                        """));

        assertEquals(400, failure.status);
        assertEquals("tools", failure.param);
    }

    @Test
    void legacyParallelToolCallsFalseIsRejected() {
        var failure = assertThrows(
                OpenAiApi.Failure.class,
                () -> converse(
                        """
                        {"functions":[{"name":"weather","parameters":{"type":"object"}}],
                         "parallel_tool_calls":false,
                         "model":"m","messages":[{"role":"user","content":"hi"}]}
                        """));

        assertEquals(400, failure.status);
    }

    @Test
    void modernToolsWithParallelToolCallsFalseAreRejected() {
        // Converse toolConfig has no way to ask for a single tool call, so the limit must not be dropped.
        var failure = assertThrows(
                OpenAiApi.Failure.class,
                () -> converse(
                        """
                        {"tools":[{"type":"function","function":{"name":"weather","parameters":{"type":"object"}}}],
                         "parallel_tool_calls":false,
                         "model":"m","messages":[{"role":"user","content":"hi"}]}
                        """));

        assertEquals(400, failure.status);
    }

    @Test
    void strictToolWithNoneChoiceIsRejectedRatherThanIgnored() {
        // With function_call "none" nothing enforces strictness, so the declaration must still be refused.
        var failure = assertThrows(
                OpenAiApi.Failure.class,
                () -> converse(
                        """
                        {"functions":[{"name":"weather","strict":true,"parameters":{"type":"object"}}],
                         "function_call":"none",
                         "model":"m","messages":[{"role":"user","content":"hi"}]}
                        """));

        assertEquals(400, failure.status);
    }

    @Test
    void pairedLegacyHistoryPreservesArgumentsOrderAndIdsWithoutMutatingTheInput() {
        String arguments = "{\"value\":0.123456789012345678901,\"city\":\"\\u5317\\u4eac\"}";
        String body =
                """
                {%s,"function_call":"auto","model":"m","messages":[
                  {"role":"user","content":"first"},
                  {"role":"assistant","function_call":{"name":"weather","arguments":"%s"}},
                  {"role":"function","name":"weather","content":"sunny"},
                  {"role":"user","content":"second"},
                  {"role":"assistant","function_call":{"name":"weather","arguments":"%s"}},
                  {"role":"function","name":"weather","content":"rainy"},
                  {"role":"user","content":"third"}]}
                """
                        .formatted(FUNCTIONS, arguments.replace("\"", "\\\""), arguments.replace("\"", "\\\""));
        var input = OpenAiChatJson.request(body.getBytes(StandardCharsets.UTF_8));
        String before = JSON.writeValueAsString(input);

        var result = BedrockConverse.request(input, false);

        assertEquals(before, JSON.writeValueAsString(input));
        assertTrue(input.path("messages").get(1).has("function_call"));
        assertEquals("function", input.path("messages").get(2).path("role").textValue());
        assertFalse(input.path("messages").get(1).has("tool_calls"));

        var messages = result.path("messages");
        assertEquals(5, messages.size());
        String[] roles = {"user", "assistant", "user", "assistant", "user"};
        for (int i = 0; i < roles.length; i++)
            assertEquals(roles[i], messages.get(i).path("role").textValue(), "role " + i);

        var first = messages.get(1).path("content").get(0).path("toolUse");
        var second = messages.get(3).path("content").get(0).path("toolUse");
        assertEquals("weather", first.path("name").textValue());
        assertEquals("weather", second.path("name").textValue());
        assertDecimal(first.path("input"));
        assertDecimal(second.path("input"));
        String firstId = first.path("toolUseId").textValue();
        String secondId = second.path("toolUseId").textValue();
        assertTrue(firstId.matches("[A-Za-z0-9_-]{1,64}"), firstId);
        assertTrue(secondId.matches("[A-Za-z0-9_-]{1,64}"), secondId);
        assertFalse(firstId.equals(secondId), "successive calls need distinct synthetic ids");

        var firstResult = messages.get(2).path("content").get(0).path("toolResult");
        var secondResult = messages.get(4).path("content").get(0).path("toolResult");
        assertEquals(firstId, firstResult.path("toolUseId").textValue());
        assertEquals(secondId, secondResult.path("toolUseId").textValue());
        assertEquals("sunny", firstResult.path("content").get(0).path("text").textValue());
        assertEquals("rainy", secondResult.path("content").get(0).path("text").textValue());
        // A user turn that follows a tool result joins the message that holds that result.
        assertEquals(
                "second", messages.get(2).path("content").get(1).path("text").textValue());
        assertEquals(
                "third", messages.get(4).path("content").get(1).path("text").textValue());
        assertEquals(2, messages.get(2).path("content").size());
        assertEquals(2, messages.get(4).path("content").size());
        assertFalse(result.path("toolConfig").path("toolChoice").has("tool"));
        assertTrue(result.path("toolConfig").path("toolChoice").has("auto"));
    }

    private static final String LEGACY_BODY =
            "{%s,\"function_call\":\"auto\",\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"
                    .formatted(FUNCTIONS);
    private static final String CALL =
            "{\"toolUse\":{\"toolUseId\":\"call_1\",\"name\":\"weather\",\"input\":{\"city\":\"\\u5317\\u4eac\"}}}";
    private static final String REASONING = "{\"reasoningContent\":{\"reasoningText\":{\"text\":\"Think\"}}}";
    private static final String USAGE = "\"usage\":{\"inputTokens\":10,\"outputTokens\":5,\"totalTokens\":15}";

    /** Buffered native reply → Converse translation → the shared final projection under the legacy selection. */
    private static ObjectNode buffered(String stopReason, String content) {
        byte[] bytes = ("{\"stopReason\":%s,\"output\":{\"message\":{\"role\":\"assistant\",\"content\":[%s]}},%s}"
                        .formatted(stopReason, content, USAGE))
                .getBytes(StandardCharsets.UTF_8);
        var body = OpenAiChatJson.request(LEGACY_BODY.getBytes(StandardCharsets.UTF_8));
        return OpenAiChatJson.response(BedrockConverse.response(bytes, true), "m", OpenAiTools.legacySelection(body));
    }

    private static void assertProvider(String stopReason, String content) {
        var failure = assertThrows(
                OpenAiApi.Failure.class,
                () -> BedrockConverse.response(
                        ("{\"stopReason\":%s,\"output\":{\"message\":{\"role\":\"assistant\",\"content\":[%s]}}}"
                                        .formatted(stopReason, content))
                                .getBytes(StandardCharsets.UTF_8),
                        true));
        assertEquals(OpenAiApi.Failure.provider().status, failure.status);
    }

    @Test
    void legacyBufferedReplyKeepsFunctionReasoningAndCountsButNoRedactedSecret() throws Exception {
        String redacted = "{\"reasoningContent\":{\"redactedContent\":\"U0VDUkVU\"}}";
        var result = buffered("\"tool_use\"", "%s,%s,%s,{\"text\":\"Answer\"}".formatted(REASONING, redacted, CALL));

        var choice = result.path("choices").get(0);
        var message = choice.path("message");
        assertEquals("function_call", choice.path("finish_reason").textValue());
        assertEquals("Answer", message.path("content").textValue());
        assertEquals("weather", message.path("function_call").path("name").textValue());
        assertEquals(
                "北京",
                JSON.readTree(message.path("function_call").path("arguments").textValue())
                        .path("city")
                        .textValue());
        assertFalse(message.has("tool_calls"));
        // Reasoning text survives; the opaque redacted payload is never exposed as reasoning.
        assertEquals("Think", message.path("reasoning_content").textValue());
        assertFalse(JSON.writeValueAsString(result).contains("U0VDUkVU"));
        assertEquals(10, result.path("usage").path("prompt_tokens").longValue());
        assertEquals(5, result.path("usage").path("completion_tokens").longValue());
        assertEquals(15, result.path("usage").path("total_tokens").longValue());
    }

    @Test
    void legacyBufferedReasoningOnlyMaxTokensReplyKeepsNullContentAndReasoning() {
        var result = buffered("\"max_tokens\"", REASONING);

        var choice = result.path("choices").get(0);
        assertEquals("length", choice.path("finish_reason").textValue());
        assertTrue(choice.path("message").path("content").isNull());
        assertEquals("Think", choice.path("message").path("reasoning_content").textValue());
        assertFalse(choice.path("message").has("function_call"));
    }

    @Test
    void legacyBufferedFilteredStopReasonBecomesContentFilter() {
        var result = buffered("\"content_filtered\"", "{\"text\":\"partial\"}");

        assertEquals(
                "content_filter",
                result.path("choices").get(0).path("finish_reason").textValue());
        assertEquals(
                "partial",
                result.path("choices").get(0).path("message").path("content").textValue());
    }

    @Test
    void legacyBufferedInflatedUsageTotalIsRejectedByTheFinalProjection() {
        // Converse translation allows a total above input + output; the legacy projection must not.
        byte[] bytes =
                """
                {"stopReason":"end_turn","output":{"message":{"role":"assistant","content":[{"text":"ok"}]}},
                 "usage":{"inputTokens":10,"outputTokens":5,"totalTokens":40}}
                """
                        .getBytes(StandardCharsets.UTF_8);
        var body = OpenAiChatJson.request(LEGACY_BODY.getBytes(StandardCharsets.UTF_8));

        var failure = assertThrows(
                OpenAiApi.Failure.class,
                () -> OpenAiChatJson.response(
                        BedrockConverse.response(bytes, true), "m", OpenAiTools.legacySelection(body)));

        assertEquals(OpenAiApi.Failure.provider().status, failure.status);
    }

    @Test
    void legacyBufferedInvalidRepliesAreRejected() {
        // A reasoning block without text and without redacted content.
        assertProvider("\"end_turn\"", "{\"reasoningContent\":{\"signature\":\"unsigned\"}}");
        assertProvider("\"end_turn\"", "{\"reasoningContent\":{}}");
        assertProvider("\"end_turn\"", "{\"reasoningContent\":{\"reasoningText\":5}}");
        assertProvider("\"end_turn\"", "{\"video\":{\"url\":\"x\"}}");
        assertProvider("\"pausing\"", "{\"text\":\"ok\"}");
        // The legacy contract allows exactly one call, paired with the native tool_use stop.
        assertProvider("\"tool_use\"", "%s,%s".formatted(CALL, CALL.replace("call_1", "call_2")));
        assertProvider("\"end_turn\"", CALL);
    }

    @Test
    void legacyRequestKeepsContractBoundariesForGenerationOptions() {
        var result = BedrockConverse.request(
                OpenAiChatJson.request(
                        """
                        {%s,"model":"m","messages":[{"role":"user","content":"hi"}],
                         "temperature":1,"top_p":0.5,"max_tokens":64,
                         "stop":["a","b","c","d"]}
                        """
                                .formatted(FUNCTIONS)
                                .getBytes(StandardCharsets.UTF_8)),
                false);
        var config = result.path("inferenceConfig");
        assertEquals(1, config.path("temperature").intValue());
        assertEquals(0.5, config.path("topP").doubleValue());
        assertEquals(64, config.path("maxTokens").intValue());
        assertEquals(4, config.path("stopSequences").size());
        assertEquals("a", config.path("stopSequences").get(0).textValue());
        assertEquals("d", config.path("stopSequences").get(3).textValue());
        assertFalse(config.has("topK"));
    }

    @Test
    void legacyRequestRejectsOverLimitGenerationOptionsAndUnsignedReasoningReplay() {
        String[][] rejected = {
            {"\"temperature\":1.5", "temperature"},
            {"\"presence_penalty\":0.5", "presence_penalty"},
            {"\"frequency_penalty\":-1", "frequency_penalty"},
            {"\"stop\":[\"a\",\"b\",\"c\",\"d\",\"e\"]", "stop"},
        };
        for (var rejection : rejected) {
            var failure = assertThrows(
                    OpenAiApi.Failure.class,
                    () -> converse("{%s,\"model\":\"m\",%s,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"
                            .formatted(FUNCTIONS, rejection[0])));
            assertEquals(400, failure.status, rejection[0]);
            assertEquals(rejection[1], failure.param, rejection[0]);
        }

        // Converse cannot replay reasoning that carries no verifiable signature.
        var failure = assertThrows(
                OpenAiApi.Failure.class,
                () -> converse(
                        """
                        {%s,"model":"m","messages":[
                          {"role":"user","content":"hi"},
                          {"role":"assistant","content":null,"function_call":{"name":"weather","arguments":"{}"},
                           "reasoning_content":"Think"},
                          {"role":"function","name":"weather","content":"sunny"}]}
                        """
                                .formatted(FUNCTIONS)));
        assertEquals(400, failure.status);
        assertEquals("messages", failure.param);
        assertTrue(failure.getMessage().contains("unsigned reasoning"), failure.getMessage());
    }

    private static void assertDecimal(JsonNode input) {
        assertEquals(
                0,
                new BigDecimal("0.123456789012345678901")
                        .compareTo(input.path("value").decimalValue()));
        assertEquals(
                "0.123456789012345678901", input.path("value").decimalValue().toPlainString());
        assertEquals("北京", input.path("city").textValue());
    }
}

package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.util.Base64;
import java.util.List;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;

class BedrockDocumentsTest {
    private static final String NOVA = "amazon.nova-lite-v1:0";
    private static final String ARN = "arn:aws:bedrock:us-east-1:123456789012:";
    private static final String DATA = "data:application/pdf;base64,JVBERi0xLjcK";
    private static final String HANDLE = "file-0123456789abcdef0123456789abcdef";
    private final BedrockLlm provider = new BedrockLlm();

    @Test
    void onlyRecognizedConverseModelsAndInferenceProfilesAcceptDocuments() {
        var body = request(1);
        for (String model : List.of(
                NOVA,
                "us.amazon.nova-pro-v1:0",
                "amazon.nova-premier-v1:0",
                "amazon.nova-2-lite-v1:0",
                "eu.anthropic.claude-haiku-4-5-20251001-v1:0",
                "anthropic.claude-sonnet-4-20250514-v1:0",
                ARN + "inference-profile/us." + NOVA)) {
            assertThat(provider.supportsRequest(body, null, model)).as(model).isTrue();
        }
        for (String model : List.of(
                "amazon.nova-micro-v1:0",
                "private." + NOVA,
                "us.eu." + NOVA,
                ARN + "application-inference-profile/us." + NOVA,
                ARN + "provisioned-model/" + NOVA)) {
            assertThat(provider.supportsRequest(body, null, model)).as(model).isFalse();
        }
    }

    @Test
    void rejectsInvalidInlineContentAndCountsDocumentsAfterMergingConsecutiveTurns() {
        var body = request(5);
        assertThat(provider.supportsRequest(body, null, NOVA)).isTrue();
        body.withArray("messages").add(request(1).at("/messages/0"));
        assertThat(provider.supportsRequest(body, null, NOVA)).isFalse();

        var unsupported = request(1);
        unsupported.putArray("modalities").add("audio");
        assertThat(provider.supportsRequest(unsupported, null, NOVA)).isFalse();
        var one = request(1);
        var file = (ObjectNode) one.at("/messages/0/content/0/file");
        file.put("file_data", "data:application/pdf;base64,QUJDREVGRw==");
        assertThat(provider.supportsRequest(one, null, NOVA)).isFalse();
        file.put("file_data", DATA).put("file_id", HANDLE);
        assertThat(provider.supportsRequest(one, null, NOVA)).isFalse();
        file.remove("file_id");
        one.withArray("messages").add(request(1).at("/messages/0"));
        ((ObjectNode) one.at("/messages/1")).put("role", "assistant");
        assertThat(provider.supportsRequest(one, null, NOVA)).isFalse();
    }

    @Test
    void enforcesTheDecodedByteLimitBeforeSigning() {
        var body = request(1);
        var file = (ObjectNode) body.at("/messages/0/content/0/file");
        var header = Base64.getDecoder().decode("JVBERi0xLjcK");
        for (int size : List.of(4_499_998, 4_499_999, 4_500_000, 4_500_001)) {
            var bytes = java.util.Arrays.copyOf(header, size);
            file.put(
                    "file_data",
                    "data:application/pdf;base64," + Base64.getEncoder().encodeToString(bytes));
            assertThat(provider.supportsRequest(body, null, NOVA))
                    .as("PDF size %d", size)
                    .isEqualTo(size <= 4_500_000);
        }
    }

    @Test
    void rejectsFileHandlesDetailsAndAudioBeforeSchedulingDownloads() {
        var pdf = new OpenAiResponsesMedia.Input(false, false, true, false, List.of(), 0, 1, false);
        assertThat(pdf.supports("bedrock", NOVA, "", true)).isTrue();
        assertThat(pdf.supports("bedrock", NOVA, "", false)).isFalse();
        assertThat(pdf.supports("bedrock", "unknown", "", true)).isFalse();
        assertThat(pdf.supports("bedrock", "arn:" + NOVA, "", true)).isFalse();
        assertThat(pdf.supports("bedrock", ARN + "inference-profile/" + NOVA + "/extra", "", true))
                .isFalse();
        for (var rejected : List.of(
                new OpenAiResponsesMedia.Input(false, true, true, false, List.of(), 0, 1, false),
                new OpenAiResponsesMedia.Input(false, false, true, true, List.of(), 0, 1, false),
                new OpenAiResponsesMedia.Input(false, false, true, false, List.of(HANDLE), 0, 1, false))) {
            assertThat(rejected.supports("bedrock", NOVA, "", true)).isFalse();
        }
    }

    private static ObjectNode request(int count) {
        var body = JSON.createObjectNode();
        var content = body.putArray("messages").addObject().put("role", "user").putArray("content");
        for (int i = 0; i < count; i++) {
            content.addObject().put("type", "file").putObject("file").put("file_data", DATA);
        }
        return body;
    }
}

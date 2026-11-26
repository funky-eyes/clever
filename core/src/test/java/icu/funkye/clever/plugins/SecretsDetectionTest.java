package icu.funkye.clever.plugins;

import icu.funkye.clever.plugins.builtin.SecretsDetection;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class SecretsDetectionTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private final SecretsDetection plugin = new SecretsDetection();

    @Test
    void redactsSecretsRecursivelyWithoutLeakingOriginalMaterial() throws Exception {
        String key = "AKIAABCDEFGHIJKLMNOP";
        JsonNode result = JSON.readTree(
                """
                {"content":[{"type":"text","text":"credential: %s"}],
                 "structuredContent":{"token":"xoxb-1234567890-abcdefghijkl"}}
                """
                        .formatted(key));
        JsonNode config = JSON.readTree(
                """
                {"redact":true,"redaction_text":"[MASKED]","block_on_detection":false}
                """);

        PluginDecision decision = plugin.onToolPostInvoke(context(result), config);

        assertThat(decision.allowed()).isTrue();
        assertThat(decision.value().toString()).doesNotContain(key).doesNotContain("xoxb-1234567890-abcdefghijkl");
        assertThat(decision.value().toString()).contains("[MASKED]");
    }

    @Test
    void blockThresholdCountsFindingsAcrossNestedOutput() throws Exception {
        JsonNode result = JSON.readTree(
                """
                {"a":"AKIAABCDEFGHIJKLMNOP","b":"AIza12345678901234567890123456789012345"}
                """);
        JsonNode config = JSON.readTree(
                """
                {"block_on_detection":true,"min_findings_to_block":2,"redact":true}
                """);

        PluginDecision decision = plugin.onToolPostInvoke(context(result), config);

        assertThat(decision.allowed()).isFalse();
        assertThat(decision.reason()).isEqualTo("Secret material detected in tool output");
    }

    @Test
    void broadBase64DetectorIsOptInAndConfigIsValidated() throws Exception {
        String broad = "ABCDEFGHIJKLMNOPQRSTUVWXYZ123456";
        PluginDecision defaultDecision =
                plugin.onToolPostInvoke(context(JSON.getNodeFactory().textNode(broad)), JSON.readTree("{}"));
        PluginDecision enabledDecision = plugin.onToolPostInvoke(
                context(JSON.getNodeFactory().textNode(broad)),
                JSON.readTree("{\"enabled\":{\"base64_24\":true},\"redact\":true}"));

        assertThat(defaultDecision.value().asText()).isEqualTo(broad);
        assertThat(enabledDecision.value().asText()).isEqualTo("[REDACTED]");
        assertThat(plugin.validateToolBindingConfig(
                        JSON.readTree("{\"redaction_text\":\"xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx\"}")))
                .isNotEmpty();
    }

    private static ToolPostInvokeContext context(JsonNode result) {
        return new ToolPostInvokeContext(
                "echo",
                JSON.createObjectNode(),
                result,
                "user-1",
                "session",
                Set.of("tools.execute"),
                Set.of("team-1"),
                "server-1",
                "model",
                "team-1");
    }
}

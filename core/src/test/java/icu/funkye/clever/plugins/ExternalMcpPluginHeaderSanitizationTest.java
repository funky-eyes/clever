package icu.funkye.clever.plugins;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;

class ExternalMcpPluginHeaderSanitizationTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void externalHttpPluginNeverReceivesAuthenticationOrAppBridgeSessionSecrets() throws Exception {
        ObjectNode headers = (ObjectNode)
                JSON.readTree(
                        """
                {
                  "authorization":"Bearer human-secret",
                  "clever-workload-authorization":"Bearer workload-secret",
                  "mcp-session-id":"host-session-secret",
                  "origin":"https://app.example",
                  "traceparent":"00-abc-def-01",
                  "x-business":"visible"
                }
                """);
        ObjectNode original = headers.deepCopy();

        ObjectNode safe = ExternalMcpPlugin.safeExternalHttpHeaders(headers);

        assertThat(safe.has("authorization")).isFalse();
        assertThat(safe.has("clever-workload-authorization")).isFalse();
        assertThat(safe.has("mcp-session-id")).isFalse();
        assertThat(safe.path("origin").asText()).isEqualTo("https://app.example");
        assertThat(safe.path("traceparent").asText()).isEqualTo("00-abc-def-01");
        assertThat(safe.path("x-business").asText()).isEqualTo("visible");
        assertThat(headers).isEqualTo(original);
    }
}

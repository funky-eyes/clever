package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ExternalMcpPluginHeaderSanitizationTest {
    private static final ObjectMapper JSON = new ObjectMapper();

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

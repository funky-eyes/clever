package icu.funkye.clever.mcpapps;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpAppsCspAuthorityCanonicalizationTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final McpAppsPolicy POLICY = new McpAppsPolicy(true);

    @Test
    void rejectsAuthoritiesWithBrowserAmbiguousHostOrPortSyntax() {
        for (String source : List.of(
                "https://2130706433",
                "http://127.1",
                "http://0177.0.0.1",
                "http://0x7f000001",
                "https://[fe80::1%25eth0]",
                "https://api.example.test:99999")) {
            assertThatThrownBy(() -> validate(source)).as(source).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void keepsCanonicalDnsIpAndLocalDevelopmentOriginsValid() {
        for (String source : List.of(
                "https://api.example.test",
                "https://api.example.test:8443",
                "http://127.0.0.1:8080",
                "http://localhost:3000",
                "http://[::1]:8080")) {
            assertThatCode(() -> validate(source)).as(source).doesNotThrowAnyException();
        }
    }

    private static void validate(String source) throws Exception {
        ObjectNode metadata = JSON.createObjectNode();
        metadata.putObject(McpAppsPolicy.EXTENSION_ID)
                .putObject("csp")
                .putArray("connectDomains")
                .add(source);
        POLICY.validateUiResource("ui://widgets/csp-test", McpAppsPolicy.RESOURCE_MIME_TYPE, metadata);
    }
}

package icu.funkye.clever.audit;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

class AuditTrailServiceTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void recursivelyRedactsCredentialLikeContextKeys() {
        ObjectNode root = JSON.createObjectNode();
        root.put("operation", "import");
        root.put("access_token", "secret-token");
        ObjectNode nested = root.putObject("oauth");
        nested.put("client-secret", "secret-value");
        nested.put("token_type", "Bearer");
        nested.put("authorization_url", "https://idp.example/authorize");

        String sanitized = AuditTrailService.sanitizeContext(root).toString();

        assertThat(sanitized).contains("\"access_token\":\"[REDACTED]\"");
        assertThat(sanitized).contains("\"client-secret\":\"[REDACTED]\"");
        assertThat(sanitized).contains("\"token_type\":\"Bearer\"");
        assertThat(sanitized).contains("https://idp.example/authorize");
        assertThat(sanitized).doesNotContain("secret-token", "secret-value");
    }
}

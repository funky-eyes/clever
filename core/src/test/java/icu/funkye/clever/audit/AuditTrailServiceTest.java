package icu.funkye.clever.audit;

import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.UserIdentity;
import icu.funkye.clever.auth.WorkloadIdentity;
import icu.funkye.clever.auth.WorkloadKind;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class AuditTrailServiceTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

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

    @Test
    void authoritativeActorChainReplacesSpoofedContextWithoutPermissions() {
        ObjectNode context = JSON.createObjectNode();
        context.put("operation", "tools/call");
        context.putObject("_actor").put("subject", "attacker").put("delegated", false);
        Principal principal = new Principal(
                "user-1",
                CredentialType.SESSION,
                Set.of("secret.permission"),
                Map.of(),
                Set.of("finance", "shared"),
                false,
                new UserIdentity("user-1", "alice", "alice@example.com", "Alice"),
                new WorkloadIdentity("agent-1", WorkloadKind.AGENT, "Finance Agent"));

        ObjectNode enriched = (ObjectNode) AuditTrailService.enrichActorContext(context, principal);
        ObjectNode actor = (ObjectNode) enriched.path("_actor");

        assertThat(actor.path("subject").asText()).isEqualTo("user-1");
        assertThat(actor.path("credential_type").asText()).isEqualTo("session");
        assertThat(actor.path("delegated").asBoolean()).isTrue();
        assertThat(actor.path("user").path("id").asText()).isEqualTo("user-1");
        assertThat(actor.path("user").path("email").asText()).isEqualTo("alice@example.com");
        assertThat(actor.path("workload").path("id").asText()).isEqualTo("agent-1");
        assertThat(actor.path("workload").path("kind").asText()).isEqualTo("agent");
        assertThat(actor.path("team_scope").asText()).isEqualTo("restricted");
        assertThat(actor.path("team_ids").toString()).isEqualTo("[\"finance\",\"shared\"]");
        assertThat(enriched.path("operation").asText()).isEqualTo("tools/call");
        assertThat(enriched.toString()).doesNotContain("attacker", "secret.permission");
        assertThat(context.path("_actor").path("subject").asText()).isEqualTo("attacker");
    }

    @Test
    void workloadOnlyAuditActorDoesNotInventHumanIdentity() {
        Principal principal = new Principal(
                "agent-1",
                CredentialType.WORKLOAD_TOKEN,
                Set.of("tools.execute"),
                Map.of(),
                Set.of("finance"),
                false,
                null,
                new WorkloadIdentity("agent-1", WorkloadKind.AGENT, "Finance Agent"));

        ObjectNode enriched = (ObjectNode) AuditTrailService.enrichActorContext(null, principal);
        ObjectNode actor = (ObjectNode) enriched.path("_actor");

        assertThat(actor.has("user")).isFalse();
        assertThat(actor.path("workload").path("id").asText()).isEqualTo("agent-1");
        assertThat(actor.path("delegated").asBoolean()).isFalse();
        assertThat(actor.path("credential_type").asText()).isEqualTo("workload_token");
    }
}

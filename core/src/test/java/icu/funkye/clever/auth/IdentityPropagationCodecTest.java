package icu.funkye.clever.auth;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IdentityPropagationCodecTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void emitsEffectiveUserAndWorkloadIdentityWithoutPermissions() {
        Principal principal = new Principal(
                "user-1",
                CredentialType.SESSION,
                Set.of("secret.permission"),
                Map.of(),
                Set.of("finance"),
                false,
                new UserIdentity("user-1", "alice", "alice@example.com", "Alice"),
                new WorkloadIdentity("agent-1", WorkloadKind.AGENT, "Finance Agent"));

        Map<String, String> headers =
                IdentityPropagationCodec.headers(principal, IdentityPropagationCodec.HeaderMode.BOTH, "finance");
        ObjectNode meta = JSON.createObjectNode();
        meta.putObject(IdentityPropagationCodec.META_KEY).put("spoofed", true);
        IdentityPropagationCodec.applyMcpMeta(meta, principal, "finance");

        assertThat(headers)
                .containsEntry("X-Clever-User-Id", "user-1")
                .containsEntry("X-Clever-Workload-Id", "agent-1")
                .containsEntry("X-Clever-Workload-Kind", "agent")
                .containsEntry("X-Clever-Identity-Team-Id", "finance")
                .containsEntry("X-Forwarded-User-Email", "alice@example.com")
                .containsEntry("X-Forwarded-User-Team-Id", "finance");
        var identity = meta.path(IdentityPropagationCodec.META_KEY);
        assertThat(identity.path("user").path("id").asText()).isEqualTo("user-1");
        assertThat(identity.path("workload").path("id").asText()).isEqualTo("agent-1");
        assertThat(identity.path("delegated").asBoolean()).isTrue();
        assertThat(identity.path("teamId").asText()).isEqualTo("finance");
        assertThat(identity.has("spoofed")).isFalse();
        assertThat(identity.toString()).doesNotContain("secret.permission");
    }

    @Test
    void workloadOnlyIdentityNeverInventsForwardedUser() {
        Principal principal = new Principal(
                "agent-1",
                CredentialType.WORKLOAD_TOKEN,
                Set.of("tools.execute"),
                Map.of(),
                Set.of("finance"),
                false,
                null,
                new WorkloadIdentity("agent-1", WorkloadKind.AGENT, "Finance Agent"));

        Map<String, String> headers =
                IdentityPropagationCodec.headers(principal, IdentityPropagationCodec.HeaderMode.BOTH, "finance");

        assertThat(headers).containsEntry("X-Clever-Workload-Id", "agent-1");
        assertThat(headers.keySet()).noneMatch(name -> name.startsWith("X-Forwarded-User-"));
        assertThat(headers.keySet()).noneMatch(name -> name.startsWith("X-Clever-User-"));
    }

    @Test
    void neverAdvertisesCurrentTeamOutsideEffectiveScope() {
        Principal principal = new Principal(
                "user-1",
                CredentialType.SESSION,
                Set.of(),
                Map.of(),
                Set.of("finance"),
                false,
                new UserIdentity("user-1", "alice", null, "Alice"),
                null);

        Map<String, String> headers =
                IdentityPropagationCodec.headers(principal, IdentityPropagationCodec.HeaderMode.BOTH, "hr");
        ObjectNode meta = JSON.createObjectNode();
        IdentityPropagationCodec.applyMcpMeta(meta, principal, "hr");

        assertThat(headers).doesNotContainKeys("X-Clever-User-Team-Id", "X-Forwarded-User-Team-Id");
        assertThat(meta.path(IdentityPropagationCodec.META_KEY).has("teamId")).isFalse();
    }

    @Test
    void stripsReservedMetaForAnonymousOrDisabledPropagation() {
        ObjectNode meta = JSON.createObjectNode();
        meta.putObject(IdentityPropagationCodec.META_KEY).put("user", "attacker");

        IdentityPropagationCodec.applyMcpMeta(meta, null, null);

        assertThat(meta.has(IdentityPropagationCodec.META_KEY)).isFalse();
    }

    @Test
    void reservesGeneratedHeadersAndRejectsHeaderInjection() {
        assertThat(IdentityPropagationCodec.reservedHeader("X-Clever-Workload-Id"))
                .isTrue();
        assertThat(IdentityPropagationCodec.reservedHeader("x-clever-identity-team-id"))
                .isTrue();
        assertThat(IdentityPropagationCodec.reservedHeader("X-Forwarded-User-Email"))
                .isTrue();
        assertThat(IdentityPropagationCodec.reservedHeader("traceparent")).isFalse();

        Principal unsafe = new Principal(
                "user-1",
                CredentialType.SESSION,
                Set.of(),
                Map.of(),
                Set.of(),
                false,
                new UserIdentity("user-1", "alice\r\nX-Evil: yes", null, null),
                null);
        assertThatThrownBy(() ->
                        IdentityPropagationCodec.headers(unsafe, IdentityPropagationCodec.HeaderMode.CLEVER, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unsafe header character");
    }
}

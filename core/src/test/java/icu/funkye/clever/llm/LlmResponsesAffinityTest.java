package icu.funkye.clever.llm;

import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmResponsesAffinityTest {
    private static final SecretCipher CIPHER =
            SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
    private static final Instant NOW = Instant.ofEpochSecond(10_000);
    // Emitted by the pre-account codec with CIPHER, NOW, and the target used below.
    private static final String LEGACY_ID =
            "resp_clever1_66687aadf862_qI59gPtccf-UmYt4Bmiqc8RQjvOOZowIa727RPjJQRWidpFCjvK5NfbPnM_5NBfTT-z7XLW-FTr"
                    + "1IVEj2yd3P6j7ywTBhcqoEzCq08om1GSUXB6_0UXlbsyu1mciHbKYXr791zzQpI3z2bCt23FkTUSBcE_ePt5O55O_l7oiE_HJk71"
                    + "n6Qga0-1E8ofLz7KAyvLkxrILJgaJUcSFU528no0_pv8gdzX4NEOBadHpQdnkYPVL";

    @Test
    void preservesOldIdsForTheOriginalImplicitPrimary() {
        var original = target("team", "model", "provider", 7, "upstream", 1);
        var binding = codec(NOW).open(LEGACY_ID, original, "caller");
        assertThat(binding.upstreamId()).isEqualTo("resp_old_provider");
        assertThat(binding.accountId()).isNull();
        assertThat(binding.matches(original)).isTrue();
        assertThat(binding.matchesAccount("provider", 7, true)).isTrue();
        assertThat(binding.matchesAccount("provider", 8, true)).isFalse();
        assertThat(binding.matchesAccount("secondary", 7, false)).isFalse();
        assertThatThrownBy(() -> codec(NOW).open(LEGACY_ID.replace("clever1", "clever2"), original, "caller"))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void bindsResponsesToTheConcreteWildcardAliasEvenWithTheSameProviderModel() {
        var affinity = codec(NOW);
        var original = wildcardTarget("vendor/one");
        var other = wildcardTarget("vendor/two");
        String id = affinity.issue(original, "caller", "resp_upstream");
        assertThat(affinity.open(id, original, "caller").upstreamId()).isEqualTo("resp_upstream");
        assertThatThrownBy(() -> affinity.open(id, other, "caller")).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void sealsExactAccountVersionInIdsWithoutExposingIt() {
        var original = target("team", "model", "provider", 7, "upstream", 1);
        String secondary = "e7127205-5331-491e-9be0-2c7f01dedc34";
        String id = codec(NOW).issue(original, "caller", "resp_upstream", secondary, 3);
        assertThat(id).startsWith("resp_clever2_").doesNotContain(secondary, "resp_upstream");
        var binding = codec(NOW.plusSeconds(1)).open(id, original, "caller");
        assertThat(binding.matches(original)).isTrue();
        assertThat(binding.matches(target("team", "model", "provider", 8, "upstream", 1)))
                .isFalse();
        assertThat(binding.matchesAccount(secondary, 3, false)).isTrue();
        assertThat(binding.matchesAccount(secondary, 4, false)).isFalse();
        assertThat(binding.matchesAccount("provider", 3, true)).isFalse();
        assertThatThrownBy(() -> codec(NOW).open(id, original, "other-caller")).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void sharesOpaqueIdsAcrossReplicasAndRejectsScopeChangesTamperingAndExpiry() {
        var writer = codec(NOW);
        var reader = codec(NOW.plusSeconds(5));
        var original = target("team", "model", "provider", 7, "upstream", 1);
        String id = writer.issue(original, "caller", "resp_provider_secret");
        assertThat(id).startsWith("resp_clever1_").doesNotContain("resp_provider_secret");
        var binding = reader.open(id, original, "caller");
        assertThat(binding.upstreamId()).isEqualTo("resp_provider_secret");
        assertThat(binding.matches(target("team", "model", "provider", 7, "upstream", 0)))
                .isTrue();
        assertThat(binding.matches(target("team", "model", "different", 7, "upstream", 1)))
                .isFalse();
        assertThat(binding.matches(target("team", "model", "provider", 8, "upstream", 1)))
                .isFalse();
        assertThat(binding.matches(target("team", "model", "provider", 7, "other", 1)))
                .isFalse();
        for (var wrongScope : new LlmRegistry.Route[] {
            target("different", "model", "provider", 7, "upstream", 1),
            target("team", "different", "provider", 7, "upstream", 1)
        }) {
            assertThatThrownBy(() -> reader.open(id, wrongScope, "caller")).isInstanceOf(OpenAiApi.Failure.class);
        }
        assertThatThrownBy(() -> reader.open(id, original, "other-caller")).isInstanceOf(OpenAiApi.Failure.class);
        int at = id.length() / 2;
        String tampered = id.substring(0, at) + (id.charAt(at) == 'A' ? 'B' : 'A') + id.substring(at + 1);
        assertThatThrownBy(() -> reader.open(tampered, original, "caller")).isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() -> codec(NOW.plusSeconds(10)).open(id, original, "caller"))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThat(CIPHER.open("responses", CIPHER.encrypt("a managed credential")))
                .isEmpty();
    }

    @Test
    void allowsProviderToolResultsOnlyForContinuationAndKeepsExplicitStoreFalse() {
        String tool =
                """
                {"model":"state","store":false,"previous_response_id":"resp_gateway",
                "input":[{"type":"function_call_output","call_id":"call_prior","output":"東京"}]}
                """;
        assertThatThrownBy(() -> OpenAiResponses.request(bytes(tool))).isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() -> OpenAiResponses.readRequest(
                        bytes(tool.replace("\"previous_response_id\":\"resp_gateway\",", ""))))
                .isInstanceOf(OpenAiApi.Failure.class);
        var continuation = OpenAiResponses.readRequest(bytes(tool));
        OpenAiResponses.configure(continuation, true);
        assertThat(continuation.body().path("store").booleanValue()).isFalse();
        var implicit = OpenAiResponses.readRequest(bytes("{\"model\":\"state\",\"input\":\"hello\"}"));
        OpenAiResponses.configure(implicit, true);
        assertThat(implicit.body().path("store").booleanValue()).isTrue();
    }

    @Test
    void projectsOnePublicIdAcrossTheNativeStreamWithoutTrustingUpstreamPreviousId() {
        var input = OpenAiResponses.readRequest(
                bytes(
                        """
                {"model":"state","input":"hello","previous_response_id":"resp_gateway_parent","stream":true}
                """));
        OpenAiResponses.configure(input, true);
        var ids = new OpenAiResponses.NativeIds("resp_origin_parent", raw -> "resp_gateway_child");
        var events = new OpenAiResponseEvents("state", input, null, ids);
        var created = event(events.project(bytes(snapshot("response.created", "in_progress", 0, "resp_origin_child"))));
        var terminal =
                event(events.project(bytes(snapshot("response.completed", "completed", 1, "resp_origin_child"))));
        for (var envelope : new JsonNode[] {created.path("response"), terminal.path("response")}) {
            assertThat(envelope.path("id").textValue()).isEqualTo("resp_gateway_child");
            assertThat(envelope.path("previous_response_id").textValue()).isEqualTo("resp_gateway_parent");
            assertThat(envelope.path("store").booleanValue()).isTrue();
        }
        var mismatched = new OpenAiResponseEvents("state", input, null, ids);
        mismatched.project(bytes(snapshot("response.created", "in_progress", 0, "resp_origin_child")));
        assertThatThrownBy(
                        () -> mismatched.project(bytes(snapshot("response.completed", "completed", 1, "resp_wrong"))))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    private static LlmResponsesAffinity codec(Instant instant) {
        return new LlmResponsesAffinity(CIPHER, Clock.fixed(instant, ZoneOffset.UTC), 10);
    }

    private static LlmRegistry.Route target(
            String team, String model, String provider, long providerVersion, String deployment, int priority) {
        return new LlmRegistry.Route(
                team,
                "state",
                model,
                2,
                provider,
                providerVersion,
                "https://fixture.invalid/v1",
                priority,
                "openai",
                LlmRegistry.RoutingStrategy.FAILOVER,
                1,
                LlmRetryPolicy.DEFAULT,
                null,
                deployment,
                LlmRegistry.Capability.RESPONSES_STATE);
    }

    private static LlmRegistry.Route wildcardTarget(String alias) {
        return new LlmRegistry.Route(
                "team",
                alias,
                "model",
                2,
                "provider",
                7,
                "https://fixture.invalid/v1",
                0,
                "openai",
                LlmRegistry.RoutingStrategy.FAILOVER,
                1,
                LlmRetryPolicy.DEFAULT,
                null,
                "fixed-model",
                LlmRegistry.Capability.RESPONSES_STATE,
                0,
                LlmRoutingTags.EMPTY,
                "vendor/*",
                LlmTargetTimeouts.DEFAULT,
                LlmModelNetworks.NONE,
                LlmResponsesSurface.AUTO,
                LlmEffortMapping.DEFAULT);
    }

    private static String snapshot(String type, String status, int sequence, String id) {
        return """
                {"type":"%s","sequence_number":%d,"response":{"id":"%s","object":"response","created_at":1,
                "model":"provider","status":"%s","store":true,"previous_response_id":"resp_origin_parent","output":[]}}
                """
                .formatted(type, sequence, id, status);
    }

    private static byte[] bytes(String body) {
        return body.getBytes(StandardCharsets.UTF_8);
    }

    private static JsonNode event(byte[] frame) {
        return OpenAiChatJson.object(bytes(new String(frame, StandardCharsets.UTF_8)
                .lines()
                .filter(line -> line.startsWith("data: "))
                .findFirst()
                .orElseThrow()
                .substring(6)));
    }
}

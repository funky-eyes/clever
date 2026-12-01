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

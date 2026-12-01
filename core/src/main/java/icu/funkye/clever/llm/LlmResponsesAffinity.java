package icu.funkye.clever.llm;

import icu.funkye.clever.config.RuntimeSettings;
import icu.funkye.clever.security.SecretCipher;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Authenticated Responses IDs contain the upstream binding. The caller, team and alias are authenticated context. */
final class LlmResponsesAffinity {
    static final int MAX_ID_LENGTH = 1024;
    private static final String PREFIX = "resp_clever1_";
    private static final String TTL_SETTING = "CLEVER_LLM_RESPONSE_AFFINITY_TTL_SECONDS";

    private final SecretCipher cipher;
    private final Clock clock;
    private final long lifetimeSeconds;

    LlmResponsesAffinity(SecretCipher cipher, Clock clock, long lifetimeSeconds) {
        if (lifetimeSeconds < 1 || lifetimeSeconds > 2_592_000)
            throw new IllegalArgumentException(TTL_SETTING + " must be between 1 and 2592000 seconds");
        this.cipher = cipher;
        this.clock = clock;
        this.lifetimeSeconds = lifetimeSeconds;
    }

    static LlmResponsesAffinity fromSystem(SecretCipher cipher) {
        var setting = RuntimeSettings.getenv(TTL_SETTING);
        return new LlmResponsesAffinity(
                cipher,
                Clock.systemUTC(),
                setting == null || setting.isBlank() ? 86_400 : Long.parseLong(setting.trim()));
    }

    boolean available() {
        return cipher.configured();
    }

    String issue(LlmRegistry.Route route, String callerId, String upstreamId) {
        var value = JSON.createObjectNode()
                .put("id", upstreamId)
                .put("provider", route.providerId())
                .put("version", route.providerVersion())
                .put("target", fingerprint(route))
                .put("expires", clock.instant().getEpochSecond() + lifetimeSeconds);
        String sealed = cipher.seal(context(route, callerId), value.toString());
        return PREFIX + sealed.substring(3).replace(':', '_');
    }

    Binding open(String id, LlmRegistry.Route alias, String callerId) {
        int separator = PREFIX.length() + 12;
        if (!id.startsWith(PREFIX)
                || id.length() <= separator + 1
                || id.length() > MAX_ID_LENGTH
                || id.charAt(separator) != '_') throw notFound();
        String sealed = "v2:" + id.substring(PREFIX.length(), separator) + ":" + id.substring(separator + 1);
        String value = cipher.open(context(alias, callerId), sealed).orElseThrow(LlmResponsesAffinity::notFound);
        JsonNode node = OpenAiChatJson.object(value.getBytes(StandardCharsets.UTF_8));
        if (node == null
                || !OpenAiResponses.id(node.path("id"))
                || !OpenAiChatJson.whole(node.path("version"))
                || !node.path("target").isTextual()
                || !node.path("provider").isTextual()
                || !OpenAiChatJson.whole(node.path("expires"))) throw notFound();
        var binding = new Binding(
                node.get("id").textValue(),
                node.get("provider").textValue(),
                node.get("version").longValue(),
                node.get("target").textValue(),
                node.get("expires").longValue());
        current(binding);
        return binding;
    }

    void current(Binding binding) {
        if (binding.expiry() <= clock.instant().getEpochSecond()) throw notFound();
    }

    record Binding(String upstreamId, String provider, long version, String target, long expiry) {
        boolean matches(LlmRegistry.Route route) {
            return provider.equals(route.providerId())
                    && version == route.providerVersion()
                    && "openai".equals(route.adapter())
                    && target.equals(fingerprint(route));
        }
    }

    private static String fingerprint(LlmRegistry.Route route) {
        byte[] description = JSON.writeValueAsBytes(
                JSON.createArrayNode().add(route.baseUrl()).add(route.providerModel()));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(description));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private static String context(LlmRegistry.Route route, String callerId) {
        return "clever/llm/responses/1:"
                + JSON.createArrayNode()
                        .add(route.teamId())
                        .add(route.modelId())
                        .add(callerId);
    }

    static OpenAiApi.Failure notFound() {
        return new OpenAiApi.Failure(
                404,
                "invalid_request_error",
                "previous_response_not_found",
                "previous_response_id",
                "The previous response is unavailable.");
    }
}

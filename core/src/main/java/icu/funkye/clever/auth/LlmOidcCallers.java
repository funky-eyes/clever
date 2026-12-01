package icu.funkye.clever.auth;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.config.RuntimeSettings;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.upstream.ApacheHttpRuntime;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

/** Operator-managed, exact issuer/subject bindings for LLM data-plane callers. */
public final class LlmOidcCallers {
    private static final String SETTING = "CLEVER_LLM_OIDC_ISSUERS";
    private static final int MAX_CONFIG_CHARS = 64 * 1024;
    private static final int MAX_ISSUERS = 16;
    private static final int MAX_BINDINGS_PER_ISSUER = 256;
    private static final ObjectReader JSON = JsonMapper.builderWithJackson2Defaults()
            .build()
            .reader()
            .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Set<String> ISSUER_FIELDS = Set.of("issuer", "audience", "bindings");
    private static final Set<String> BINDING_FIELDS = Set.of("subject", "caller_id", "team_id", "enabled");
    private static final LlmOidcCallers DISABLED = new LlmOidcCallers(Map.of());

    private final Map<String, Issuer> issuers;

    private LlmOidcCallers(Map<String, Issuer> issuers) {
        this.issuers = Map.copyOf(issuers);
    }

    public static LlmOidcCallers disabled() {
        return DISABLED;
    }

    public static LlmOidcCallers fromSystem(CleverConfig config, ApacheHttpRuntime runtime) {
        return parse(RuntimeSettings.getenv(SETTING), config, runtime);
    }

    static LlmOidcCallers parse(String value, CleverConfig config, ApacheHttpRuntime runtime) {
        return parse(
                value, config, (issuer, audience) -> OidcAuthenticator.forInference(config, runtime, issuer, audience));
    }

    static LlmOidcCallers parse(
            String value, CleverConfig config, BiFunction<String, String, OidcAuthenticator> verifierFactory) {
        if (value == null || value.isBlank()) return disabled();
        if (value.length() > MAX_CONFIG_CHARS) throw invalid("is too large");
        JsonNode profiles;
        try {
            profiles = JSON.readTree(value);
        } catch (Exception malformed) {
            throw invalid("must be valid JSON");
        }
        if (profiles == null || !profiles.isArray() || profiles.size() > MAX_ISSUERS) {
            throw invalid("must be an array of up to " + MAX_ISSUERS + " issuers");
        }
        Map<String, Issuer> issuers = new HashMap<>();
        for (JsonNode profile : profiles) {
            requireFields(profile, ISSUER_FIELDS);
            String issuer = text(profile, "issuer", 2048);
            String audience = text(profile, "audience", 512);
            if (config.oidcIssuer().filter(issuer::equals).isPresent()
                    && config.oidcAudience().filter(audience::equals).isPresent()) {
                throw invalid("must use an inference audience separate from the sign-in audience");
            }
            if (issuers.containsKey(issuer)) throw invalid("contains a duplicate issuer");
            final OidcAuthenticator verifier;
            try {
                verifier = verifierFactory.apply(issuer, audience);
            } catch (IllegalArgumentException invalidEndpoint) {
                throw invalid("contains an invalid issuer endpoint");
            }
            issuers.put(issuer, new Issuer(verifier, bindings(profile.get("bindings"))));
        }
        return new LlmOidcCallers(issuers);
    }

    public AuthService.ApiCaller verify(GatewayRequest request, AuthService auth) throws AuthenticationException {
        if (issuers.isEmpty()) return auth.verifyApiCaller(request);
        String token = AuthService.requireSingleApiCallerBearer(request);
        if (AuthService.isLocalJwtAlgorithm(token)) return auth.verifyApiCallerBearer(token);
        Issuer issuer = issuers.get(OidcAuthenticator.inferenceIssuerHint(token));
        if (issuer == null) throw new AuthenticationException("OIDC issuer is not approved for inference");
        var verified = issuer.verifier().verifyInference(token);
        Binding binding = issuer.bindings().get(verified.identity().subject());
        if (binding == null || !binding.enabled()) {
            throw new AuthenticationException("OIDC inference caller is not enabled");
        }
        return auth.oidcBoundLlmCaller(binding.callerId(), binding.teamId(), verified.expiresAt());
    }

    private static Map<String, Binding> bindings(JsonNode entries) {
        if (entries == null || !entries.isArray() || entries.isEmpty() || entries.size() > MAX_BINDINGS_PER_ISSUER) {
            throw invalid("bindings must be a nonempty array of up to " + MAX_BINDINGS_PER_ISSUER + " entries");
        }
        Map<String, Binding> result = new HashMap<>();
        for (JsonNode entry : entries) {
            requireFields(entry, BINDING_FIELDS);
            String subject = text(entry, "subject", 255);
            String callerId = text(entry, "caller_id", 255);
            String teamId = text(entry, "team_id", 255);
            JsonNode enabled = entry.get("enabled");
            if (enabled != null && !enabled.isBoolean()) throw invalid("enabled must be a boolean");
            if (LlmRegistry.PLATFORM.equals(teamId)) throw invalid("requires a team-scoped caller");
            if (result.putIfAbsent(subject, new Binding(callerId, teamId, enabled == null || enabled.booleanValue()))
                    != null) {
                throw invalid("contains a duplicate binding subject for one issuer");
            }
        }
        return Map.copyOf(result);
    }

    private static void requireFields(JsonNode node, Set<String> fields) {
        if (!node.isObject()) throw invalid("contains a non-object profile or binding");
        for (var property : node.properties()) {
            if (!fields.contains(property.getKey())) throw invalid("contains an unknown field");
        }
    }

    private static String text(JsonNode node, String field, int limit) {
        JsonNode value = node.get(field);
        if (value == null
                || !value.isTextual()
                || value.asText().isBlank()
                || value.asText().length() > limit) {
            throw invalid("requires a nonblank string for " + field + " within " + limit + " characters");
        }
        return value.asText();
    }

    private static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException(SETTING + " " + message);
    }

    private record Issuer(OidcAuthenticator verifier, Map<String, Binding> bindings) {}

    private record Binding(String callerId, String teamId, boolean enabled) {}
}

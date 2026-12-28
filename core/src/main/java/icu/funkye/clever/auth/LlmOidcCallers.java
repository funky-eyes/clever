package icu.funkye.clever.auth;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.config.RuntimeSettings;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmUsageAttribution;
import icu.funkye.clever.persistence.jdbc.JdbcAuthenticationSnapshotLoader;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import icu.funkye.clever.upstream.ApacheHttpRuntime;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/** Operator-managed subject bindings and claim mappings for LLM data-plane callers. */
public final class LlmOidcCallers {
    private static final String SETTING = "CLEVER_LLM_OIDC_ISSUERS";
    private static final int MAX_CONFIG_CHARS = 64 * 1024;
    private static final int MAX_ISSUERS = 16;
    private static final int MAX_RULES_PER_ISSUER = 256;
    private static final int MAX_CONDITIONS_PER_MAPPING = 16;
    private static final int MAX_VALUES_PER_CONDITION = 64;
    private static final ObjectReader JSON = JsonMapper.builderWithJackson2Defaults()
            .build()
            .reader()
            .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Set<String> ISSUER_FIELDS =
            Set.of("issuer", "audience", "bindings", "claim_mappings", "tag_claims");
    private static final Set<String> BINDING_FIELDS = Set.of("subject", "caller_id", "team_id", "enabled");
    private static final Set<String> MAPPING_FIELDS = Set.of("name", "priority", "match", "resolve", "enabled");
    private static final Set<String> CONDITION_FIELDS = Set.of("claim", "op", "values");
    private static final Set<String> RESOLVE_FIELDS = Set.of("caller_id", "team_id");
    private static final LlmOidcCallers DISABLED = new LlmOidcCallers(Map.of());

    private final Map<String, Issuer> issuers;
    private final LlmUsageIdentity usage;

    private LlmOidcCallers(Map<String, Issuer> issuers) {
        this(issuers, LlmUsageIdentity.parse(null));
    }

    private LlmOidcCallers(Map<String, Issuer> issuers, LlmUsageIdentity usage) {
        this.issuers = Map.copyOf(issuers);
        this.usage = usage;
    }

    public static LlmOidcCallers disabled() {
        return DISABLED;
    }

    public static LlmOidcCallers fromSystem(CleverConfig config, ApacheHttpRuntime runtime) {
        return parse(RuntimeSettings.getenv(SETTING), config, runtime)
                .withUsageAttributionKey(RuntimeSettings.getenv(LlmUsageIdentity.SETTING));
    }

    public LlmOidcCallers withUsageAttributionKey(String key) {
        return new LlmOidcCallers(issuers, LlmUsageIdentity.parse(key));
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
            var direct = bindings(profile.get("bindings"));
            var mappings = mappings(profile.get("claim_mappings"));
            if (direct.isEmpty() && mappings.isEmpty()) throw invalid("requires bindings or claim_mappings");
            issuers.put(
                    issuer, new Issuer(verifier, direct, mappings, LlmOidcTagClaims.parse(profile.get("tag_claims"))));
        }
        return new LlmOidcCallers(issuers);
    }

    public AuthService.ApiCaller verify(GatewayRequest request, AuthService auth) throws AuthenticationException {
        return verify(request, auth, null);
    }

    public AuthService.ApiCaller verify(
            GatewayRequest request,
            AuthService auth,
            java.util.function.Supplier<DataPlaneAuthenticationSnapshot> snapshots)
            throws AuthenticationException {
        return verifyForUsage(request, auth, snapshots).identity();
    }

    public record VerifiedCaller(AuthService.ApiCaller identity, LlmUsageAttribution attribution, VerifiedTags tags) {
        public VerifiedCaller(AuthService.ApiCaller identity, LlmUsageAttribution attribution) {
            this(identity, attribution, null);
        }
    }

    /** Request-scoped classifications are usable only by the caller this issuer selected. */
    public static final class VerifiedTags {
        private final CallerTarget target;
        private final Map<String, String> values;

        private VerifiedTags(CallerTarget target, Map<String, String> values) {
            this.target = target;
            this.values = values;
        }

        public Map<String, String> forCaller(String team, String credential) {
            if (!target.teamId().equals(team) || !target.callerId().equals(credential))
                throw new IllegalArgumentException("OIDC cost tag scope does not match the selected caller");
            return values;
        }
    }

    /** Explicit LLM memory mode. Every use still reads the latest bounded authentication generation. */
    public VerifiedCaller verifyForMemoryUsage(
            GatewayRequest request, AuthService auth, Supplier<DataPlaneAuthenticationSnapshot> snapshots)
            throws AuthenticationException {
        return verifyForUsage(request, auth, new LlmMemorySnapshots(snapshots));
    }

    // Only the full JDBC snapshot validates the token, owner, membership and role grants together.
    private record LlmMemorySnapshots(Supplier<DataPlaneAuthenticationSnapshot> source)
            implements Supplier<DataPlaneAuthenticationSnapshot> {
        @Override
        public DataPlaneAuthenticationSnapshot get() {
            if (source == null || !(source.get() instanceof JdbcAuthenticationSnapshotLoader.Snapshot snapshot)) {
                throw new BoundedSnapshot.SnapshotUnavailableException();
            }
            return snapshot;
        }
    }

    static boolean requiresLiveDelegation(Supplier<DataPlaneAuthenticationSnapshot> snapshots, ApiTokenRecord token) {
        return !"bootstrap".equals(token.subject()) && !(snapshots instanceof LlmMemorySnapshots);
    }

    public VerifiedCaller verifyForUsage(
            GatewayRequest request,
            AuthService auth,
            java.util.function.Supplier<DataPlaneAuthenticationSnapshot> snapshots)
            throws AuthenticationException {
        if (issuers.isEmpty()) {
            return local(
                    snapshots == null
                            ? auth.verifyApiCaller(request)
                            : auth.verifyApiCallerSnapshot(request, snapshots));
        }
        String token = AuthService.requireSingleApiCallerBearer(request);
        if (AuthService.isLocalJwtAlgorithm(token)) {
            return local(
                    snapshots == null
                            ? auth.verifyApiCallerBearer(token)
                            : auth.verifyApiCallerSnapshot(request, snapshots));
        }
        Issuer issuer = issuers.get(OidcAuthenticator.inferenceIssuerHint(token));
        if (issuer == null) throw new AuthenticationException("OIDC issuer is not approved for inference");
        var jwt = issuer.verifier().verifyInference(token);
        var verified = jwt.verified();
        Binding binding = issuer.bindings().get(verified.identity().subject());
        if (binding != null) {
            if (!binding.enabled()) throw new AuthenticationException("OIDC inference caller is not enabled");
            return bound(auth, snapshots, issuer, jwt, binding.target(), null);
        }
        for (ClaimMapping mapping : issuer.mappings()) {
            if (mapping.matches(jwt.claims())) {
                return bound(auth, snapshots, issuer, jwt, mapping.target(), mapping.name());
            }
        }
        throw new AuthenticationException("OIDC inference caller is not enabled");
    }

    private VerifiedCaller bound(
            AuthService auth,
            java.util.function.Supplier<DataPlaneAuthenticationSnapshot> snapshots,
            Issuer issuer,
            OidcAuthenticator.VerifiedJwt jwt,
            CallerTarget target,
            String mapping)
            throws AuthenticationException {
        var identity = auth.oidcBoundLlmCaller(target.callerId(), target.teamId(), jwt.verified(), snapshots);
        var tags = issuer.tags().select(jwt.claims());
        // Never release classifications for a missing, revoked or wrong-team binding.
        if (!tags.isEmpty()) identity.current();
        return new VerifiedCaller(
                identity,
                usage.oidc(target.teamId(), jwt.verified().identity(), mapping),
                tags.isEmpty() ? null : new VerifiedTags(target, tags));
    }

    private VerifiedCaller local(AuthService.ApiCaller caller) {
        return new VerifiedCaller(caller, usage.local(caller.teams(), caller.localTokenOwner()));
    }

    private static Map<String, Binding> bindings(JsonNode entries) {
        if (entries == null) return Map.of();
        if (!entries.isArray() || entries.size() > MAX_RULES_PER_ISSUER)
            throw invalid("bindings must be an array of up to " + MAX_RULES_PER_ISSUER + " entries");
        Map<String, Binding> result = new HashMap<>();
        for (JsonNode entry : entries) {
            requireFields(entry, BINDING_FIELDS);
            String subject = text(entry, "subject", 255);
            if (result.putIfAbsent(subject, new Binding(target(entry), enabled(entry))) != null) {
                throw invalid("contains a duplicate binding subject for one issuer");
            }
        }
        return Map.copyOf(result);
    }

    private static List<ClaimMapping> mappings(JsonNode entries) {
        if (entries == null) return List.of();
        if (!entries.isArray() || entries.size() > MAX_RULES_PER_ISSUER)
            throw invalid("claim_mappings must be an array of up to " + MAX_RULES_PER_ISSUER + " entries");
        Set<String> names = new HashSet<>();
        List<ClaimMapping> mappings = new ArrayList<>();
        for (JsonNode entry : entries) {
            requireFields(entry, MAPPING_FIELDS);
            String name = text(entry, "name", 255);
            if (!names.add(name)) throw invalid("contains a duplicate claim mapping name for one issuer");
            JsonNode priority = entry.get("priority");
            if (priority != null
                    && (!priority.isIntegralNumber()
                            || !priority.canConvertToLong()
                            || priority.longValue() < 0
                            || priority.longValue() > 0xffff_ffffL)) {
                throw invalid("priority must be an unsigned 32-bit integer");
            }
            JsonNode resolve = entry.path("resolve");
            requireFields(resolve, RESOLVE_FIELDS);
            var conditions = conditions(entry.path("match"));
            var target = target(resolve);
            mappings.add(new ClaimMapping(
                    name, priority == null ? 0 : priority.longValue(), conditions, target, enabled(entry)));
        }
        mappings.sort(Comparator.comparingLong(ClaimMapping::priority).thenComparing(ClaimMapping::name));
        return List.copyOf(mappings);
    }

    private static List<ClaimCondition> conditions(JsonNode entries) {
        if (!entries.isArray() || entries.isEmpty() || entries.size() > MAX_CONDITIONS_PER_MAPPING)
            throw invalid("match must be a nonempty array of up to " + MAX_CONDITIONS_PER_MAPPING + " conditions");
        List<ClaimCondition> conditions = new ArrayList<>();
        for (JsonNode entry : entries) {
            requireFields(entry, CONDITION_FIELDS);
            String claim = text(entry, "claim", 512);
            boolean contains =
                    switch (text(entry, "op", 8)) {
                        case "exact" -> false;
                        case "contains" -> true;
                        default -> throw invalid("claim operator must be exact or contains");
                    };
            JsonNode accepted = entry.path("values");
            if (!accepted.isArray() || accepted.isEmpty() || accepted.size() > MAX_VALUES_PER_CONDITION)
                throw invalid("values must be a nonempty array of up to " + MAX_VALUES_PER_CONDITION + " strings");
            Set<String> values = new HashSet<>();
            for (JsonNode value : accepted) {
                if (!value.isTextual() || value.asText().length() > 512)
                    throw invalid("claim values must be strings of up to 512 characters");
                values.add(value.asText());
            }
            conditions.add(new ClaimCondition(claim, List.of(claim.split("\\.", -1)), contains, Set.copyOf(values)));
        }
        return List.copyOf(conditions);
    }

    private static CallerTarget target(JsonNode node) {
        String callerId = text(node, "caller_id", 255);
        String teamId = text(node, "team_id", 255);
        if (LlmRegistry.PLATFORM.equals(teamId)) throw invalid("requires a team-scoped caller");
        return new CallerTarget(callerId, teamId);
    }

    private static boolean enabled(JsonNode entry) {
        JsonNode enabled = entry.get("enabled");
        if (enabled != null && !enabled.isBoolean()) throw invalid("enabled must be a boolean");
        return enabled == null || enabled.booleanValue();
    }

    private static void requireFields(JsonNode node, Set<String> fields) {
        if (!node.isObject()) throw invalid("requires configuration entries to be objects");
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

    private record Issuer(
            OidcAuthenticator verifier,
            Map<String, Binding> bindings,
            List<ClaimMapping> mappings,
            LlmOidcTagClaims tags) {}

    private record CallerTarget(String callerId, String teamId) {}

    private record Binding(CallerTarget target, boolean enabled) {}

    private record ClaimMapping(
            String name, long priority, List<ClaimCondition> conditions, CallerTarget target, boolean enabled) {
        boolean matches(JsonNode claims) {
            return enabled && conditions.stream().allMatch(condition -> condition.matches(claims));
        }
    }

    private record ClaimCondition(String claim, List<String> path, boolean contains, Set<String> values) {
        boolean matches(JsonNode claims) {
            JsonNode actual = claims.get(claim);
            if (actual == null) {
                actual = claims;
                for (String segment : path) actual = actual.path(segment);
            }
            if (!contains) return accepts(actual);
            if (!actual.isArray()) return false;
            for (JsonNode member : actual) {
                if (accepts(member)) return true;
            }
            return false;
        }

        private boolean accepts(JsonNode value) {
            return value.isTextual() && values.contains(value.asText());
        }
    }
}

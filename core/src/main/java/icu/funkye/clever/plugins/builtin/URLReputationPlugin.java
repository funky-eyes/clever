package icu.funkye.clever.plugins.builtin;

import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginMode;
import icu.funkye.clever.plugins.ResourcePolicyBoundary;
import icu.funkye.clever.plugins.ResourcePostFetchContext;
import icu.funkye.clever.plugins.ResourcePreFetchContext;
import icu.funkye.clever.security.StaticUrlReputationPolicy;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Static resource URL reputation policy. It performs no DNS or external threat-intelligence lookups. */
public final class URLReputationPlugin implements ResourcePolicyBoundary {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private final Config config;
    private final StaticUrlReputationPolicy policy;

    public URLReputationPlugin() {
        this(Config.fromSystem());
    }

    public URLReputationPlugin(Config config) {
        this.config = java.util.Objects.requireNonNull(config, "config");
        this.policy = new StaticUrlReputationPolicy(new StaticUrlReputationPolicy.Config(
                config.whitelistDomains(),
                config.allowedPatterns(),
                config.blockedDomains(),
                config.blockedPatterns(),
                config.useHeuristicCheck(),
                config.entropyThreshold(),
                config.blockNonSecureHttp()));
    }

    @Override
    public String name() {
        return "URLReputationPlugin";
    }

    @Override
    public String kind() {
        return "cpex_url_reputation.URLReputationPlugin";
    }

    @Override
    public String description() {
        return "Applies static allow/deny, HTTPS, entropy and Unicode reputation rules to resource URLs";
    }

    @Override
    public String author() {
        return "Clever";
    }

    @Override
    public String version() {
        return "1.0.0";
    }

    @Override
    public Set<PluginHook> hooks() {
        return Set.of(PluginHook.RESOURCE_PRE_FETCH, PluginHook.RESOURCE_POST_FETCH);
    }

    @Override
    public Set<String> tags() {
        return Set.of("security", "resource", "url-reputation", "contextforge-compatible");
    }

    @Override
    public PluginMode mode() {
        return config.enabled() ? PluginMode.ENFORCE : PluginMode.DISABLED;
    }

    @Override
    public int priority() {
        return 20;
    }

    @Override
    public PluginDecision onResourcePreFetch(ResourcePreFetchContext context) {
        return evaluate(context.uri(), context.payload());
    }

    @Override
    public PluginDecision onResourcePostFetch(ResourcePostFetchContext context) {
        return evaluate(context.contentUri(), context.content());
    }

    private PluginDecision evaluate(String uri, JsonNode allowedValue) {
        StaticUrlReputationPolicy.Decision decision = policy.evaluate(uri);
        if (decision.allowed()) return PluginDecision.allow(allowedValue);
        return PluginDecision.deny("URL reputation policy blocked resource: "
                + decision.category().name().toLowerCase(Locale.ROOT));
    }

    public record Config(
            boolean enabled,
            Set<String> whitelistDomains,
            List<String> allowedPatterns,
            Set<String> blockedDomains,
            List<String> blockedPatterns,
            boolean useHeuristicCheck,
            double entropyThreshold,
            boolean blockNonSecureHttp) {
        public Config {
            whitelistDomains = Set.copyOf(whitelistDomains == null ? Set.of() : whitelistDomains);
            allowedPatterns = List.copyOf(allowedPatterns == null ? List.of() : allowedPatterns);
            blockedDomains = Set.copyOf(blockedDomains == null ? Set.of() : blockedDomains);
            blockedPatterns = List.copyOf(blockedPatterns == null ? List.of() : blockedPatterns);
        }

        public static Config fromSystem() {
            return new Config(
                    booleanEnv("CLEVER_URL_REPUTATION_ENABLED", false),
                    csvEnv("CLEVER_URL_REPUTATION_WHITELIST_DOMAINS"),
                    patternsEnv("CLEVER_URL_REPUTATION_ALLOWED_PATTERNS_JSON"),
                    csvEnv("CLEVER_URL_REPUTATION_BLOCKED_DOMAINS"),
                    patternsEnv("CLEVER_URL_REPUTATION_BLOCKED_PATTERNS_JSON"),
                    booleanEnv("CLEVER_URL_REPUTATION_USE_HEURISTIC_CHECK", false),
                    doubleEnv("CLEVER_URL_REPUTATION_ENTROPY_THRESHOLD", 3.65d),
                    booleanEnv("CLEVER_URL_REPUTATION_BLOCK_NON_SECURE_HTTP", true));
        }
    }

    private static boolean booleanEnv(String name, boolean fallback) {
        String raw = icu.funkye.clever.config.RuntimeSettings.getenv(name);
        if (raw == null || raw.isBlank()) return fallback;
        if ("true".equalsIgnoreCase(raw.trim())) return true;
        if ("false".equalsIgnoreCase(raw.trim())) return false;
        throw new IllegalArgumentException(name + " must be true or false");
    }

    private static double doubleEnv(String name, double fallback) {
        String raw = icu.funkye.clever.config.RuntimeSettings.getenv(name);
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/builtin/URLReputationPlugin.java:147", invalid);
            throw new IllegalArgumentException(name + " must be numeric");
        }
    }

    private static Set<String> csvEnv(String name) {
        String raw = icu.funkye.clever.config.RuntimeSettings.getenv(name);
        if (raw == null || raw.isBlank()) return Set.of();
        LinkedHashSet<String> values = new LinkedHashSet<>();
        for (String value : raw.split(",")) if (!value.isBlank()) values.add(value.trim());
        return Set.copyOf(values);
    }

    private static List<String> patternsEnv(String name) {
        String raw = icu.funkye.clever.config.RuntimeSettings.getenv(name);
        if (raw == null || raw.isBlank()) return List.of();
        try {
            JsonNode root = JSON.readTree(raw);
            if (root == null || !root.isArray()) throw new IllegalArgumentException(name + " must be a JSON array");
            List<String> values = new ArrayList<>();
            for (JsonNode value : root) {
                if (!value.isTextual() || value.asText().isBlank()) {
                    throw new IllegalArgumentException(name + " entries must be non-empty strings");
                }
                values.add(value.asText());
            }
            return List.copyOf(values);
        } catch (IllegalArgumentException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/builtin/URLReputationPlugin.java:176", invalid);
            throw invalid;
        } catch (Exception invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/builtin/URLReputationPlugin.java:180", invalid);
            throw new IllegalArgumentException(name + " is invalid JSON");
        }
    }
}

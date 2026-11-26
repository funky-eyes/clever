package icu.funkye.clever.plugins.builtin;

import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginMode;
import icu.funkye.clever.plugins.ResourcePolicyBoundary;
import icu.funkye.clever.plugins.ResourcePostFetchContext;
import icu.funkye.clever.plugins.ResourcePreFetchContext;
import icu.funkye.clever.security.ResourceUriCanonicalizer;
import icu.funkye.clever.security.SafeRegexPolicy;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * ContextForge-compatible resource policy: protocol/domain gates, bounded payload size and text redaction.
 * URI authorization remains owned by RegistryMcpGatewayService before and after any plugin rewrite.
 */
public final class ResourceFilterPlugin implements ResourcePolicyBoundary {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final int MAX_REGEX_INPUT_CODEPOINTS = 16_384;
    private final Config config;
    private final List<CompiledFilter> filters;

    public ResourceFilterPlugin() {
        this(Config.fromSystem());
    }

    public ResourceFilterPlugin(Config config) {
        this.config = java.util.Objects.requireNonNull(config, "config");
        this.filters = config.contentFilters().stream()
                .map(filter -> new CompiledFilter(
                        Pattern.compile(filter.pattern(), Pattern.CASE_INSENSITIVE), filter.replacement()))
                .toList();
    }

    @Override
    public String name() {
        return "ResourceFilterPlugin";
    }

    @Override
    public String kind() {
        return "plugins.resource_filter.resource_filter.ResourceFilterPlugin";
    }

    @Override
    public String description() {
        return "Validates resource URIs, bounds content and redacts configured text patterns";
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
        return Set.of("security", "resource", "filter", "contextforge-compatible");
    }

    @Override
    public PluginMode mode() {
        return config.enabled() ? PluginMode.ENFORCE : PluginMode.DISABLED;
    }

    @Override
    public int priority() {
        return 35;
    }

    @Override
    public PluginDecision onResourcePreFetch(ResourcePreFetchContext context) {
        String violation = uriViolation(context.uri());
        return violation == null ? PluginDecision.allow(context.payload()) : PluginDecision.deny(violation);
    }

    @Override
    public PluginDecision onResourcePostFetch(ResourcePostFetchContext context) {
        String violation = uriViolation(context.contentUri());
        if (violation != null) return PluginDecision.deny(violation);

        JsonNode source = context.content();
        if (source == null || !source.isObject()) return PluginDecision.allow(source);
        ObjectNode out = (ObjectNode) source.deepCopy();
        JsonNode textNode = out.get("text");
        JsonNode blobNode = out.get("blob");
        boolean hasText = textNode != null && !textNode.isNull();
        boolean hasBlob = blobNode != null && !blobNode.isNull();
        if (hasText == hasBlob) {
            return PluginDecision.deny("Resource content must contain exactly one of text or blob");
        }

        if (hasText) {
            if (!textNode.isTextual()) return PluginDecision.deny("Resource text content must be a string");
            String text = textNode.asText();
            if (text.getBytes(StandardCharsets.UTF_8).length > config.maxContentBytes()) {
                return PluginDecision.deny("Resource content exceeds maximum size");
            }
            if (!filters.isEmpty() && text.codePointCount(0, text.length()) > MAX_REGEX_INPUT_CODEPOINTS) {
                return PluginDecision.deny("Resource content exceeds regex processing limit");
            }
            String filtered = text;
            for (CompiledFilter filter : filters) {
                filtered =
                        filter.pattern().matcher(filtered).replaceAll(Matcher.quoteReplacement(filter.replacement()));
            }
            if (!filtered.equals(text)) out.put("text", filtered);
            return PluginDecision.allow(out);
        }

        if (!blobNode.isTextual()) return PluginDecision.deny("Resource blob content must be a base64 string");
        String blob = blobNode.asText();
        long maxEncodedLength = ((long) config.maxContentBytes() + 2L) / 3L * 4L;
        if (blob.length() > maxEncodedLength) {
            return PluginDecision.deny("Resource blob exceeds maximum size");
        }
        long decodedBytes = decodedBase64Bytes(blob);
        if (decodedBytes < 0L) return PluginDecision.deny("Resource blob is not valid base64");
        if (decodedBytes > config.maxContentBytes()) {
            return PluginDecision.deny("Resource blob exceeds maximum size");
        }
        return PluginDecision.allow(out);
    }

    private static long decodedBase64Bytes(String value) {
        int length = value.length();
        if (length == 0) return 0L;
        int padding = 0;
        if (value.charAt(length - 1) == '=') {
            padding = 1;
            if (length > 1 && value.charAt(length - 2) == '=') padding = 2;
        }
        int dataLength = length - padding;
        for (int i = 0; i < dataLength; i++) {
            if (!isBase64Character(value.charAt(i))) return -1L;
        }
        for (int i = dataLength; i < length; i++) {
            if (value.charAt(i) != '=') return -1L;
        }
        if (padding > 0) {
            if ((length & 3) != 0) return -1L;
            int remainder = dataLength & 3;
            if ((padding == 1 && remainder != 3) || (padding == 2 && remainder != 2)) return -1L;
        } else if ((length & 3) == 1) {
            return -1L;
        }
        return ((long) dataLength * 6L) / 8L;
    }

    private static boolean isBase64Character(char ch) {
        return (ch >= 'A' && ch <= 'Z')
                || (ch >= 'a' && ch <= 'z')
                || (ch >= '0' && ch <= '9')
                || ch == '+'
                || ch == '/';
    }

    private String uriViolation(String rawUri) {
        final ResourceUriCanonicalizer.ParsedUri parsed;
        try {
            parsed = ResourceUriCanonicalizer.parse(rawUri);
        } catch (IllegalArgumentException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/builtin/ResourceFilterPlugin.java:185", invalid);
            return "Resource URI is invalid";
        }
        if (!config.allowedProtocols().isEmpty() && !config.allowedProtocols().contains(parsed.scheme())) {
            return "Resource protocol is not allowed";
        }
        if (!parsed.host().isEmpty() && blockedHost(parsed.host(), config.blockedDomains())) {
            return "Resource domain is blocked";
        }
        return null;
    }

    private static boolean blockedHost(String host, Set<String> blocked) {
        for (String candidate : blocked) {
            if (ResourceUriCanonicalizer.domainMatches(host, candidate)) return true;
        }
        return false;
    }

    public record ContentFilter(String pattern, String replacement) {
        public ContentFilter {
            if (pattern == null || pattern.isBlank() || pattern.length() > 512) {
                throw new IllegalArgumentException("resource content filter pattern must be 1..512 characters");
            }
            if (!SafeRegexPolicy.isSafe(pattern)) {
                throw new IllegalArgumentException("resource content filter regex uses an unsafe construct");
            }
            replacement = replacement == null ? "***" : replacement;
            if (replacement.length() > 4096)
                throw new IllegalArgumentException("resource filter replacement is too long");
            try {
                Pattern.compile(pattern, Pattern.CASE_INSENSITIVE);
            } catch (PatternSyntaxException invalid) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/plugins/builtin/ResourceFilterPlugin.java:219", invalid);
                throw new IllegalArgumentException("invalid resource content filter regex");
            }
        }
    }

    private record CompiledFilter(Pattern pattern, String replacement) {}

    public record Config(
            boolean enabled,
            int maxContentBytes,
            Set<String> allowedProtocols,
            Set<String> blockedDomains,
            List<ContentFilter> contentFilters) {
        public Config {
            if (maxContentBytes < 1 || maxContentBytes > 16 * 1024 * 1024) {
                throw new IllegalArgumentException("max resource content bytes must be between 1 and 16777216");
            }
            allowedProtocols = normalizeProtocols(allowedProtocols);
            blockedDomains = normalizeDomains(blockedDomains);
            contentFilters = List.copyOf(contentFilters == null ? List.of() : contentFilters);
            if (contentFilters.size() > 32)
                throw new IllegalArgumentException("at most 32 resource content filters may be configured");
        }

        public static Config fromSystem() {
            return new Config(
                    booleanEnv("CLEVER_RESOURCE_FILTER_ENABLED", false),
                    integerEnv("CLEVER_RESOURCE_MAX_CONTENT_BYTES", 1_048_576),
                    csvEnvOrDefault("CLEVER_RESOURCE_ALLOWED_PROTOCOLS", Set.of("file", "http", "https")),
                    csvEnv("CLEVER_RESOURCE_BLOCKED_DOMAINS"),
                    filtersEnv("CLEVER_RESOURCE_CONTENT_FILTERS_JSON"));
        }

        private static Set<String> normalizeProtocols(Set<String> values) {
            LinkedHashSet<String> out = new LinkedHashSet<>();
            if (values != null)
                for (String value : values) {
                    if (value == null || value.isBlank()) continue;
                    String normalized = value.trim().toLowerCase(Locale.ROOT);
                    if (!normalized.matches("[a-z][a-z0-9+.-]{0,31}"))
                        throw new IllegalArgumentException("invalid resource protocol");
                    out.add(normalized);
                }
            if (out.size() > 64) throw new IllegalArgumentException("at most 64 resource protocols may be configured");
            return Set.copyOf(out);
        }

        private static Set<String> normalizeDomains(Set<String> values) {
            LinkedHashSet<String> out = new LinkedHashSet<>();
            if (values != null)
                for (String value : values) {
                    String normalized = ResourceUriCanonicalizer.canonicalDomain(value);
                    if (normalized.isEmpty() || normalized.length() > 253)
                        throw new IllegalArgumentException("invalid blocked resource domain");
                    out.add(normalized);
                }
            if (out.size() > 4096)
                throw new IllegalArgumentException("at most 4096 blocked resource domains may be configured");
            return Set.copyOf(out);
        }
    }

    private static boolean booleanEnv(String name, boolean fallback) {
        return parseBooleanSetting(name, icu.funkye.clever.config.RuntimeSettings.getenv(name), fallback);
    }

    static boolean parseBooleanSetting(String name, String raw, boolean fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        if ("true".equalsIgnoreCase(raw.trim())) return true;
        if ("false".equalsIgnoreCase(raw.trim())) return false;
        throw new IllegalArgumentException(name + " must be true or false");
    }

    private static int integerEnv(String name, int fallback) {
        String raw = icu.funkye.clever.config.RuntimeSettings.getenv(name);
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/builtin/ResourceFilterPlugin.java:300", invalid);
            throw new IllegalArgumentException(name + " must be an integer");
        }
    }

    private static Set<String> csvEnv(String name) {
        String raw = icu.funkye.clever.config.RuntimeSettings.getenv(name);
        if (raw == null || raw.isBlank()) return Set.of();
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String value : raw.split(",")) if (!value.isBlank()) out.add(value.trim());
        return Set.copyOf(out);
    }

    private static Set<String> csvEnvOrDefault(String name, Set<String> fallback) {
        Set<String> value = csvEnv(name);
        return value.isEmpty() ? fallback : value;
    }

    private static List<ContentFilter> filtersEnv(String name) {
        String raw = icu.funkye.clever.config.RuntimeSettings.getenv(name);
        if (raw == null || raw.isBlank()) return List.of();
        try {
            JsonNode root = JSON.readTree(raw);
            if (root == null || !root.isArray()) throw new IllegalArgumentException(name + " must be a JSON array");
            List<ContentFilter> result = new ArrayList<>();
            for (JsonNode item : root) {
                if (!item.isObject() || !item.path("pattern").isTextual()) {
                    throw new IllegalArgumentException(name + " entries require a string pattern");
                }
                JsonNode replacement = item.get("replacement");
                if (replacement != null && !replacement.isNull() && !replacement.isTextual()) {
                    throw new IllegalArgumentException(name + " replacement must be a string");
                }
                result.add(new ContentFilter(
                        item.path("pattern").asText(),
                        replacement == null || replacement.isNull() ? "***" : replacement.asText()));
            }
            return List.copyOf(result);
        } catch (IllegalArgumentException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/builtin/ResourceFilterPlugin.java:340", invalid);
            throw invalid;
        } catch (Exception invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/builtin/ResourceFilterPlugin.java:344", invalid);
            throw new IllegalArgumentException(name + " is invalid JSON");
        }
    }
}

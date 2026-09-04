package icu.funkye.clever.plugins.builtin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginMode;
import icu.funkye.clever.plugins.ResourcePostFetchContext;
import icu.funkye.clever.plugins.ResourcePreFetchContext;
import java.net.IDN;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.UnknownHostException;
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
public final class ResourceFilterPlugin implements CleverPlugin {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_REGEX_INPUT_CODEPOINTS = 16_384;
    private final Config config;
    private final List<CompiledFilter> filters;

    public ResourceFilterPlugin() {
        this(Config.fromSystem());
    }

    public ResourceFilterPlugin(Config config) {
        this.config = java.util.Objects.requireNonNull(config, "config");
        this.filters = config.contentFilters().stream()
                .map(filter -> new CompiledFilter(Pattern.compile(filter.pattern(), Pattern.CASE_INSENSITIVE),
                        filter.replacement()))
                .toList();
    }

    @Override public String name() { return "ResourceFilterPlugin"; }
    @Override public String kind() { return "plugins.resource_filter.resource_filter.ResourceFilterPlugin"; }
    @Override public String description() { return "Validates resource URIs, bounds content and redacts configured text patterns"; }
    @Override public String author() { return "Clever"; }
    @Override public String version() { return "1.0.0"; }
    @Override public Set<PluginHook> hooks() { return Set.of(PluginHook.RESOURCE_PRE_FETCH, PluginHook.RESOURCE_POST_FETCH); }
    @Override public Set<String> tags() { return Set.of("security", "resource", "filter", "contextforge-compatible"); }
    @Override public PluginMode mode() { return config.enabled() ? PluginMode.ENFORCE : PluginMode.DISABLED; }
    @Override public int priority() { return 35; }

    @Override
    public PluginDecision onResourcePreFetch(ResourcePreFetchContext context) {
        URI parsed;
        try {
            parsed = URI.create(context.uri());
        } catch (IllegalArgumentException invalid) {
            return PluginDecision.deny("Resource URI is invalid");
        }
        String scheme = parsed.getScheme();
        if (scheme == null || scheme.isBlank()) return PluginDecision.deny("Resource URI must include a protocol");
        scheme = scheme.toLowerCase(Locale.ROOT);
        if (!config.allowedProtocols().isEmpty() && !config.allowedProtocols().contains(scheme)) {
            return PluginDecision.deny("Resource protocol is not allowed");
        }
        String host = canonicalHost(hostOf(parsed));
        if (!host.isEmpty() && blockedHost(host, config.blockedDomains())) {
            return PluginDecision.deny("Resource domain is blocked");
        }
        return PluginDecision.allow(context.payload());
    }

    @Override
    public PluginDecision onResourcePostFetch(ResourcePostFetchContext context) {
        JsonNode source = context.content();
        if (source == null || !source.isObject()) return PluginDecision.allow(source);
        ObjectNode out = (ObjectNode) source.deepCopy();
        JsonNode textNode = out.get("text");
        if (textNode != null && textNode.isTextual()) {
            String text = textNode.asText();
            if (text.getBytes(StandardCharsets.UTF_8).length > config.maxContentBytes()) {
                return PluginDecision.deny("Resource content exceeds maximum size");
            }
            if (!filters.isEmpty() && text.codePointCount(0, text.length()) > MAX_REGEX_INPUT_CODEPOINTS) {
                return PluginDecision.deny("Resource content exceeds regex processing limit");
            }
            String filtered = text;
            for (CompiledFilter filter : filters) {
                filtered = filter.pattern().matcher(filtered)
                        .replaceAll(Matcher.quoteReplacement(filter.replacement()));
            }
            if (!filtered.equals(text)) out.put("text", filtered);
        }
        JsonNode blobNode = out.get("blob");
        if (blobNode != null && blobNode.isTextual()) {
            long estimatedDecodedBytes = ((long) blobNode.asText().length() * 3L + 3L) / 4L;
            if (estimatedDecodedBytes > config.maxContentBytes()) {
                return PluginDecision.deny("Resource blob exceeds maximum size");
            }
        }
        return PluginDecision.allow(out);
    }

    private static String hostOf(URI parsed) {
        String host = parsed.getHost();
        if (host != null && !host.isBlank()) return host;
        String authority = parsed.getRawAuthority();
        if (authority == null || authority.isBlank()) return "";
        int at = authority.lastIndexOf('@');
        if (at >= 0) authority = authority.substring(at + 1);
        try { authority = URLDecoder.decode(authority, StandardCharsets.UTF_8); }
        catch (IllegalArgumentException ignored) { return authority; }
        if (authority.startsWith("[")) {
            int closing = authority.indexOf(']');
            return closing > 0 ? authority.substring(1, closing) : authority;
        }
        int firstColon = authority.indexOf(':');
        int lastColon = authority.lastIndexOf(':');
        if (firstColon >= 0 && firstColon == lastColon) return authority.substring(0, firstColon);
        return authority;
    }

    static String canonicalHost(String rawHost) {
        if (rawHost == null || rawHost.isBlank()) return "";
        String host = rawHost.trim().toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.contains("]")) host = host.substring(1, host.indexOf(']'));
        else if (host.indexOf(':') >= 0 && host.indexOf(':') == host.lastIndexOf(':')) host = host.substring(0, host.indexOf(':'));
        while (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        if (host.isEmpty()) return "";

        String legacyIpv4 = parseLegacyIpv4(host);
        if (legacyIpv4 != null) return legacyIpv4;

        if (host.indexOf(':') >= 0) {
            try {
                InetAddress literal = InetAddress.getByName(host);
                byte[] bytes = literal.getAddress();
                if (bytes.length == 4) return ipv4(bytes);
                if (bytes.length == 16 && ipv4Mapped(bytes)) {
                    return (bytes[12] & 255) + "." + (bytes[13] & 255) + "."
                            + (bytes[14] & 255) + "." + (bytes[15] & 255);
                }
                return literal.getHostAddress().toLowerCase(Locale.ROOT);
            } catch (UnknownHostException ignored) {
                return host;
            }
        }
        try { return IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT); }
        catch (IllegalArgumentException ignored) { return host; }
    }

    private static String parseLegacyIpv4(String host) {
        if (!host.matches("[0-9a-fx.]+")) return null;
        String[] parts = host.split("\\.", -1);
        if (parts.length < 1 || parts.length > 4) return null;
        long[] values = new long[parts.length];
        for (int i = 0; i < parts.length; i++) {
            Long value = parseIpv4Number(parts[i]);
            if (value == null) return null;
            values[i] = value;
        }
        long address;
        switch (parts.length) {
            case 1 -> {
                if (values[0] > 0xffff_ffffL) return null;
                address = values[0];
            }
            case 2 -> {
                if (values[0] > 255 || values[1] > 0x00ff_ffffL) return null;
                address = (values[0] << 24) | values[1];
            }
            case 3 -> {
                if (values[0] > 255 || values[1] > 255 || values[2] > 0xffffL) return null;
                address = (values[0] << 24) | (values[1] << 16) | values[2];
            }
            case 4 -> {
                if (values[0] > 255 || values[1] > 255 || values[2] > 255 || values[3] > 255) return null;
                address = (values[0] << 24) | (values[1] << 16) | (values[2] << 8) | values[3];
            }
            default -> { return null; }
        }
        return ((address >>> 24) & 255) + "." + ((address >>> 16) & 255) + "."
                + ((address >>> 8) & 255) + "." + (address & 255);
    }

    private static Long parseIpv4Number(String token) {
        if (token == null || token.isEmpty()) return null;
        int radix = 10;
        String digits = token;
        if (token.startsWith("0x")) {
            radix = 16;
            digits = token.substring(2);
        } else if (token.length() > 1 && token.startsWith("0")) {
            radix = 8;
            digits = token.substring(1);
        }
        if (digits.isEmpty()) return 0L;
        try { return Long.parseLong(digits, radix); }
        catch (NumberFormatException invalid) { return null; }
    }

    private static boolean ipv4Mapped(byte[] bytes) {
        for (int i = 0; i < 10; i++) if (bytes[i] != 0) return false;
        return (bytes[10] & 255) == 255 && (bytes[11] & 255) == 255;
    }

    private static String ipv4(byte[] bytes) {
        return (bytes[0] & 255) + "." + (bytes[1] & 255) + "."
                + (bytes[2] & 255) + "." + (bytes[3] & 255);
    }

    private static boolean blockedHost(String host, Set<String> blocked) {
        for (String candidate : blocked) {
            if (host.equals(candidate) || host.endsWith("." + candidate)) return true;
        }
        return false;
    }

    public record ContentFilter(String pattern, String replacement) {
        public ContentFilter {
            if (pattern == null || pattern.isBlank() || pattern.length() > 512) {
                throw new IllegalArgumentException("resource content filter pattern must be 1..512 characters");
            }
            if (!safeRegexSubset(pattern)) {
                throw new IllegalArgumentException("resource content filter regex uses an unsafe construct");
            }
            replacement = replacement == null ? "***" : replacement;
            if (replacement.length() > 4096) throw new IllegalArgumentException("resource filter replacement is too long");
            try { Pattern.compile(pattern, Pattern.CASE_INSENSITIVE); }
            catch (PatternSyntaxException invalid) { throw new IllegalArgumentException("invalid resource content filter regex"); }
        }
    }

    /** Conservative subset for Java's backtracking regex engine; mirrors Clever's bounded schema policy. */
    private static boolean safeRegexSubset(String expression) {
        record Group(boolean hasAlternation, boolean hasQuantifier) {
            Group withAlternation() { return new Group(true, hasQuantifier); }
            Group withQuantifier() { return new Group(hasAlternation, true); }
        }
        List<Group> groups = new ArrayList<>();
        boolean escaped = false;
        boolean characterClass = false;
        for (int i = 0; i < expression.length(); i++) {
            char ch = expression.charAt(i);
            if (escaped) {
                if ((ch >= '1' && ch <= '9') || ch == 'k') return false;
                escaped = false;
                continue;
            }
            if (ch == '\\') {
                escaped = true;
                continue;
            }
            if (characterClass) {
                if (ch == ']') characterClass = false;
                continue;
            }
            if (ch == '[') {
                characterClass = true;
                continue;
            }
            if (ch == '(') {
                if (i + 1 < expression.length() && expression.charAt(i + 1) == '?') {
                    if (i + 2 >= expression.length() || expression.charAt(i + 2) != ':') return false;
                    i += 2;
                }
                groups.add(new Group(false, false));
                continue;
            }
            if (ch == '|') {
                if (!groups.isEmpty()) groups.set(groups.size() - 1, groups.get(groups.size() - 1).withAlternation());
                continue;
            }
            if (isRegexQuantifierStart(ch)) {
                if (!groups.isEmpty()) groups.set(groups.size() - 1, groups.get(groups.size() - 1).withQuantifier());
                continue;
            }
            if (ch == ')' && !groups.isEmpty()) {
                Group closed = groups.remove(groups.size() - 1);
                int next = i + 1;
                boolean quantified = next < expression.length() && isRegexQuantifierStart(expression.charAt(next));
                if (quantified && (closed.hasAlternation() || closed.hasQuantifier())) return false;
                if (!groups.isEmpty() && closed.hasQuantifier()) {
                    groups.set(groups.size() - 1, groups.get(groups.size() - 1).withQuantifier());
                }
            }
        }
        return !escaped && !characterClass;
    }

    private static boolean isRegexQuantifierStart(char ch) {
        return ch == '*' || ch == '+' || ch == '?' || ch == '{';
    }

    private record CompiledFilter(Pattern pattern, String replacement) { }

    public record Config(boolean enabled, int maxContentBytes, Set<String> allowedProtocols,
                         Set<String> blockedDomains, List<ContentFilter> contentFilters) {
        public Config {
            if (maxContentBytes < 1 || maxContentBytes > 16 * 1024 * 1024) {
                throw new IllegalArgumentException("max resource content bytes must be between 1 and 16777216");
            }
            allowedProtocols = normalizeProtocols(allowedProtocols);
            blockedDomains = normalizeDomains(blockedDomains);
            contentFilters = List.copyOf(contentFilters == null ? List.of() : contentFilters);
            if (contentFilters.size() > 32) throw new IllegalArgumentException("at most 32 resource content filters may be configured");
        }

        public static Config fromSystem() {
            return new Config(booleanEnv("CLEVER_RESOURCE_FILTER_ENABLED", false),
                    integerEnv("CLEVER_RESOURCE_MAX_CONTENT_BYTES", 1_048_576),
                    csvEnvOrDefault("CLEVER_RESOURCE_ALLOWED_PROTOCOLS", Set.of("file", "http", "https")),
                    csvEnv("CLEVER_RESOURCE_BLOCKED_DOMAINS"),
                    filtersEnv("CLEVER_RESOURCE_CONTENT_FILTERS_JSON"));
        }

        private static Set<String> normalizeProtocols(Set<String> values) {
            LinkedHashSet<String> out = new LinkedHashSet<>();
            if (values != null) for (String value : values) {
                if (value == null || value.isBlank()) continue;
                String normalized = value.trim().toLowerCase(Locale.ROOT);
                if (!normalized.matches("[a-z][a-z0-9+.-]{0,31}")) throw new IllegalArgumentException("invalid resource protocol");
                out.add(normalized);
            }
            if (out.size() > 64) throw new IllegalArgumentException("at most 64 resource protocols may be configured");
            return Set.copyOf(out);
        }

        private static Set<String> normalizeDomains(Set<String> values) {
            LinkedHashSet<String> out = new LinkedHashSet<>();
            if (values != null) for (String value : values) {
                String normalized = canonicalHost(value);
                if (normalized.isEmpty() || normalized.length() > 253) throw new IllegalArgumentException("invalid blocked resource domain");
                out.add(normalized);
            }
            if (out.size() > 4096) throw new IllegalArgumentException("at most 4096 blocked resource domains may be configured");
            return Set.copyOf(out);
        }
    }

    private static boolean booleanEnv(String name, boolean fallback) {
        String raw = System.getenv(name);
        return raw == null || raw.isBlank() ? fallback : Boolean.parseBoolean(raw.trim());
    }

    private static int integerEnv(String name, int fallback) {
        String raw = System.getenv(name);
        if (raw == null || raw.isBlank()) return fallback;
        try { return Integer.parseInt(raw.trim()); }
        catch (NumberFormatException invalid) { throw new IllegalArgumentException(name + " must be an integer"); }
    }

    private static Set<String> csvEnv(String name) {
        String raw = System.getenv(name);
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
        String raw = System.getenv(name);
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
                result.add(new ContentFilter(item.path("pattern").asText(),
                        replacement == null || replacement.isNull() ? "***" : replacement.asText()));
            }
            return List.copyOf(result);
        } catch (IllegalArgumentException invalid) {
            throw invalid;
        } catch (Exception invalid) {
            throw new IllegalArgumentException(name + " is invalid JSON");
        }
    }
}

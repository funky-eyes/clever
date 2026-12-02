package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Inbound selector and optional usage policy for a granted, fixed-provider native operation. */
public record LlmPassthroughMatch(
        String pathPrefix, List<String> hosts, List<String> queryParameters, BufferedUsage bufferedUsage) {
    public enum BufferedUsage {
        RERANK("rerank"),
        DASHSCOPE_NATIVE("dashscope_native");

        final String wire;

        BufferedUsage(String wire) {
            this.wire = wire;
        }

        static BufferedUsage parse(JsonNode value) {
            if (value == null) return null;
            if (value.isTextual()) {
                for (var mode : values()) if (mode.wire.equals(value.textValue())) return mode;
            }
            throw new IllegalArgumentException("Expected rerank or dashscope_native buffered usage");
        }
    }

    private static final Pattern DOMAIN_LABEL = Pattern.compile("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?");
    private static final Set<String> RESERVED = Set.of(
            "",
            ".well-known",
            "a2a",
            "admin",
            "api",
            "api-ws",
            "audit",
            "auth",
            "catalog",
            "config",
            "configuration",
            "console",
            "gateways",
            "health",
            "livez",
            "llm",
            "mcp",
            "metrics",
            "oauth",
            "plugins",
            "readyz",
            "resources",
            "roots",
            "servers",
            "skills",
            "teams",
            "tokens",
            "tools",
            "users",
            "v1",
            "v1beta",
            "workloads");

    public LlmPassthroughMatch {
        if (pathPrefix != null && (!acceptsPath(pathPrefix) || pathPrefix.endsWith("/")))
            throw new IllegalArgumentException("Expected a canonical, non-reserved passthrough path prefix");
        if (hosts == null || hosts.size() > 8 || pathPrefix == null && hosts.isEmpty() && bufferedUsage == null)
            throw new IllegalArgumentException("Expected a path prefix, passthrough hosts or buffered usage");
        var normalized = new ArrayList<String>(hosts.size());
        var seen = new HashSet<String>();
        for (String pattern : hosts) {
            boolean wildcard = pattern.startsWith("*.");
            String domain = hostname(wildcard ? pattern.substring(2) : pattern, false);
            if (domain == null || wildcard && !domain.contains("."))
                throw new IllegalArgumentException("Expected a DNS host or single-label host wildcard");
            String host = wildcard ? "*." + domain : domain;
            if (!seen.add(host)) throw new IllegalArgumentException("Duplicate passthrough host");
            normalized.add(host);
        }
        hosts = List.copyOf(normalized);
        if (queryParameters == null
                || !queryParameters.isEmpty() && pathPrefix == null && hosts.isEmpty()
                || queryParameters.size() > 16
                || queryParameters.stream().anyMatch(name -> !LlmPassthroughWire.validQueryName(name))
                || Set.copyOf(queryParameters).size() != queryParameters.size())
            throw new IllegalArgumentException("Expected distinct safe passthrough query parameter names");
        queryParameters = List.copyOf(queryParameters);
    }

    public LlmPassthroughMatch(String pathPrefix, List<String> hosts, List<String> queryParameters) {
        this(pathPrefix, hosts, queryParameters, null);
    }

    public LlmPassthroughMatch(String pathPrefix, List<String> hosts) {
        this(pathPrefix, hosts, List.of());
    }

    public static LlmPassthroughMatch parse(JsonNode input) {
        if (!input.isObject()
                || !Set.of("path_prefix", "hosts", "query_parameters", "buffered_usage")
                        .containsAll(input.propertyNames()))
            throw new IllegalArgumentException("Invalid passthrough match");
        var prefix = input.get("path_prefix");
        if (prefix != null && !prefix.isTextual())
            throw new IllegalArgumentException("Expected a passthrough path prefix");
        var values = input.get("hosts");
        var hosts = new ArrayList<String>();
        if (values != null) {
            if (!values.isArray() || values.isEmpty() || values.size() > 8)
                throw new IllegalArgumentException("Expected one to eight passthrough hosts");
            for (var value : values) {
                if (!value.isTextual()) throw new IllegalArgumentException("Expected a DNS passthrough host");
                hosts.add(value.textValue());
            }
        }
        var parameters = new ArrayList<String>();
        var query = input.get("query_parameters");
        if (query != null) {
            if (!query.isArray() || query.size() > 16)
                throw new IllegalArgumentException("Expected up to 16 permitted query parameters");
            for (var parameter : query) {
                if (!parameter.isTextual()) throw new IllegalArgumentException("Expected a query parameter name");
                parameters.add(parameter.textValue());
            }
        }
        return new LlmPassthroughMatch(
                prefix == null ? null : prefix.textValue(),
                hosts,
                parameters,
                BufferedUsage.parse(input.get("buffered_usage")));
    }

    public static LlmPassthroughMatch fromStorage(String value) {
        return value == null ? null : parse(JSON.readTree(value));
    }

    ObjectNode toJson() {
        var value = JSON.createObjectNode();
        if (pathPrefix != null) value.put("path_prefix", pathPrefix);
        if (!hosts.isEmpty()) {
            var entries = value.putArray("hosts");
            hosts.forEach(entries::add);
        }
        if (!queryParameters.isEmpty()) queryParameters.forEach(value.putArray("query_parameters")::add);
        if (bufferedUsage != null) value.put("buffered_usage", bufferedUsage.wire);
        return value;
    }

    public String storageValue() {
        return toJson().toString();
    }

    static boolean acceptsPath(String path) {
        if (!canonicalPath(path, 1024)) return false;
        int slash = path.indexOf('/', 1);
        String first = path.substring(1, slash < 0 ? path.length() : slash).toLowerCase(Locale.ROOT);
        return !RESERVED.contains(first);
    }

    static boolean canonicalPath(String path, int limit) {
        if (path == null || path.isEmpty() || path.length() > limit || path.charAt(0) != '/') return false;
        if (path.equals("/")) return true;
        var segments = path.substring(1).split("/", -1);
        for (int index = 0; index < segments.length; index++) {
            String segment = segments[index];
            if (index > 0 && index + 1 == segments.length && segment.isEmpty()) continue;
            if (segment.isEmpty()
                    || segment.equals(".")
                    || segment.equals("..")
                    || !segment.chars().allMatch(LlmPassthroughMatch::pathCharacter)) return false;
        }
        return true;
    }

    private static boolean pathCharacter(int c) {
        return c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || ".-_~".indexOf(c) >= 0;
    }

    public boolean matches(String host, String path) {
        if (pathPrefix == null && hosts.isEmpty()) return false;
        boolean pathMatch = pathPrefix == null || path.equals(pathPrefix) || path.startsWith(pathPrefix + "/");
        if (!pathMatch || hosts.isEmpty()) return pathMatch;
        if (host == null) return false;
        int dot = host.indexOf('.');
        for (String pattern : hosts) {
            if (pattern.equals(host)
                    || pattern.startsWith("*.")
                            && dot > 0
                            && pattern.substring(1).equals(host.substring(dot))) return true;
        }
        return false;
    }

    public int compareSpecificity(LlmPassthroughMatch other) {
        int host = Boolean.compare(!hosts.isEmpty(), !other.hosts.isEmpty());
        if (host != 0) return host;
        return Integer.compare(prefixLength(), other.prefixLength());
    }

    private int prefixLength() {
        return pathPrefix == null ? 0 : pathPrefix.length();
    }

    String remainder(String path) {
        return path.substring(prefixLength());
    }

    static String requestHost(List<String> values) {
        return values.size() == 1 ? hostname(values.getFirst(), true) : null;
    }

    private static String hostname(String value, boolean portAllowed) {
        int colon = value.indexOf(':');
        if (colon >= 0) {
            var port = value.substring(colon + 1);
            if (!portAllowed || !port.matches("[0-9]{1,5}") || Integer.parseInt(port) > 65_535) return null;
            value = value.substring(0, colon);
        }
        if (value.isEmpty() || value.length() > 253 || !value.chars().allMatch(c -> c > 32 && c < 127)) return null;
        String lower = value.toLowerCase(Locale.ROOT);
        for (String label : lower.split("\\.", -1)) {
            if (!DOMAIN_LABEL.matcher(label).matches()) return null;
        }
        return lower;
    }
}

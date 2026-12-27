package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.routing.GatewayRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetAddress;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Alias routing order, hash inputs and retry limits keyed by the registered provider. */
public record LlmRoutingOptions(
        List<Source> hashOn, Integer primaryRetries, Map<String, Integer> targetRetries, boolean cyclic) {
    public static final LlmRoutingOptions DEFAULT = new LlmRoutingOptions(List.of(), null, Map.of());
    private static final int MAX_SOURCES = 8;
    private static final int MAX_KEY_CHARS = 512;
    private static final Pattern TOKEN = Pattern.compile("[a-zA-Z0-9!#$%&'*+.^_`|~-]{1,64}");
    private static final Set<String> RESERVED = Set.of(
            "authorization",
            "proxy-authorization",
            "cookie",
            "set-cookie",
            "x-api-key",
            "api-key",
            "x-vault-tokens",
            "x-forwarded-for",
            "forwarded");

    public LlmRoutingOptions(List<Source> hashOn, Integer primaryRetries, Map<String, Integer> targetRetries) {
        this(hashOn, primaryRetries, targetRetries, false);
    }

    public LlmRoutingOptions {
        hashOn = List.copyOf(hashOn);
        targetRetries = Map.copyOf(targetRetries);
        if (cyclic && !hashOn.isEmpty()
                || hashOn.size() > MAX_SOURCES
                || new LinkedHashSet<>(hashOn).size() != hashOn.size()
                || targetRetries.size() > LlmRegistry.MAX_FALLBACKS) throw invalid();
        if (primaryRetries != null) checkLimit(primaryRetries);
        targetRetries.values().forEach(LlmRoutingOptions::checkLimit);
    }

    public record Source(String type, String name) {
        public Source {
            switch (type) {
                case "header", "cookie" -> {
                    if (name == null || !TOKEN.matcher(name).matches()) throw invalid();
                    if ("header".equals(type)) {
                        name = name.toLowerCase(Locale.ROOT);
                        if (RESERVED.contains(name)) throw invalid();
                    }
                }
                case "api_key", "client_ip" -> {
                    if (name != null) throw invalid();
                }
                default -> throw invalid();
            }
        }
    }

    static LlmRoutingOptions parse(JsonNode body, LlmRoutingOptions previous, LlmRegistry.RoutingStrategy strategy) {
        boolean consistentHash = strategy == LlmRegistry.RoutingStrategy.CONSISTENT_HASH;
        boolean roundRobin = strategy == LlmRegistry.RoutingStrategy.ROUND_ROBIN;
        boolean cyclic = cyclic(body.get("fallback_order"), roundRobin && previous.cyclic);
        if (cyclic && !roundRobin) throw new IllegalArgumentException("Cyclic fallback requires round_robin");
        var sources = sources(body.get("hash_on"), consistentHash ? previous.hashOn : List.of());
        if (!consistentHash && !sources.isEmpty()) throw invalid();
        var overrides = new LinkedHashMap<String, Integer>();
        for (var target : body.path("targets")) {
            var id = target.path("provider_id").textValue();
            var count = limit(target.get("retries"), previous.targetRetries.get(id));
            if (count != null) overrides.put(id, count);
        }
        return new LlmRoutingOptions(
                sources, limit(body.get("primary_retries"), previous.primaryRetries), overrides, cyclic);
    }

    private static boolean cyclic(JsonNode value, boolean fallback) {
        if (value == null) return fallback;
        if (value.isNull() || "registered".equals(value.stringValue(null))) return false;
        if ("cyclic".equals(value.stringValue(null))) return true;
        throw new IllegalArgumentException("Expected registered or cyclic fallback_order");
    }

    LlmRoutingOptions retain(List<LlmRegistry.Target> selected) {
        var retained = new LinkedHashMap<String, Integer>();
        for (var target : selected) {
            var count = targetRetries.get(target.providerId());
            if (count != null) retained.put(target.providerId(), count);
        }
        return new LlmRoutingOptions(hashOn, primaryRetries, retained, cyclic);
    }

    private static Integer limit(JsonNode node, Integer fallback) {
        if (node == null) return fallback;
        if (node.isNull()) return null;
        if (!node.isIntegralNumber() || !node.canConvertToInt()) throw invalid();
        return node.intValue();
    }

    private static void checkLimit(int count) {
        if (count < 0 || count > 5) throw new IllegalArgumentException("Target retries must be between 0 and 5");
    }

    private static List<Source> sources(JsonNode node, List<Source> fallback) {
        if (node == null) return fallback;
        if (node.isNull()) return List.of();
        if (!node.isArray() || node.size() > MAX_SOURCES) throw invalid();
        var values = new java.util.ArrayList<Source>();
        for (var source : node) {
            if (!source.path("type").isTextual()
                    || !Set.of("type", "name").containsAll(source.propertyNames())
                    || source.has("name") && !source.path("name").isTextual()) throw invalid();
            values.add(new Source(
                    source.get("type").textValue(), source.path("name").stringValue(null)));
        }
        return values;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid hash_on sources or target retries");
    }

    void write(ObjectNode json) {
        if (cyclic) json.put("fallback_order", "cyclic");
        if (primaryRetries != null) json.put("primary_retries", primaryRetries);
        if (!hashOn.isEmpty()) {
            var array = json.putArray("hash_on");
            for (var source : hashOn) {
                var item = array.addObject().put("type", source.type());
                if (source.name() != null) item.put("name", source.name());
            }
        }
    }

    public String toStorage() {
        return toStorage(null);
    }

    /** Health overrides share the routing revision and are removed when the check is disabled. */
    public String toStorage(LlmHealthPolicy health) {
        var background = health == null ? null : health.backgroundOptions();
        boolean customized = background != null && !background.isEmpty();
        var cooldown = health == null ? null : health.cooldownOptions();
        if (equals(DEFAULT) && !customized && cooldown == null) return null;
        var json = JSON.createObjectNode();
        write(json);
        if (customized) json.set("background_options", background);
        if (cooldown != null) json.set("cooldown_options", cooldown);
        var overrides = json.putObject("targets");
        targetRetries.forEach((id, count) -> overrides.put(id, count));
        return json.toString();
    }

    public static LlmRoutingOptions fromStorage(String value) {
        if (value == null) return DEFAULT;
        var json = JSON.readTree(value);
        if (!json.path("targets").isObject()) throw invalid();
        var overrides = new LinkedHashMap<String, Integer>();
        for (var entry : json.path("targets").properties()) {
            if (entry.getValue().isNull()) throw invalid();
            overrides.put(entry.getKey(), limit(entry.getValue(), null));
        }
        return new LlmRoutingOptions(
                sources(json.get("hash_on"), List.of()),
                limit(json.get("primary_retries"), null),
                overrides,
                cyclic(json.get("fallback_order"), false));
    }

    int retries(LlmRegistry.Route route) {
        var override = route.priority() == 0 ? primaryRetries : targetRetries.get(route.providerId());
        return override == null ? route.retryPolicy().sameTargetRetries() : override;
    }

    /** Never retain the raw key. Use only the same resolved address used for caller IP authorization. */
    String hashKey(GatewayRequest request, String credentialId, InetAddress address) {
        for (int i = 0; i < hashOn.size(); i++) {
            String value = sourceValue(hashOn.get(i), request, credentialId, address);
            if (value != null && !value.isEmpty()) return checkedHash(value);
        }
        return StableKeyHash.sha256("");
    }

    private static String sourceValue(Source source, GatewayRequest request, String credentialId, InetAddress address) {
        return switch (source.type()) {
            case "api_key" -> credentialId;
            case "client_ip" -> address == null ? null : address.getHostAddress();
            case "header" -> header(request.headerValues(source.name()));
            case "cookie" -> cookie(request.headerValues("cookie"), source.name());
            default -> throw invalid();
        };
    }

    private static String checkedHash(String value) {
        if (value.length() > MAX_KEY_CHARS) throw ambiguous();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 32 || c > 126 || c == ',') throw ambiguous();
        }
        return StableKeyHash.sha256(value);
    }

    private static String header(List<String> fields) {
        if (fields.size() > 1) throw ambiguous();
        return fields.isEmpty() ? null : LlmClientIp.trimOws(fields.getFirst());
    }

    private static String cookie(List<String> headers, String name) {
        String found = null;
        for (int i = 0; i < headers.size(); i++) {
            String field = headers.get(i);
            int start = 0;
            while (start < field.length()) {
                int end = field.indexOf(';', start);
                if (end < 0) end = field.length();
                while (start < end && ows(field.charAt(start))) start++;
                int eq = start + name.length();
                if (eq < end && field.charAt(eq) == '=' && field.startsWith(name, start)) {
                    // Empty matches still count as duplicates, even across Cookie fields.
                    if (found != null) throw ambiguous();
                    found = cookieValue(field, eq + 1, end);
                }
                start = end + 1;
            }
        }
        return found;
    }

    private static String cookieValue(String field, int start, int end) {
        // OWS is stripped from the pair, not from the start of the value after '='.
        while (end > start && ows(field.charAt(end - 1))) end--;
        if (end - start > MAX_KEY_CHARS) throw ambiguous();
        return field.substring(start, end);
    }

    private static boolean ows(char c) {
        return c == ' ' || c == '\t';
    }

    private static OpenAiApi.Failure ambiguous() {
        return OpenAiApi.Failure.invalid(null, "Expected one bounded routing key.");
    }
}

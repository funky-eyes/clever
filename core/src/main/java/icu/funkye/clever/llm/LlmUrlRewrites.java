package icu.funkye.clever.llm;

import com.google.re2j.Matcher;
import com.google.re2j.Pattern;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.Router;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Startup-only, ordered aliases for typed LLM operations and governed mounts on the shared HTTP listener. */
final class LlmUrlRewrites {
    static final String SETTING = "CLEVER_LLM_URL_REWRITES";
    private static final Set<String> FIELDS = Set.of("name", "hosts", "match", "rewrite");
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE");
    private static final Set<String> POST_TARGETS = Set.of(
            "/v1/chat/completions",
            "/v1/completions",
            "/v1/embeddings",
            "/v1/messages",
            "/v1/messages/count_tokens",
            "/v1/responses",
            "/v1/rerank",
            "/v1/decisions",
            "/v1/systemone");
    // Reserve additional namespaces without changing the existing mount contract when rewrites are off.
    private static final Set<String> PROTECTED = Set.of(
            "appbridge",
            "cache",
            "export",
            "grpc",
            "import",
            "prompts",
            "providers",
            "security",
            "v1beta1",
            "warm-up-mcp");
    private static final java.util.regex.Pattern CAPTURE =
            java.util.regex.Pattern.compile("\\$(?:\\{([a-zA-Z0-9_]+)}|([a-zA-Z0-9_]+))");

    private LlmUrlRewrites() {}

    static void configure(Router router, String value) {
        if (value == null || value.isBlank()) return;
        List<Rule> rules;
        try {
            if (value.length() > 65536) throw invalid();
            var input = OpenAiChatJson.JSON
                    .readerFor(JsonNode.class)
                    .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(value);
            if (!input.isArray() || input.size() > 32) throw invalid();
            var parsed = new ArrayList<Rule>(input.size());
            for (var item : input) parsed.add(rule(item));
            rules = List.copyOf(parsed);
        } catch (RuntimeException invalidConfiguration) {
            // Parser errors may quote operator input. Do not log or propagate it.
            throw invalid();
        }
        if (!rules.isEmpty()) router.configureLlmUrlRewrites(request -> select(rules, request));
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid " + SETTING);
    }

    private static Rule rule(JsonNode rule) {
        if (!rule.isObject() || !FIELDS.containsAll(rule.propertyNames())) throw invalid();
        if (rule.has("name")) {
            String name = rule.get("name").textValue();
            if (name == null
                    || name.isBlank()
                    || name.length() > 128
                    || name.chars().anyMatch(Character::isISOControl)) throw invalid();
        }
        var selector = OpenAiChatJson.JSON.createObjectNode();
        selector.set("hosts", rule.path("hosts"));
        var hosts = LlmPassthroughMatch.parse(selector);
        String match = rule.path("match").textValue();
        if (match == null
                || match.length() < 4
                || match.length() > 256
                || !match.startsWith("^/")
                || !match.endsWith("$")) throw invalid();
        var pattern = Pattern.compile(match);
        if (pattern.matcher("").matches()) throw invalid();
        String target = rule.path("rewrite").textValue();
        if (target == null || target.length() > 1024) throw invalid();
        if (POST_TARGETS.contains(target)) return new Rule(hosts, pattern, "POST", target, List.of());
        if (target.equals("/v1/models")) return new Rule(hosts, pattern, "GET", target, List.of());

        // A capture can only change the suffix. Validate the literal segments now and validate
        // the expanded path again before routing (including empty or adjacent captures).
        int slash = target.indexOf('/', 1);
        var captures = CAPTURE.matcher(target);
        var pieces = new ArrayList<Piece>();
        int start = 0;
        while (captures.find()) {
            if (slash < 0 || captures.start() < slash) throw invalid();
            String token = captures.group(1) == null ? captures.group(2) : captures.group(1);
            int group = Character.isDigit(token.charAt(0))
                    ? Integer.parseInt(token)
                    : pattern.namedGroups().getOrDefault(token, -1);
            if (group < 0 || group > pattern.groupCount()) throw invalid();
            pieces.add(new Piece(target.substring(start, captures.start()), group));
            start = captures.end();
        }
        if (!mountPath(captures.replaceAll("x"))) throw invalid();
        return new Rule(hosts, pattern, null, target.substring(start), List.copyOf(pieces));
    }

    private static boolean mountPath(String path) {
        if (!LlmPassthroughMatch.acceptsPath(path)) return false;
        int end = path.indexOf('/', 1);
        String root = path.substring(1, end < 0 ? path.length() : end);
        return !PROTECTED.contains(root.toLowerCase(Locale.ROOT));
    }

    private static String select(List<Rule> rules, GatewayRequest request) {
        String path = request.path();
        if (!METHODS.contains(request.method())
                || request.header("upgrade") != null
                || !path.equals(request.rawPath())
                || !mountPath(path)) return path;
        String host = LlmPassthroughMatch.requestHost(request.transportHosts());
        for (var rule : rules) {
            if (!rule.hosts.matches(host, path)) continue;
            var matched = rule.pattern.matcher(path);
            if (matched.matches()) return rule.expand(matched, request.method());
        }
        return path;
    }

    private record Piece(String text, int group) {}

    private record Rule(LlmPassthroughMatch hosts, Pattern pattern, String method, String suffix, List<Piece> pieces) {
        String expand(Matcher matched, String incomingMethod) {
            if (method != null) return method.equals(incomingMethod) ? suffix : null;
            if (pieces.isEmpty()) return suffix;
            var path = new StringBuilder();
            for (var piece : pieces) {
                path.append(piece.text);
                String value = matched.group(piece.group);
                if (value != null) path.append(value);
                if (path.length() > 1024) return null;
            }
            String result = path.append(suffix).toString();
            return mountPath(result) ? result : null;
        }
    }
}

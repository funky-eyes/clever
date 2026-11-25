package icu.funkye.clever.plugins.builtin;

import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginMode;
import icu.funkye.clever.plugins.ToolPostInvokeContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Regex-based secret detector for tool output, compatible with ContextForge binding fields. */
public final class SecretsDetection implements CleverPlugin {
    private static final int MAX_TEXT_SCAN = 1_000_000;
    private static final int MAX_NODES = 100_000;
    private static final Map<String, Pattern> DETECTORS = detectors();

    @Override
    public String name() {
        return "SecretsDetection";
    }

    @Override
    public String description() {
        return "Detects and optionally redacts common credentials and private keys in tool output";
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
        return Set.of(PluginHook.TOOL_POST_INVOKE);
    }

    @Override
    public Set<String> tags() {
        return Set.of("security", "secrets", "redaction");
    }

    @Override
    public PluginMode mode() {
        return PluginMode.DISABLED;
    }

    @Override
    public int priority() {
        return 40;
    }

    @Override
    public List<String> validateToolBindingConfig(JsonNode config) {
        try {
            Config.parse(config);
            return List.of();
        } catch (IllegalArgumentException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/plugins/builtin/SecretsDetection.java:72", invalid);
            return List.of(invalid.getMessage());
        }
    }

    @Override
    public PluginDecision onToolPostInvoke(ToolPostInvokeContext context, JsonNode configNode) {
        Config config = Config.parse(configNode);
        JsonNode result = context.result();
        if (result == null || result.isNull()) return PluginDecision.allow(result);
        ScanState state = new ScanState(MAX_NODES);
        JsonNode transformed = scanNode(result.deepCopy(), config, state);
        if (config.blockOnDetection() && state.findings >= config.minFindingsToBlock()) {
            return PluginDecision.deny("Secret material detected in tool output");
        }
        return PluginDecision.allow(config.redact() ? transformed : result);
    }

    private static JsonNode scanNode(JsonNode node, Config config, ScanState state) {
        if (node == null || state.remaining-- <= 0) return node;
        if (node.isTextual()) return scanText(node.textValue(), config, state);
        if (node.isArray()) {
            ArrayNode array = (ArrayNode) node;
            for (int i = 0; i < array.size(); i++) array.set(i, scanNode(array.get(i), config, state));
            return array;
        }
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            List<Map.Entry<String, JsonNode>> fields = new ArrayList<>();
            object.properties().iterator().forEachRemaining(fields::add);
            for (Map.Entry<String, JsonNode> field : fields)
                object.set(field.getKey(), scanNode(field.getValue(), config, state));
        }
        return node;
    }

    private static JsonNode scanText(String source, Config config, ScanState state) {
        if (source == null || source.length() > MAX_TEXT_SCAN) return StringNode.valueOf(source);
        String value = source;
        for (Map.Entry<String, Pattern> detector : DETECTORS.entrySet()) {
            if (!config.enabled().getOrDefault(detector.getKey(), false)) continue;
            Matcher matcher = detector.getValue().matcher(value);
            StringBuffer redacted = config.redact() ? new StringBuffer(value.length()) : null;
            boolean found = false;
            while (matcher.find()) {
                state.findings++;
                found = true;
                if (config.redact())
                    matcher.appendReplacement(redacted, Matcher.quoteReplacement(config.redactionText()));
            }
            if (found && config.redact()) {
                matcher.appendTail(redacted);
                value = redacted.toString();
            }
        }
        return StringNode.valueOf(value);
    }

    private static Map<String, Pattern> detectors() {
        LinkedHashMap<String, Pattern> patterns = new LinkedHashMap<>();
        patterns.put(
                "private_key_block",
                Pattern.compile(
                        "-----BEGIN (?:RSA |EC |OPENSSH |DSA )?PRIVATE KEY-----[\\s\\S]{16,}?-----END (?:RSA |EC |OPENSSH |DSA )?PRIVATE KEY-----"));
        patterns.put("aws_access_key_id", Pattern.compile("(?<![A-Z0-9])(?:AKIA|ASIA)[A-Z0-9]{16}(?![A-Z0-9])"));
        patterns.put("google_api_key", Pattern.compile("(?<![A-Za-z0-9_-])AIza[A-Za-z0-9_-]{35}(?![A-Za-z0-9_-])"));
        patterns.put("slack_token", Pattern.compile("(?<![A-Za-z0-9])xox[baprs]-[A-Za-z0-9-]{10,}(?![A-Za-z0-9])"));
        patterns.put(
                "jwt_like",
                Pattern.compile(
                        "(?<![A-Za-z0-9_-])eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}(?![A-Za-z0-9_-])"));
        patterns.put(
                "aws_secret_access_key",
                Pattern.compile(
                        "(?i)(?:aws[_-]?secret[_-]?(?:access[_-]?)?key|secret[_-]?access[_-]?key)\\s*[:=]\\s*[\\\"']?[A-Za-z0-9/+=]{40}[\\\"']?"));
        patterns.put("hex_secret_32", Pattern.compile("(?<![A-Fa-f0-9])[A-Fa-f0-9]{32,}(?![A-Fa-f0-9])"));
        patterns.put("base64_24", Pattern.compile("(?<![A-Za-z0-9+/])[A-Za-z0-9+/]{24,}={0,2}(?![A-Za-z0-9+/=])"));
        return Map.copyOf(patterns);
    }

    private static final class ScanState {
        private int remaining;
        private int findings;

        private ScanState(int remaining) {
            this.remaining = remaining;
        }
    }

    private record Config(
            Map<String, Boolean> enabled,
            boolean redact,
            String redactionText,
            boolean blockOnDetection,
            int minFindingsToBlock) {
        private static Config parse(JsonNode node) {
            if (node == null || !node.isObject()) throw new IllegalArgumentException("config must be a JSON object");
            LinkedHashMap<String, Boolean> enabled = new LinkedHashMap<>();
            for (String name : DETECTORS.keySet()) enabled.put(name, !"base64_24".equals(name));
            JsonNode enabledNode = node.get("enabled");
            if (enabledNode != null && !enabledNode.isNull()) {
                if (!enabledNode.isObject()) throw new IllegalArgumentException("enabled must be a JSON object");
                var fields = enabledNode.properties().iterator();
                while (fields.hasNext()) {
                    var field = fields.next();
                    if (!DETECTORS.containsKey(field.getKey()))
                        throw new IllegalArgumentException("unknown detector: " + field.getKey());
                    if (!field.getValue().isBoolean())
                        throw new IllegalArgumentException("enabled." + field.getKey() + " must be boolean");
                    enabled.put(field.getKey(), field.getValue().booleanValue());
                }
            }
            boolean redact = bool(node, "redact", true);
            String redactionText = text(node, "redaction_text", "[REDACTED]", 50);
            boolean block = bool(node, "block_on_detection", false);
            int minimum = integer(node, "min_findings_to_block", 1, 1, 10_000);
            return new Config(Map.copyOf(enabled), redact, redactionText, block, minimum);
        }
    }

    private static boolean bool(JsonNode node, String field, boolean fallback) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return fallback;
        if (!value.isBoolean()) throw new IllegalArgumentException(field + " must be boolean");
        return value.booleanValue();
    }

    private static String text(JsonNode node, String field, String fallback, int max) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return fallback;
        if (!value.isTextual()) throw new IllegalArgumentException(field + " must be a string");
        String parsed = value.asText();
        if (parsed.length() > max) throw new IllegalArgumentException(field + " exceeds " + max + " characters");
        return parsed;
    }

    private static int integer(JsonNode node, String field, int fallback, int min, int max) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return fallback;
        if (!value.canConvertToInt()) throw new IllegalArgumentException(field + " must be an integer");
        int parsed = value.intValue();
        if (parsed < min || parsed > max)
            throw new IllegalArgumentException(field + " must be between " + min + " and " + max);
        return parsed;
    }
}

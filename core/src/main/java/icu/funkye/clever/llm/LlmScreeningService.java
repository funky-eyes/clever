package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.LlmExternalChatInspector.Backend;

/** Non-secret, immutable, backend-specific policy. Credentials stay in the encrypted inspector column. */
sealed interface LlmScreeningService {
    Backend backend();

    String endpoint();

    void writeTo(ObjectNode node);

    default boolean supportsRedaction() {
        return false;
    }

    static LlmScreeningService parse(Backend backend, JsonNode input) {
        var options = ((ObjectNode) input).deepCopy();
        options.remove(List.of(
                "backend",
                "direction",
                "mode",
                "action",
                "timeout_ms",
                "fail_open",
                "output_fail_open",
                "input_messages"));
        LlmScreeningService service =
                switch (backend) {
                    case AZURE_CONTENT_SAFETY -> new Azure(required(options, "endpoint"), null);
                    case AZURE_CONTENT_SAFETY_TEXT_MODERATION ->
                        new Azure(required(options, "endpoint"), Moderation.parse(options));
                    case ALIYUN_TEXT_MODERATION ->
                        new Aliyun(
                                required(options, "region"), false, optional(options, "risk_level_threshold", "high"));
                    case ALIYUN_AI_GUARDRAIL ->
                        new Aliyun(required(options, "region"), true, optional(options, "service_level", "pro"));
                    case BEDROCK ->
                        new Bedrock(
                                required(options, "region"),
                                required(options, "guardrail_id"),
                                required(options, "guardrail_version"));
                    case PRESIDIO_PIPELINE ->
                        Presidio.parse(
                                options.remove("presidio"),
                                "block".equals(input.path("action").textValue()));
                    case CUSTOM -> Custom.parse(options);
                    case OPENAI_MODERATION -> OpenAi.parse(options.remove("moderation"));
                    default -> throw invalid();
                };
        if (!options.isEmpty()) throw invalid();
        return service;
    }

    record Presidio(
            String analyzer,
            String anonymizer,
            String language,
            String operator,
            String defaultAction,
            List<Entity> entities,
            BigDecimal threshold,
            boolean blockAll)
            implements LlmScreeningService {
        record Entity(String type, String action) {}

        public Presidio {
            entities = List.copyOf(entities);
            if (!language.matches("[a-z]{2}")
                    || !Set.of("replace", "redact", "mask", "hash").contains(operator)
                    || !Set.of("mask", "block").contains(defaultAction)) throw invalid();
        }

        static Presidio parse(JsonNode input, boolean blockAll) {
            if (!(input instanceof ObjectNode options)) throw invalid();
            String analyzer = httpsBase(required(options, "analyzer_url"));
            String anonymizer = httpsBase(required(options, "anonymizer_url"));
            String language = optional(options, "language", "en");
            String operator = optional(options, "operator", "replace");
            String defaultAction = optional(options, "default_action", "mask");
            var threshold = options.remove("score_threshold");
            var raw = options.remove("entities");
            if (!options.isEmpty() || threshold != null && !OpenAi.score(threshold)) throw invalid();
            var entities = new java.util.ArrayList<Entity>();
            if (raw != null) {
                if (!raw.isArray() || raw.size() > 32) throw invalid();
                var seen = new java.util.HashSet<String>();
                for (var entry : raw) {
                    if (!(entry instanceof ObjectNode fields)) throw invalid();
                    var type = required(fields, "type");
                    var action = optional(fields, "action", null);
                    if (!fields.isEmpty()
                            || !validEntity(type)
                            || !seen.add(type)
                            || action != null && !Set.of("mask", "block").contains(action)) throw invalid();
                    entities.add(new Entity(type, action));
                }
            }
            return new Presidio(
                    analyzer,
                    anonymizer,
                    language,
                    operator,
                    defaultAction,
                    entities,
                    threshold == null ? null : threshold.decimalValue().stripTrailingZeros(),
                    blockAll);
        }

        static boolean validEntity(String name) {
            return name != null && name.matches("[A-Z][A-Z0-9_]{0,63}");
        }

        boolean sameOrigin() {
            var first = URI.create(analyzer);
            var second = URI.create(anonymizer);
            return first.getHost().equalsIgnoreCase(second.getHost()) && port(first) == port(second);
        }

        private static int port(URI uri) {
            return uri.getPort() == -1 ? 443 : uri.getPort();
        }

        public Backend backend() {
            return Backend.PRESIDIO_PIPELINE;
        }

        public String endpoint() {
            return analyzer + "/analyze";
        }

        String anonymizerEndpoint() {
            return anonymizer + "/anonymize";
        }

        public boolean supportsRedaction() {
            return true;
        }

        public void writeTo(ObjectNode node) {
            var options = node.putObject("presidio")
                    .put("analyzer_url", analyzer)
                    .put("anonymizer_url", anonymizer)
                    .put("language", language)
                    .put("operator", operator)
                    .put("default_action", defaultAction);
            if (threshold != null) options.put("score_threshold", threshold);
            var entries = options.putArray("entities");
            for (var entity : entities) {
                var entry = entries.addObject().put("type", entity.type());
                if (entity.action() != null) entry.put("action", entity.action());
            }
        }
    }

    record OpenAi(String base, String model, Map<String, BigDecimal> thresholds) implements LlmScreeningService {
        private static final String DEFAULT = "https://api.openai.com/v1";

        public OpenAi {
            validateHttps(base);
            if (base.endsWith("/")
                    || base.contains("%")
                    || base.indexOf("//", 8) >= 0
                    || !model.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
                    || thresholds.size() > 32) throw invalid();
            thresholds = Map.copyOf(thresholds);
        }

        static OpenAi parse(JsonNode input) {
            if (!(input instanceof ObjectNode options)) throw invalid();
            String destination = optional(options, "endpoint", DEFAULT);
            if (destination.endsWith("/")) destination = destination.substring(0, destination.length() - 1);
            var model = optional(options, "model", "omni-moderation-latest");
            var values = options.remove("category_thresholds");
            if (!options.isEmpty()) throw invalid();
            var thresholds = new LinkedHashMap<String, BigDecimal>();
            if (values != null) {
                if (!values.isObject() || values.size() > 32) throw invalid();
                for (var field : values.properties()) {
                    var category = field.getKey();
                    var raw = field.getValue();
                    if (!category.matches("[a-z][a-z0-9_/-]{0,63}") || !score(raw)) throw invalid();
                    thresholds.put(category, raw.decimalValue().stripTrailingZeros());
                }
            }
            return new OpenAi(destination, model, thresholds);
        }

        static boolean score(JsonNode raw) {
            return raw.isNumber()
                    && Double.isFinite(raw.doubleValue())
                    && raw.decimalValue().signum() >= 0
                    && raw.decimalValue().compareTo(BigDecimal.ONE) <= 0;
        }

        public Backend backend() {
            return Backend.OPENAI_MODERATION;
        }

        public String endpoint() {
            return base + "/moderations";
        }

        public void writeTo(ObjectNode node) {
            var settings = node.putObject("moderation").put("endpoint", base).put("model", model);
            thresholds.forEach(settings.putObject("category_thresholds")::put);
        }
    }

    static String httpsBase(String value) {
        validateHttps(value);
        // URI.normalize can retain leading parent segments above the root.
        if (value.contains("%") || value.indexOf("//", 8) >= 0 || value.contains("/../") || value.endsWith("/.."))
            throw invalid();
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    private static void validateHttps(String endpoint) {
        URI uri;
        try {
            uri = URI.create(endpoint);
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
        if (endpoint.length() > 2048
                || !"https".equals(uri.getScheme())
                || uri.getHost() == null
                || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null
                || uri.getPort() == 0
                || uri.getPort() > 65535
                || !uri.normalize().equals(uri)) throw invalid();
    }

    record Custom(String endpoint, boolean includeModel) implements LlmScreeningService {
        static Custom parse(ObjectNode options) {
            var flag = options.remove("include_model");
            if (flag != null && !flag.isBoolean()) throw invalid();
            return new Custom(required(options, "endpoint"), flag != null && flag.booleanValue());
        }

        public Custom {
            validateHttps(endpoint);
        }

        public Backend backend() {
            return Backend.CUSTOM;
        }

        public boolean supportsRedaction() {
            return true;
        }

        public void writeTo(ObjectNode node) {
            node.put("endpoint", endpoint);
            if (includeModel) node.put("include_model", true);
        }
    }

    record Bedrock(String region, String id, String version) implements LlmScreeningService {
        public Bedrock {
            if (!region.matches("[a-z]{2}(?:-gov)?-[a-z]{2,16}-[1-9][0-9]?")
                    || !id.matches("[a-z0-9]{1,64}")
                    || !version.matches("DRAFT|[1-9][0-9]{0,7}")) throw invalid();
        }

        public Backend backend() {
            return Backend.BEDROCK;
        }

        public boolean supportsRedaction() {
            return true;
        }

        public String endpoint() {
            return "https://bedrock-runtime." + region + ".amazonaws.com/guardrail/" + id + "/version/" + version
                    + "/apply";
        }

        public void writeTo(ObjectNode node) {
            node.put("region", region).put("guardrail_id", id).put("guardrail_version", version);
        }
    }

    record Aliyun(String region, boolean ai, String level) implements LlmScreeningService {
        public Aliyun {
            if (!region.matches("[a-z]{2}-[a-z][a-z0-9-]{0,31}")
                    || !(ai ? Set.of("basic", "pro") : Set.of("low", "medium", "high")).contains(level))
                throw invalid();
        }

        public Backend backend() {
            return ai ? Backend.ALIYUN_AI_GUARDRAIL : Backend.ALIYUN_TEXT_MODERATION;
        }

        public boolean supportsRedaction() {
            return ai;
        }

        public String endpoint() {
            return "https://green-cip." + region + ".aliyuncs.com/";
        }

        public void writeTo(ObjectNode node) {
            node.put("region", region).put(ai ? "service_level" : "risk_level_threshold", level);
        }
    }

    record Azure(String endpoint, Moderation moderation) implements LlmScreeningService {
        private static final Pattern RESOURCE =
                Pattern.compile("https://[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?[.]cognitiveservices[.]azure[.]com");

        public Azure {
            if (!RESOURCE.matcher(endpoint).matches()) throw invalid();
        }

        public Backend backend() {
            return moderation == null ? Backend.AZURE_CONTENT_SAFETY : Backend.AZURE_CONTENT_SAFETY_TEXT_MODERATION;
        }

        public void writeTo(ObjectNode node) {
            node.put("endpoint", endpoint);
            if (moderation != null) moderation.writeTo(node);
        }
    }

    record Moderation(
            String outputType,
            List<String> categories,
            int threshold,
            Map<String, Integer> thresholds,
            List<String> blocklists,
            boolean halt,
            String textSource) {
        private static final List<String> CATEGORIES = List.of("Hate", "Sexual", "SelfHarm", "Violence");

        public Moderation {
            categories = List.copyOf(categories);
            thresholds = Map.copyOf(thresholds);
            blocklists = List.copyOf(blocklists);
            if (!Set.of("FourSeverityLevels", "EightSeverityLevels").contains(outputType)
                    || categories.isEmpty()
                    || !CATEGORIES.containsAll(categories)
                    || !categories.containsAll(thresholds.keySet())
                    || !Set.of("concatenate_user_content", "concatenate_all_content")
                            .contains(textSource)) throw invalid();
        }

        static Moderation parse(ObjectNode node) {
            var categories = node.has("categories") ? names(node.remove("categories"), 4) : CATEGORIES;
            int threshold = node.has("severity_threshold") ? severity(node.remove("severity_threshold")) : 2;
            var thresholds = new LinkedHashMap<String, Integer>();
            var overrides = node.remove("severity_threshold_by_category");
            if (overrides != null) {
                if (!overrides.isObject()) throw invalid();
                overrides.properties().forEach(e -> thresholds.put(e.getKey(), severity(e.getValue())));
            }
            var blocklists =
                    node.has("blocklist_names") ? names(node.remove("blocklist_names"), 32) : List.<String>of();
            var halt = node.remove("halt_on_blocklist_hit");
            if (halt != null && !halt.isBoolean()) throw invalid();
            return new Moderation(
                    optional(node, "output_type", "FourSeverityLevels"),
                    categories,
                    threshold,
                    thresholds,
                    blocklists,
                    halt != null && halt.booleanValue(),
                    optional(node, "text_source", "concatenate_user_content"));
        }

        void writeTo(ObjectNode node) {
            node.put("output_type", outputType)
                    .put("severity_threshold", threshold)
                    .put("halt_on_blocklist_hit", halt)
                    .put("text_source", textSource);
            categories.forEach(node.putArray("categories")::add);
            thresholds.forEach(node.putObject("severity_threshold_by_category")::put);
            blocklists.forEach(node.putArray("blocklist_names")::add);
        }

        private static List<String> names(JsonNode node, int max) {
            if (!node.isArray() || node.size() > max) throw invalid();
            var values = new java.util.LinkedHashSet<String>();
            for (var name : node) {
                if (!name.isTextual()
                        || !name.textValue().matches("[A-Za-z0-9_-]{1,64}")
                        || !values.add(name.textValue())) throw invalid();
            }
            return List.copyOf(values);
        }

        static int severity(JsonNode node) {
            if (!node.isIntegralNumber() || !node.canConvertToInt() || node.intValue() < 0 || node.intValue() > 7)
                throw invalid();
            return node.intValue();
        }
    }

    private static String required(ObjectNode node, String field) {
        var value = node.remove(field);
        if (value == null || !value.isTextual()) throw invalid();
        return value.textValue();
    }

    private static String optional(ObjectNode node, String field, String fallback) {
        return node.has(field) ? required(node, field) : fallback;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid external Chat inspector configuration.");
    }
}

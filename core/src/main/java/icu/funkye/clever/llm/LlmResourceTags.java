package icu.funkye.clever.llm;

import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

public final class LlmResourceTags {
    public static final String PROVIDER_CONDITION_PREFIX = "provider_key_tag:";
    public static final String ACCOUNT_CONDITION_PREFIX = "provider_account_tag:";
    private static final int MAX_TAGS = 32;
    private static final int MAX_VALUE_LENGTH = 128;
    private static final Pattern KEY = Pattern.compile("[a-z][a-z0-9_]{0,62}");
    private static final JsonMapper JSON = JsonMapper.builderWithJackson2Defaults()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private LlmResourceTags() {}

    public static Map<String, String> immutable(Map<String, String> tags) {
        return immutable(tags, MAX_TAGS);
    }

    static Map<String, String> immutable(Map<String, String> tags, int max) {
        if (tags == null || tags.size() > max)
            throw new IllegalArgumentException("Expected at most " + max + " resource tags");
        if (tags.isEmpty()) return Map.of();
        var result = new TreeMap<String, String>();
        tags.forEach((key, value) -> {
            if (!validKey(key)) throw new IllegalArgumentException("Invalid resource tag key");
            if (!validValue(value)) throw new IllegalArgumentException("Invalid resource tag value");
            result.put(key, value);
        });
        return Collections.unmodifiableMap(result);
    }

    public static boolean validKey(String key) {
        return key != null && KEY.matcher(key).matches();
    }

    public static boolean validValue(String value) {
        return value != null
                && !value.isEmpty()
                && value.codePointCount(0, value.length()) <= MAX_VALUE_LENGTH
                && !whitespace(value.codePointAt(0))
                && !whitespace(value.codePointBefore(value.length()))
                && value.codePoints()
                        .noneMatch(cp -> Character.isISOControl(cp) || Character.getType(cp) == Character.SURROGATE);
    }

    private static boolean whitespace(int cp) {
        return Character.isWhitespace(cp) || Character.isSpaceChar(cp);
    }

    public static Map<String, String> read(JsonNode node) {
        if (!node.isObject() || node.size() > MAX_TAGS)
            throw new IllegalArgumentException("Expected an object of at most 32 resource tags");
        var tags = new TreeMap<String, String>();
        for (var entry : node.properties()) {
            if (!entry.getValue().isTextual())
                throw new IllegalArgumentException("Expected string resource tag values");
            tags.put(entry.getKey(), entry.getValue().textValue());
        }
        return immutable(tags);
    }

    public static Map<String, String> fromStorage(String json) {
        return json == null ? Map.of() : read(JSON.readTree(json));
    }

    public static String toStorage(Map<String, String> tags) {
        return tags.isEmpty() ? null : JSON.writeValueAsString(tags);
    }
}

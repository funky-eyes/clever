package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

public record LlmRoutingTags(List<String> primary, Map<String, List<String>> targets) {
    static final String HEADER = "x-aisix-routing-tags";
    private static final int MAX_TAGS = 32;
    private static final int MAX_TAG_LENGTH = 128;
    static final LlmRoutingTags EMPTY = new LlmRoutingTags(List.of(), Map.of());

    public LlmRoutingTags {
        primary = normalize(primary);
        var snapshot = new LinkedHashMap<String, List<String>>();
        targets.forEach((provider, tags) -> {
            var normalized = normalize(tags);
            if (!normalized.isEmpty()) snapshot.put(provider, normalized);
        });
        targets = Map.copyOf(snapshot);
    }

    public static LlmRoutingTags fromStorage(String input) {
        if (input == null) return EMPTY;
        var node = JSON.readTree(input);
        if (!node.isObject() || !node.path("targets").isObject())
            throw new IllegalArgumentException("Invalid persisted routing tags");
        var targets = new LinkedHashMap<String, List<String>>();
        node.path("targets")
                .properties()
                .forEach(entry -> targets.put(entry.getKey(), parse(entry.getValue(), List.of())));
        return new LlmRoutingTags(parse(node.get("primary"), List.of()), targets);
    }

    boolean isEmpty() {
        return primary.isEmpty() && targets.isEmpty();
    }

    public String toStorage() {
        if (isEmpty()) return null;
        var node = JSON.createObjectNode();
        primary.forEach(node.putArray("primary")::add);
        var entries = node.putObject("targets");
        targets.forEach((provider, tags) -> tags.forEach(entries.putArray(provider)::add));
        return node.toString();
    }

    static List<String> parse(JsonNode input, List<String> fallback) {
        if (input == null) return fallback;
        if (input.isNull()) return List.of();
        if (!input.isArray() || input.size() > MAX_TAGS) throw invalid();
        var tags = new ArrayList<String>(input.size());
        for (var value : input) {
            if (!value.isTextual()) throw invalid();
            tags.add(value.textValue());
        }
        return normalize(tags);
    }

    static List<String> headers(List<String> values) {
        var tags = new ArrayList<String>();
        for (var value : values) {
            for (var tag : value.split(",", -1)) {
                if (tags.size() >= MAX_TAGS) throw invalid();
                if (!tag.isBlank()) tags.add(tag.strip());
            }
        }
        return normalize(tags);
    }

    private static List<String> normalize(List<String> tags) {
        if (tags.size() > MAX_TAGS) throw invalid();
        var normalized = new LinkedHashSet<String>();
        for (var tag : tags) {
            if (tag == null
                    || tag.isBlank()
                    || tag.length() > MAX_TAG_LENGTH
                    || tag.chars().anyMatch(c -> c < 32 || c > 126 || c == ',')) throw invalid();
            normalized.add(tag.strip());
        }
        return List.copyOf(normalized);
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Routing tags must be printable ASCII values of 1 to 128 characters");
    }

    Predicate<LlmRegistry.Route> selection(List<String> requested) {
        if (isEmpty()) return route -> true;
        var selected = Set.copyOf(requested);
        if (overlaps(primary, selected) || targets.values().stream().anyMatch(tags -> overlaps(tags, selected)))
            return route -> overlaps(tags(route), selected);
        if (primary.contains("default") || targets.values().stream().anyMatch(tags -> tags.contains("default")))
            return route -> tags(route).contains("default");
        return route -> requested.isEmpty();
    }

    private List<String> tags(LlmRegistry.Route route) {
        return route.priority() == 0 ? primary : targets.getOrDefault(route.providerId(), List.of());
    }

    private static boolean overlaps(List<String> tags, Set<String> requested) {
        return tags.stream().anyMatch(requested::contains);
    }
}

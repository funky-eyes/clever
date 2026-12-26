package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Dispatch override for one target of an automatic stateless Responses alias. */
public enum LlmResponsesSurface {
    AUTO("auto"),
    NATIVE("native"),
    BRIDGE("bridge");

    private final String wire;

    LlmResponsesSurface(String wire) {
        this.wire = wire;
    }

    static LlmResponsesSurface read(JsonNode input, LlmResponsesSurface previous) {
        if (input == null) return previous;
        if (input.isTextual()) {
            for (var surface : values()) if (surface.wire.equals(input.textValue())) return surface;
        }
        throw new IllegalArgumentException("Expected an auto, native, or bridge Responses surface");
    }

    void write(ObjectNode output, String field) {
        if (this != AUTO) output.put(field, wire);
    }

    boolean supports(LlmRegistry.Capability capability, String adapter, String providerModel) {
        if (this != AUTO && capability != LlmRegistry.Capability.RESPONSES_AUTO) return false;
        return switch (this) {
            case AUTO -> true;
            case NATIVE -> LlmRegistry.supportsModel(adapter, LlmRegistry.Capability.RESPONSES, providerModel);
            case BRIDGE -> LlmRegistry.supportsModel(adapter, LlmRegistry.Capability.RESPONSES_BRIDGE, providerModel);
        };
    }

    static boolean nativeAdapter(String adapter) {
        // Automatic selection keeps Azure on Chat unless the operator explicitly selects native.
        return "openai".equals(adapter);
    }

    public record Policy(LlmResponsesSurface primary, Map<String, LlmResponsesSurface> targets) {
        static final Policy DEFAULT = new Policy(AUTO, Map.of());

        public Policy {
            Objects.requireNonNull(primary);
            var active = new LinkedHashMap<String, LlmResponsesSurface>();
            targets.forEach((provider, choice) -> {
                if (choice != AUTO) active.put(provider, choice);
            });
            targets = Map.copyOf(active);
            if (targets.size() > LlmRegistry.MAX_FALLBACKS)
                throw new IllegalArgumentException("Too many Responses surface overrides");
        }

        LlmResponsesSurface get(String provider) {
            return targets.getOrDefault(provider, AUTO);
        }

        public LlmResponsesSurface select(int priority, String provider) {
            return priority == 0 ? primary : get(provider);
        }

        Policy retain(List<LlmRegistry.Target> selected) {
            var retained = new LinkedHashMap<String, LlmResponsesSurface>();
            for (var target : selected) {
                var surface = targets.get(target.providerId());
                if (surface != null) retained.put(target.providerId(), surface);
            }
            return new Policy(primary, retained);
        }

        public String toStorage() {
            if (equals(DEFAULT)) return null;
            var root = JSON.createObjectNode();
            primary.write(root, "primary");
            var entries = root.putObject("targets");
            targets.forEach((provider, surface) -> surface.write(entries, provider));
            return root.toString();
        }

        public static Policy fromStorage(String value) {
            if (value == null) return DEFAULT;
            var node = JSON.readTree(value);
            if (!node.isObject() || !node.path("targets").isObject())
                throw new IllegalArgumentException("Invalid persisted Responses surfaces");
            var targets = new LinkedHashMap<String, LlmResponsesSurface>();
            node.path("targets")
                    .properties()
                    .forEach(entry -> targets.put(entry.getKey(), read(entry.getValue(), AUTO)));
            return new Policy(read(node.get("primary"), AUTO), targets);
        }
    }
}

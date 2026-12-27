package icu.funkye.clever.llm;

import icu.funkye.clever.routing.RequestBinding;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Translation policy for mid-conversation instructions on an individual Chat target. */
public enum LlmInstructionPolicy {
    LEGACY("legacy"),
    PRESERVE("preserve"),
    AS_USER("as_user");

    private static final RequestBinding<LlmInstructionPolicy> CURRENT = new RequestBinding<>();

    static LlmInstructionPolicy current() {
        return java.util.Objects.requireNonNullElse(CURRENT.current(), LEGACY);
    }

    <T> T call(java.util.concurrent.Callable<T> action) throws Exception {
        return CURRENT.call(this, action);
    }

    private final String wire;

    LlmInstructionPolicy(String wire) {
        this.wire = wire;
    }

    static LlmInstructionPolicy read(JsonNode input, LlmInstructionPolicy previous) {
        if (input == null) return previous;
        if (input.isTextual()) {
            for (var policy : values()) if (policy.wire.equals(input.textValue())) return policy;
        }
        throw new IllegalArgumentException("Expected a legacy, preserve, or as_user instruction policy");
    }

    void write(ObjectNode output, String field) {
        if (this != LEGACY) output.put(field, wire);
    }

    public record Policy(LlmInstructionPolicy primary, Map<String, LlmInstructionPolicy> targets) {
        static final Policy DEFAULT = new Policy(LEGACY, Map.of());

        public Policy {
            Objects.requireNonNull(primary);
            var active = new LinkedHashMap<String, LlmInstructionPolicy>();
            targets.forEach((provider, choice) -> {
                if (choice != LEGACY) active.put(provider, choice);
            });
            targets = Map.copyOf(active);
            if (targets.size() > LlmRegistry.MAX_FALLBACKS)
                throw new IllegalArgumentException("Too many instruction policy overrides");
        }

        LlmInstructionPolicy get(String provider) {
            return targets.getOrDefault(provider, LEGACY);
        }

        public LlmInstructionPolicy select(int priority, String provider) {
            return priority == 0 ? primary : get(provider);
        }

        Policy retain(List<LlmRegistry.Target> selected) {
            var retained = new LinkedHashMap<String, LlmInstructionPolicy>();
            for (var target : selected) {
                var policy = targets.get(target.providerId());
                if (policy != null) retained.put(target.providerId(), policy);
            }
            return new Policy(primary, retained);
        }

        public String toStorage() {
            if (equals(DEFAULT)) return null;
            var root = JSON.createObjectNode();
            primary.write(root, "primary");
            var entries = root.putObject("targets");
            targets.forEach((provider, policy) -> policy.write(entries, provider));
            return root.toString();
        }

        public static Policy fromStorage(String value) {
            if (value == null) return DEFAULT;
            var node = JSON.readTree(value);
            if (!node.isObject() || !node.path("targets").isObject())
                throw new IllegalArgumentException("Invalid persisted instruction policies");
            var targets = new LinkedHashMap<String, LlmInstructionPolicy>();
            node.path("targets")
                    .properties()
                    .forEach(entry -> targets.put(entry.getKey(), read(entry.getValue(), LEGACY)));
            return new Policy(read(node.get("primary"), LEGACY), targets);
        }
    }
}

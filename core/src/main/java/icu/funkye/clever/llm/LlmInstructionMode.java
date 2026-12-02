package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Placement of translated instructions on a Chat Completions target. */
public enum LlmInstructionMode {
    DEFAULT(null),
    PRESERVE("preserve"),
    AS_USER("as_user");

    private final String wire;

    LlmInstructionMode(String wire) {
        this.wire = wire;
    }

    static LlmInstructionMode read(JsonNode value, LlmInstructionMode previous) {
        if (value == null) return previous;
        if (value.isNull()) return DEFAULT;
        if (value.isTextual()) {
            if (PRESERVE.wire.equals(value.textValue())) return PRESERVE;
            if (AS_USER.wire.equals(value.textValue())) return AS_USER;
        }
        throw new IllegalArgumentException("Expected preserve or as_user for mid-conversation instructions");
    }

    void write(ObjectNode out, String key) {
        if (wire != null) out.put(key, wire);
    }

    public boolean supported(LlmRegistry.Capability capability, String adapter) {
        return this == DEFAULT
                || LlmRegistry.openAiChatWire(adapter)
                        && (capability == LlmRegistry.Capability.CHAT
                                || capability == LlmRegistry.Capability.RESPONSES_BRIDGE
                                || capability == LlmRegistry.Capability.RESPONSES_AUTO);
    }

    public record Policy(LlmInstructionMode primary, Map<String, LlmInstructionMode> targets) {
        public static final Policy DEFAULT = new Policy(LlmInstructionMode.DEFAULT, Map.of());

        public Policy {
            java.util.Objects.requireNonNull(primary);
            var present = new LinkedHashMap<String, LlmInstructionMode>();
            targets.forEach((id, mode) -> {
                if (mode != LlmInstructionMode.DEFAULT) present.put(id, mode);
            });
            targets = Map.copyOf(present);
        }

        LlmInstructionMode get(String provider) {
            return targets.getOrDefault(provider, LlmInstructionMode.DEFAULT);
        }

        public LlmInstructionMode select(int priority, String provider) {
            return priority == 0 ? primary : get(provider);
        }

        Policy retain(List<LlmRegistry.Target> retained) {
            var modes = new LinkedHashMap<String, LlmInstructionMode>();
            for (var target : retained) modes.put(target.providerId(), get(target.providerId()));
            return new Policy(primary, modes);
        }

        public String toStorage() {
            if (equals(DEFAULT)) return null;
            var body = JSON.createObjectNode();
            primary.write(body, "primary");
            if (!targets.isEmpty()) {
                var fallbacks = body.putObject("targets");
                targets.forEach((id, mode) -> mode.write(fallbacks, id));
            }
            return body.toString();
        }

        public static Policy fromStorage(String value) {
            if (value == null) return DEFAULT;
            var json = JSON.readTree(value);
            if (!json.isObject() || !Set.of("primary", "targets").containsAll(json.propertyNames()))
                throw new IllegalArgumentException("Invalid stored instruction modes");
            var modes = new LinkedHashMap<String, LlmInstructionMode>();
            var fallbacks = json.get("targets");
            if (fallbacks != null) {
                if (!fallbacks.isObject() || fallbacks.size() > LlmRegistry.MAX_FALLBACKS)
                    throw new IllegalArgumentException("Invalid stored instruction targets");
                fallbacks
                        .properties()
                        .forEach(
                                entry -> modes.put(entry.getKey(), read(entry.getValue(), LlmInstructionMode.DEFAULT)));
            }
            return new Policy(read(json.get("primary"), LlmInstructionMode.DEFAULT), modes);
        }
    }
}

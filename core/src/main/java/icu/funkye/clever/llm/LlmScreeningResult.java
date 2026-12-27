package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

/** A block is never downgraded to a redaction, even on a policy allowing rewrites. */
record LlmScreeningResult(boolean blocked, List<BitSet> spans, List<String> replacements) {
    static LlmScreeningResult verdict(List<String> texts, boolean block) {
        return new LlmScreeningResult(
                block,
                texts.stream()
                        .map(text -> LlmExternalChatInspector.decision(text, block))
                        .toList(),
                List.of());
    }

    static LlmScreeningResult masks(List<BitSet> spans) {
        return new LlmScreeningResult(false, spans, List.of());
    }

    static LlmScreeningResult rewrite(List<String> texts, JsonNode output, String key) {
        if (!output.isArray() || output.size() != texts.size()) return verdict(texts, true);
        var replacements = new ArrayList<String>(texts.size());
        var spans = new ArrayList<BitSet>(texts.size());
        int available = LlmExternalChatInspector.MAX_TEXT_UNITS;
        var encoder = StandardCharsets.UTF_8.newEncoder();
        boolean changed = false;
        for (int i = 0; i < texts.size(); i++) {
            var field = key == null ? output.get(i) : output.get(i).path(key);
            if (!field.isTextual()) return verdict(texts, true);
            String value = field.textValue();
            available -= value.length();
            if (available < 0 || value.isEmpty() || !encoder.canEncode(value)) return verdict(texts, true);
            boolean replace = !value.equals(texts.get(i));
            changed |= replace;
            spans.add(LlmExternalChatInspector.decision(texts.get(i), replace));
            replacements.add(value);
        }
        return changed ? new LlmScreeningResult(false, spans, replacements) : verdict(texts, true);
    }

    @Override
    public String toString() {
        return "LlmScreeningResult[blocked=" + blocked + "]";
    }
}

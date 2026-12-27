package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.LlmScreeningResult.verdict;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Convert attributed code point ranges into replacements only after validating the whole verdict. */
final class LakeraMask {
    private static final Pattern PII = Pattern.compile("pii/[A-Za-z0-9_-]{1,64}");
    private static final int LIMIT = 128;

    private LakeraMask() {}

    private record Finding(int slot, int start, int end, String type) {}

    static LlmScreeningResult apply(JsonNode response, List<String> texts) {
        var breakdown = response.path("breakdown");
        var payload = response.path("payload");
        if (response.has("error")
                || !breakdown.isArray()
                || breakdown.size() > LIMIT
                || !payload.isArray()
                || payload.isEmpty()
                || payload.size() > LIMIT) return verdict(texts, true);
        var required = new HashSet<String>();
        for (var item : breakdown) {
            var detected = item.path("detected");
            if (!detected.isBoolean()) return verdict(texts, true);
            if (!detected.booleanValue()) continue;
            String type = item.path("detector_type").stringValue("");
            if (!PII.matcher(type).matches()) return verdict(texts, true);
            required.add(type);
        }
        var seen = new HashSet<String>();
        var findings = new ArrayList<Finding>();
        for (var item : payload) {
            int slot = integer(item.path("message_id"));
            int from = integer(item.path("start"));
            int to = integer(item.path("end"));
            String type = item.path("detector_type").stringValue("");
            if (slot < 0 || slot >= texts.size() || from < 0 || to <= from || !required.contains(type))
                return verdict(texts, true);
            findings.add(new Finding(slot, from, to, type));
            seen.add(type);
        }
        if (!seen.equals(required)) return verdict(texts, true);

        // Advance in the unmodified text. Reject overlaps instead of letting a
        // replacement change the coordinates of another detector's finding.
        findings.sort(Comparator.comparingInt(Finding::slot).thenComparingInt(Finding::start));
        int index = 0;
        var values = JSON.createArrayNode();
        for (int slot = 0; slot < texts.size(); slot++) {
            String text = texts.get(slot);
            int count = text.codePointCount(0, text.length());
            var masked = new StringBuilder();
            int position = 0;
            int offset = 0;
            while (index < findings.size() && findings.get(index).slot() == slot) {
                var finding = findings.get(index++);
                if (finding.start() < position || finding.end() > count) return verdict(texts, true);
                int begin = text.offsetByCodePoints(offset, finding.start() - position);
                masked.append(text, offset, begin)
                        .append("[MASKED ")
                        .append(finding.type().substring(4).toUpperCase(Locale.ROOT))
                        .append(']');
                offset = text.offsetByCodePoints(begin, finding.end() - finding.start());
                position = finding.end();
            }
            values.add(masked.append(text, offset, text.length()).toString());
        }
        return LlmScreeningResult.rewrite(texts, values, null);
    }

    private static int integer(JsonNode n) {
        return n.isIntegralNumber() && n.canConvertToInt() ? n.intValue() : -1;
    }
}

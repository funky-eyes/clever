package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static icu.funkye.clever.llm.LlmExternalChatInspector.Unavailable;
import static icu.funkye.clever.llm.LlmScreeningResult.verdict;
import static icu.funkye.clever.llm.LlmScreeningService.Presidio;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Two-phase inspection. No text goes to the anonymizer until every field has cleared the block rules. */
final class PresidioInspection {
    private PresidioInspection() {}

    static LlmScreeningResult inspect(
            Presidio service, String credential, List<String> texts, LlmScreeningClient.Exchange exchange)
            throws Exception {
        var headers = credential == null
                ? Map.of("Accept", "application/json")
                : Map.of("Accept", "application/json", "Authorization", "Bearer " + credential);
        var fields = new ArrayList<ArrayNode>(texts.size());
        boolean found = false;
        for (var text : texts) {
            var sanitized = JSON.createArrayNode();
            fields.add(sanitized);
            if (text.isBlank()) continue;
            var input = JSON.createObjectNode().put("text", text).put("language", service.language());
            if (!service.entities().isEmpty()) {
                var names = input.putArray("entities");
                service.entities().forEach(entity -> names.add(entity.type()));
            }
            if (service.threshold() != null) input.put("score_threshold", service.threshold());
            var hits = exchange.json(service.endpoint(), headers, input);
            if (hits.size() > 128) throw new Unavailable();
            int size = text.codePointCount(0, text.length());
            for (var hit : hits) {
                String type = hit.path("entity_type").textValue();
                if (!Presidio.validEntity(type)) throw new Unavailable();
                if (service.blockAll() || blocks(service, type)) return verdict(texts, true);
                int start = position(hit.path("start"));
                int end = position(hit.path("end"));
                var score = hit.path("score");
                if (start < 0 || end <= start || end > size || !LlmScreeningService.OpenAi.score(score))
                    throw new Unavailable();
                // Discard recognizer metadata, analysis explanations and any additional fields.
                sanitized
                        .addObject()
                        .put("entity_type", type)
                        .put("start", start)
                        .put("end", end)
                        .set("score", score);
                found = true;
            }
        }
        if (!found) return verdict(texts, false);
        var output = JSON.createArrayNode();
        for (int i = 0; i < texts.size(); i++) {
            var text = texts.get(i);
            var hits = fields.get(i);
            if (hits.isEmpty()) {
                output.add(text);
                continue;
            }
            var input = JSON.createObjectNode().put("text", text);
            input.set("analyzer_results", hits);
            var op = input.putObject("anonymizers").putObject("DEFAULT").put("type", service.operator());
            switch (service.operator()) {
                case "mask" ->
                    op.put("masking_char", "*")
                            .put("chars_to_mask", maskWidth(hits))
                            .put("from_end", false);
                case "hash" -> op.put("hash_type", "sha256");
            }
            var result = exchange.json(service.anonymizerEndpoint(), headers, input);
            var field = result.path("text");
            if (!field.isString()) throw new Unavailable();
            String replacement = field.stringValue();
            if (replacement.equals(text)) return verdict(texts, true);
            // An altered prefix or suffix alone cannot qualify as redaction.
            for (var hit : hits) {
                int start = text.offsetByCodePoints(0, hit.path("start").intValue());
                int end = text.offsetByCodePoints(0, hit.path("end").intValue());
                if (replacement.contains(text.substring(start, end))) return verdict(texts, true);
            }
            output.add(replacement);
        }
        return LlmScreeningResult.rewrite(texts, output, null);
    }

    private static int maskWidth(ArrayNode hits) {
        int width = 512;
        for (var hit : hits)
            width = Math.max(
                    width, hit.path("end").intValue() - hit.path("start").intValue());
        return width;
    }

    private static boolean blocks(Presidio service, String type) {
        for (var entity : service.entities()) {
            if (!entity.type().equals(type)) continue;
            return "block".equals(entity.action() == null ? service.defaultAction() : entity.action());
        }
        if (!service.entities().isEmpty()) throw new Unavailable();
        return "block".equals(service.defaultAction());
    }

    private static int position(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToInt()) throw new Unavailable();
        return value.intValue();
    }
}

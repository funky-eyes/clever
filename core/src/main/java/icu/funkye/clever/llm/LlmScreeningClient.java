package icu.funkye.clever.llm;

import org.apache.hc.core5.http.ContentType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static icu.funkye.clever.llm.LlmChatGuardrails.Direction;
import static icu.funkye.clever.llm.LlmExternalChatInspector.Unavailable;
import static icu.funkye.clever.llm.LlmScreeningResult.verdict;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Converts bounded text projections to vendor requests. Every call shares the outer authorization and deadline. */
final class LlmScreeningClient {
    private LlmScreeningClient() {}

    @FunctionalInterface
    interface Exchange {
        JsonNode send(String url, Map<String, String> headers, byte[] body, ContentType type) throws Exception;

        default JsonNode json(String url, Map<String, String> headers, ObjectNode body) throws Exception {
            return send(url, headers, JSON.writeValueAsBytes(body), ContentType.APPLICATION_JSON);
        }
    }

    static LlmScreeningResult inspect(
            LlmScreeningService service,
            Direction direction,
            String credential,
            List<String> texts,
            String requestedModel,
            Exchange exchange)
            throws Exception {
        return switch (service) {
            case LlmScreeningService.Presidio pipeline ->
                PresidioInspection.inspect(pipeline, credential, texts, exchange);
            case LlmScreeningService.OpenAi openAi -> moderate(openAi, credential, texts, exchange);
            case LlmScreeningService.Azure azure -> azure(azure, credential, texts, exchange);
            case LlmScreeningService.Custom custom ->
                custom(custom, direction, credential, texts, requestedModel, exchange);
            case LlmScreeningService.Bedrock bedrock -> bedrock(bedrock, direction, credential, texts, exchange);
            case LlmScreeningService.Aliyun aliyun ->
                AliyunInspection.inspect(aliyun, direction, Keys.parse(credential, false), texts, exchange);
        };
    }

    static void validateCredential(LlmScreeningService service, String credential) {
        if (service instanceof LlmScreeningService.Presidio pipeline && !pipeline.sameOrigin())
            throw new IllegalArgumentException("A shared Presidio credential requires one HTTPS origin.");
        if (service instanceof LlmScreeningService.Aliyun) Keys.parse(credential, false);
        else if (service instanceof LlmScreeningService.Bedrock && credential.startsWith("{"))
            Keys.parse(credential, true);
        else LlmExternalChatInspector.validateCredential(credential);
    }

    record Keys(String id, String secret, String session) {
        static Keys parse(String raw, boolean aws) {
            try {
                if (raw.length() > 8192) throw new IllegalArgumentException();
                JsonNode node = LlmExternalChatInspector.readJson(raw);
                var fields = aws
                        ? Set.of("access_key_id", "secret_access_key", "session_token")
                        : Set.of("access_key_id", "secret_access_key");
                if (!node.isObject() || !fields.containsAll(node.propertyNames())) throw new IllegalArgumentException();
                var id = node.path("access_key_id").textValue();
                if (id == null || !id.matches("[A-Za-z0-9]{8,128}")) throw new IllegalArgumentException();
                return new Keys(
                        id,
                        value(node, "secret_access_key"),
                        node.has("session_token") ? value(node, "session_token") : null);
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("Invalid external Chat inspector credential.");
            }
        }

        private static String value(JsonNode node, String key) {
            var text = node.path(key).textValue();
            if (text == null) throw new IllegalArgumentException();
            LlmExternalChatInspector.validateCredential(text);
            return text;
        }

        @Override
        public String toString() {
            return "Keys[redacted]";
        }
    }

    private static Map<String, String> bearer(String key) {
        return Map.of("Accept", "application/json", "Authorization", "Bearer " + key);
    }

    private static LlmScreeningResult moderate(
            LlmScreeningService.OpenAi service, String credential, List<String> texts, Exchange exchange)
            throws Exception {
        String input = String.join("\n", texts);
        if (input.length() > LlmExternalChatInspector.MAX_TEXT_UNITS) throw new Unavailable();
        var body = JSON.createObjectNode().put("model", service.model()).put("input", input);
        var result = exchange.json(service.endpoint(), bearer(credential), body);
        var results = result.path("results");
        if (!results.isArray() || results.size() != 1) throw new Unavailable();
        var verdict = results.path(0);
        var flagged = verdict.path("flagged");
        boolean incomplete = !flagged.isBoolean() || result.hasNonNull("error");
        if (service.thresholds().isEmpty()) {
            if (flagged.isBoolean() && flagged.booleanValue()) return verdict(texts, true);
        } else {
            var scores = verdict.path("category_scores");
            // A positive finding wins even if a sibling score is missing and fail-open is enabled.
            for (var threshold : service.thresholds().entrySet()) {
                var score = scores.path(threshold.getKey());
                if (!LlmScreeningService.OpenAi.score(score)) incomplete = true;
                else if (score.decimalValue().compareTo(threshold.getValue()) >= 0) return verdict(texts, true);
            }
        }
        if (incomplete) throw new Unavailable();
        return verdict(texts, false);
    }

    private static LlmScreeningResult custom(
            LlmScreeningService.Custom service,
            Direction direction,
            String credential,
            List<String> texts,
            String requestedModel,
            Exchange exchange)
            throws Exception {
        var body = JSON.createObjectNode().put("direction", direction == Direction.INPUT ? "input" : "output");
        if (service.includeModel()) {
            if (requestedModel == null || requestedModel.isBlank()) throw new Unavailable();
            body.put("model", requestedModel);
        }
        texts.forEach(body.putArray("segments")::add);
        var result = exchange.json(service.endpoint(), bearer(credential), body);
        String decision = result.path("decision").stringValue("");
        return switch (decision) {
            case "allow" -> {
                if (result.size() != 1) throw new Unavailable();
                yield verdict(texts, false);
            }
            case "block" -> verdict(texts, true);
            case "rewrite" ->
                result.size() == 2
                        ? LlmScreeningResult.rewrite(texts, result.path("segments"), null)
                        : verdict(texts, true);
            default -> throw new Unavailable();
        };
    }

    private static LlmScreeningResult azure(
            LlmScreeningService.Azure service, String key, List<String> texts, Exchange exchange) throws Exception {
        var moderation = service.moderation();
        String operation = moderation == null ? "shieldPrompt" : "analyze";
        String url = service.endpoint() + "/contentsafety/text:" + operation + "?api-version=2024-09-01";
        var headers = Map.of("Accept", "application/json", "Ocp-Apim-Subscription-Key", key);
        for (String chunk : chunks(texts, 10000, 256)) {
            var body = JSON.createObjectNode();
            if (moderation == null) body.put("userPrompt", chunk).putArray("documents");
            else {
                body.put("text", chunk)
                        .put("outputType", moderation.outputType())
                        .put("haltOnBlocklistHit", moderation.halt());
                moderation.categories().forEach(body.putArray("categories")::add);
                moderation.blocklists().forEach(body.putArray("blocklistNames")::add);
            }
            var result = exchange.json(url, headers, body);
            if (moderation == null ? attack(result) : violates(moderation, result)) return verdict(texts, true);
            if (result.has("error")) throw new Unavailable();
        }
        return verdict(texts, false);
    }

    static List<String> chunks(List<String> texts, int size, int overlap) {
        String value = String.join("\n", texts);
        var chunks = new ArrayList<String>();
        int count = value.codePointCount(0, value.length());
        int start = 0;
        while (count > size) {
            int end = value.offsetByCodePoints(start, size);
            chunks.add(value.substring(start, end));
            start = value.offsetByCodePoints(end, -overlap);
            count -= size - overlap;
        }
        chunks.add(value.substring(start));
        return chunks;
    }

    private static boolean attack(JsonNode response) {
        // A confirmed attack takes precedence over incomplete companion fields,
        // including when an operator opted into fail-open for service outages.
        var prompt = response.at("/userPromptAnalysis/attackDetected");
        if (prompt.isBoolean() && prompt.booleanValue()) return true;
        boolean invalid = !prompt.isBoolean();
        var documents = response.get("documentsAnalysis");
        if (documents != null) {
            if (!documents.isArray()) throw new Unavailable();
            for (var document : documents) {
                var attack = document.path("attackDetected");
                if (!attack.isBoolean()) invalid = true;
                else if (attack.booleanValue()) return true;
            }
        }
        if (invalid) throw new Unavailable();
        return false;
    }

    private static boolean violates(LlmScreeningService.Moderation policy, JsonNode reply) {
        var hits = reply.get("blocklistsMatch");
        if (hits != null && hits.isArray() && !hits.isEmpty()) return true;
        boolean invalid = hits != null && !hits.isNull() && !hits.isArray();
        var analyses = reply.path("categoriesAnalysis");
        if (!analyses.isArray()) throw new Unavailable();
        var remaining = new HashSet<>(policy.categories());
        for (var entry : analyses) {
            String name = entry.path("category").stringValue("");
            if (!remaining.remove(name)) invalid = true;
            try {
                int severity = LlmScreeningService.Moderation.severity(entry.path("severity"));
                if (policy.categories().contains(name)
                        && severity >= policy.thresholds().getOrDefault(name, policy.threshold())) return true;
            } catch (IllegalArgumentException malformed) {
                invalid = true;
            }
        }
        if (invalid || !remaining.isEmpty()) throw new Unavailable();
        return false;
    }

    private static LlmScreeningResult bedrock(
            LlmScreeningService.Bedrock service,
            Direction direction,
            String credential,
            List<String> texts,
            Exchange exchange)
            throws Exception {
        var body = JSON.createObjectNode().put("source", direction.name());
        var content = body.putArray("content");
        for (String text : texts) content.addObject().putObject("text").put("text", text);
        byte[] data = JSON.writeValueAsBytes(body);
        Map<String, String> headers;
        if (credential.startsWith("{")) {
            var keys = Keys.parse(credential, true);
            headers = BedrockSigV4.headers(
                    URI.create(service.endpoint()),
                    data,
                    service.region(),
                    keys.id(),
                    keys.secret(),
                    keys.session(),
                    "application/json",
                    Instant.now());
        } else headers = bearer(credential);
        var result = exchange.send(service.endpoint(), headers, data, ContentType.APPLICATION_JSON);
        return switch (result.path("action").stringValue("")) {
            case "NONE" -> {
                if (result.has("error")) throw new Unavailable();
                yield verdict(texts, false);
            }
            case "GUARDRAIL_INTERVENED" ->
                !result.has("error") && anonymizedOnly(result.path("assessments"))
                        ? LlmScreeningResult.rewrite(texts, result.path("outputs"), "text")
                        : verdict(texts, true);
            default -> throw new Unavailable();
        };
    }

    // A replacement is safe only if each finding explicitly reports PII anonymization.
    private static boolean anonymizedOnly(JsonNode assessments) {
        if (!assessments.isArray() || assessments.isEmpty()) return false;
        boolean masked = false;
        for (var assessment : assessments) {
            if (!assessment.isObject()
                    || !Set.of("sensitiveInformationPolicy", "invocationMetrics")
                            .containsAll(assessment.propertyNames())) return false;
            var info = assessment.path("sensitiveInformationPolicy");
            if (!info.isObject() || !Set.of("piiEntities", "regexes").containsAll(info.propertyNames())) return false;
            for (var entry : info.properties()) {
                if (!entry.getValue().isArray()) return false;
                for (var item : entry.getValue()) {
                    if (!"ANONYMIZED".equals(item.path("action").textValue())) return false;
                    masked = true;
                }
            }
        }
        return masked;
    }
}

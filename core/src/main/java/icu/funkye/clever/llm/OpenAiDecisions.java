package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.Set;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.whole;

/** Buffered OpenAI Decisions and the text-only TypeSafe System One projection. */
final class OpenAiDecisions {
    private static final int MAX_TEXT = 1024 * 1024;
    private static final Set<String> QUESTION_TYPES = Set.of("predicate", "choice", "score");
    // Allow rounding in probabilities reported by compatible providers.
    private static final double PROBABILITY_TOLERANCE = 0.001;

    record Request(ObjectNode body, ObjectNode nativeQuestions) {
        boolean systemOne() {
            return nativeQuestions != null;
        }
    }

    record Result(ObjectNode body, LlmUsageStore.Counts counts) implements OpenAiChatAdapter.JsonResult {}

    private OpenAiDecisions() {}

    static ObjectNode object(byte[] bytes) {
        try {
            return OpenAiChatJson.requestObject(bytes);
        } catch (NumberFormatException | ArithmeticException invalidDecimal) {
            return null;
        }
    }

    static Request request(byte[] bytes, boolean systemOne) {
        var raw = object(bytes);
        if (raw == null) throw Failure.invalid(null, "Expected a single UTF-8 JSON object.");
        fields(
                raw,
                systemOne
                        ? Set.of("model", "state", "questions")
                        : Set.of("model", "input", "questions", "safety_identifier"),
                null);
        if (!text(raw.path("model"), 128) || raw.path("model").asString().isBlank())
            throw Failure.invalid("model", "Expected a model alias.");
        var body = JSON.createObjectNode().put("model", raw.path("model").textValue());
        var input = raw.path(systemOne ? "state" : "input");
        if (!text(input, 10 * MAX_TEXT) && (systemOne || !messages(input)))
            throw Failure.invalid(systemOne ? "state" : "input", "Expected text or supported Decisions text messages.");
        body.set("input", input);
        if (raw.has("safety_identifier")) {
            var safety = raw.get("safety_identifier");
            if (!safety.isNull() && !text(safety, 128))
                throw Failure.invalid("safety_identifier", "Expected a string up to 128 characters.");
            body.set("safety_identifier", safety);
        }
        var source = raw.path("questions");
        if ((systemOne ? !source.isObject() : !source.isArray()) || source.isEmpty() || source.size() > 400)
            throw invalidQuestions();
        var questions = body.putArray("questions");
        if (systemOne) {
            for (var item : source.properties()) {
                var question = fromSystemOne(item.getKey(), item.getValue());
                validateQuestion(question);
                questions.add(question);
            }
        } else {
            for (var question : source) {
                validateQuestion(question);
                questions.add(question);
            }
        }
        return new Request(body, systemOne ? (ObjectNode) source : null);
    }

    private static boolean messages(JsonNode input) {
        if (!input.isArray() || input.isEmpty() || input.size() > 1024) return false;
        for (var message : input) {
            if (!message.isObject()
                    || !Set.of("type", "role", "content").containsAll(message.propertyNames())
                    || message.has("type")
                            && !"message".equals(message.path("type").textValue())) return false;
            var role = message.path("role").asString("");
            if (!Set.of("developer", "system", "user", "assistant").contains(role)) return false;
            var content = message.path("content");
            if (text(content, 10 * MAX_TEXT)) continue;
            if (!content.isArray() || content.isEmpty() || content.size() > 1024) return false;
            String type = "assistant".equals(role) ? "output_text" : "input_text";
            for (var part : content) {
                if (!part.isObject()
                        || !Set.of("text", "type").containsAll(part.propertyNames())
                        || !type.equals(part.path("type").textValue())
                        || !text(part.path("text"), 10 * MAX_TEXT)) return false;
            }
        }
        return true;
    }

    private static ObjectNode fromSystemOne(String name, JsonNode question) {
        if (name.isEmpty() || name.length() > 1024) throw invalidQuestions();
        fields(question, Set.of("type", "instructions", "criteria"), "questions");
        var type = question.path("type").asString("");
        var result = JSON.createObjectNode()
                .put("type", type.equals("noul") ? "predicate" : type)
                .put("name", name);
        var criteria = question.path("criteria");
        var instructions = question.path("instructions");
        if (!instructions.isMissingNode() && !instructions.isNull() && !text(instructions, MAX_TEXT))
            throw invalidQuestions();
        String prompt = instructions.isTextual() ? instructions.textValue() : "";
        switch (type) {
            case "noul" -> {
                if (!criteria.isMissingNode() && !criteria.isNull()) {
                    fields(criteria, Set.of("true", "false"), "questions");
                    for (var key : new String[] {"true", "false"}) {
                        var description = criteria.get(key);
                        if (description == null || description.isNull()) continue;
                        if (!text(description, MAX_TEXT)) throw invalidQuestions();
                        prompt +=
                                (prompt.isEmpty() ? "" : "\n") + "Answer " + key + " when: " + description.textValue();
                    }
                }
                if (prompt.isBlank()) throw invalidQuestions();
            }
            case "choice" -> {
                if (!criteria.isObject() || criteria.size() < 2 || criteria.size() > 255) throw invalidQuestions();
                var choices = result.putArray("choices");
                for (var option : criteria.properties()) {
                    var choice = choices.addObject().put("value", option.getKey());
                    if (!option.getValue().isNull()) choice.set("description", option.getValue());
                }
                if (prompt.isBlank()) prompt = "Which choice best fits the input?";
            }
            case "score" -> {
                if (!criteria.isArray() || criteria.size() < 2 || criteria.size() > 10) throw invalidQuestions();
                var levels = result.putArray("levels");
                for (var label : criteria) levels.addObject().set("label", label);
                if (prompt.isBlank()) prompt = "Which score level best fits the input?";
            }
            default -> throw invalidQuestions();
        }
        return result.put("instructions", prompt);
    }

    private static void validateQuestion(JsonNode q) {
        String type = q.path("type").asString("");
        if (!QUESTION_TYPES.contains(type)
                || !text(q.path("instructions"), MAX_TEXT)
                || q.has("name") && !text(q.get("name"), 1024)) throw invalidQuestions();
        boolean choice = type.equals("choice");
        if (type.equals("predicate")) {
            fields(q, Set.of("type", "instructions", "name"), "questions");
            return;
        }
        String optionsField = choice ? "choices" : "levels";
        fields(q, Set.of("type", "instructions", "name", optionsField), "questions");
        var options = q.path(optionsField);
        if (!options.isArray() || options.size() < 2 || options.size() > (choice ? 255 : 10)) throw invalidQuestions();
        var seen = new HashSet<JsonNode>();
        String key = choice ? "value" : "label";
        for (var option : options) {
            fields(option, Set.of(key, "description"), "questions");
            var value = option.path(key);
            if (!text(value, MAX_TEXT) && !(choice && value.isBoolean())
                    || choice && !seen.add(value)
                    || option.has("description") && !text(option.get("description"), MAX_TEXT))
                throw invalidQuestions();
        }
    }

    private static boolean text(JsonNode value, int max) {
        return value.isTextual() && value.textValue().length() <= max;
    }

    private static void fields(JsonNode value, Set<String> allowed, String field) {
        if (!value.isObject() || !allowed.containsAll(value.propertyNames()))
            throw Failure.invalid(field, "Unsupported decision request field or shape.");
    }

    private static Failure invalidQuestions() {
        return Failure.invalid("questions", "Invalid decision question, instructions or options.");
    }

    static Result response(byte[] bytes, String alias, Request request) {
        return response(object(bytes), alias, request);
    }

    static Result response(ObjectNode upstream, String alias, Request request) {
        if (upstream == null
                || upstream.hasNonNull("error")
                || !text(upstream.path("model"), 1024)
                || upstream.path("model").asString().isBlank()) throw Failure.provider();
        var questions = request.body().get("questions");
        var answers = upstream.path("answers");
        if (!answers.isArray() || answers.size() != questions.size()) throw Failure.provider();
        var body = JSON.createObjectNode().put("model", alias);
        boolean systemOne = request.systemOne();
        var ordered = systemOne ? null : body.putArray("answers");
        var keyed = systemOne ? body.putObject("answers") : null;
        for (int i = 0; i < questions.size(); i++) {
            var q = questions.get(i);
            var answer = answers.get(i);
            var name = answer.get("name");
            var expected = q.get("name");
            if (name == null || (expected == null ? !name.isNull() : !expected.equals(name))) throw Failure.provider();
            var result = project(q, answer, systemOne);
            if (systemOne) {
                if (result != null) keyed.set(expected.textValue(), result);
            } else {
                result.set("name", name);
                ordered.add(result);
            }
        }
        var source = upstream.path("usage");
        validateUsageDetails(source);
        var counts = OpenAiResponses.usage(source, body);
        if (counts == null) throw Failure.provider();
        if (systemOne)
            body.putObject("usage").put("input_tokens", counts.input()).put("output_tokens", counts.output());
        return new Result(body, counts);
    }

    private static ObjectNode project(JsonNode q, JsonNode answer, boolean systemOne) {
        var type = answer.path("type").asString("");
        if ("refusal".equals(type))
            return systemOne ? null : JSON.createObjectNode().put("type", type);
        if (!type.equals(q.path("type").textValue())) throw Failure.provider();
        var result = JSON.createObjectNode().put("type", type);
        if (type.equals("predicate")) {
            if (systemOne) result.put("type", "noul");
            result.set(systemOne ? "noul" : "probability", probability(answer, "probability"));
            return result;
        }
        result.set("confidence", probability(answer, "confidence"));
        boolean choice = type.equals("choice");
        var options = q.get(choice ? "choices" : "levels");
        var probabilities = answer.path("probabilities");
        if (!probabilities.isArray() || probabilities.size() != options.size()) throw Failure.provider();
        var distribution = systemOne ? result.putObject("probabilities") : null;
        var ordered = systemOne ? null : result.putArray("probabilities");
        var legend = systemOne && !choice ? result.putObject("legend") : null;
        var allowed = new HashSet<JsonNode>();
        if (choice) for (var option : options) allowed.add(option.get("value"));
        var seen = new HashSet<JsonNode>();
        double mass = 0, mean = 0, best = -1, selected = -1;
        for (var item : probabilities) {
            var value = item.get("value");
            var prob = probability(item, "probability");
            if (value == null || !seen.add(value)) throw Failure.provider();
            ObjectNode target = ordered == null ? null : ordered.addObject();
            if (target != null) {
                target.set("value", value);
                target.set("probability", prob);
            }
            double p = prob.doubleValue();
            mass += p;
            if (choice) {
                if (!allowed.contains(value)) throw Failure.provider();
                if (distribution != null) distribution.set(value.textValue(), prob);
                if (value.equals(answer.get("choice"))) selected = p;
                best = Math.max(best, p);
            } else {
                if (!whole(value) || value.longValue() >= options.size()) throw Failure.provider();
                int index = value.intValue();
                var label = options.get(index).get("label");
                if (!label.equals(item.get("label"))) throw Failure.provider();
                if (target != null) target.set("label", label);
                if (distribution != null) {
                    String key = Integer.toString(index);
                    legend.set(key, label);
                    distribution.set(key, prob);
                }
                mean += index * p;
            }
        }
        if (Math.abs(mass - 1) > PROBABILITY_TOLERANCE) throw Failure.provider();
        if (choice) {
            if (selected < 0 || selected + PROBABILITY_TOLERANCE < best) throw Failure.provider();
            result.set("choice", answer.get("choice"));
        } else {
            var score = answer.path("score");
            if (!range(score, options.size() - 1)
                    || Math.abs(mean - score.doubleValue()) > PROBABILITY_TOLERANCE * options.size())
                throw Failure.provider();
            result.set("score", score);
        }
        return result;
    }

    private static JsonNode probability(JsonNode node, String field) {
        var value = node.path(field);
        if (!range(value, 1)) throw Failure.provider();
        return value;
    }

    private static boolean range(JsonNode node, int max) {
        return node.isNumber()
                && node.decimalValue().signum() >= 0
                && node.decimalValue().compareTo(BigDecimal.valueOf(max)) <= 0;
    }

    private static void validateUsageDetails(JsonNode usage) {
        if (!usage.isObject()) throw Failure.provider();
        var inputs = usage.get("input_tokens_details");
        var outputs = usage.get("output_tokens_details");
        if (inputs != null) {
            if (!inputs.isObject()) throw Failure.provider();
            var read = inputs.get("cached_tokens");
            var writes = inputs.get("cache_write_tokens");
            if (read != null && !whole(read)
                    || writes != null
                            && (!whole(writes)
                                    || !whole(usage.path("input_tokens"))
                                    || writes.longValue()
                                            > usage.path("input_tokens").longValue()
                                                    - (read == null ? 0 : read.longValue()))) throw Failure.provider();
        }
        if (outputs != null
                && (!outputs.isObject() || outputs.has("reasoning_tokens") && !whole(outputs.get("reasoning_tokens"))))
            throw Failure.provider();
    }
}

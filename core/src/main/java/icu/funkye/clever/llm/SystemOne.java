package icu.funkye.clever.llm;

import icu.funkye.clever.llm.OpenAiApi.Failure;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.StringJoiner;
import java.util.stream.IntStream;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.llm.OpenAiChatJson.whole;

/** Text-only System One conversion. Preserve original keyed rubrics on native-to-native requests. */
final class SystemOne {
    static final String OPEN_ROUTER = "openrouter";

    private SystemOne() {}

    static URI endpoint(String adapter, URI base) {
        return switch (adapter) {
            case LlmNativeClassifier.TYPESAFE -> {
                LlmNativeClassifier.validateBase(adapter, base);
                yield base.resolve("/v1/systemone");
            }
            case AzureOpenAi.ADAPTER -> {
                AzureOpenAi.version(base);
                yield base.resolve("/providers/microsoft/v1/systemone");
            }
            case OPEN_ROUTER -> {
                boolean hosted = "https".equals(base.getScheme())
                        && "openrouter.ai".equals(base.getHost())
                        && (base.getPort() == -1 || base.getPort() == 443);
                boolean fixture = "http".equals(base.getScheme())
                        && VertexLlm.loopback(base)
                        && base.getPort() > 0
                        && base.getPort() <= 65535;
                if (!(hosted || fixture)
                        || base.getRawUserInfo() != null
                        || base.getRawFragment() != null
                        || base.getRawQuery() != null
                        || !Set.of("/api/v1", "/api/v1/").contains(base.getRawPath()))
                    throw new IllegalArgumentException("Invalid OpenRouter System One URL");
                yield base.resolve("/api/v1/systemone");
            }
            default -> throw new IllegalArgumentException("Unsupported System One provider");
        };
    }

    static boolean supports(OpenAiDecisions.Request input) {
        if (input.body().hasNonNull("safety_identifier")) return false;
        // Distinct boolean and string values can collapse to the same JSON object key.
        for (var question : input.body().path("questions")) {
            var keys = new HashSet<String>();
            for (var choice : question.path("choices"))
                if (!keys.add(choice.path("value").asString())) return false;
        }
        return true;
    }

    private static List<String> names(JsonNode questions) {
        var seen = new LinkedHashSet<String>();
        for (var q : questions) {
            if (!q.has("name") || !seen.add(q.get("name").textValue()))
                return IntStream.range(0, questions.size())
                        .mapToObj(Integer::toString)
                        .toList();
        }
        return List.copyOf(seen);
    }

    static ObjectNode request(OpenAiDecisions.Request input, String model) {
        if (!supports(input)) throw Failure.invalid(null, "The request requires an OpenAI Decisions target.");
        var result = JSON.createObjectNode().put("model", model);
        var state = input.body().get("input");
        if (state.isTextual()) result.set("state", state);
        else {
            var joined = new StringJoiner("\n\n");
            for (var message : state) {
                var content = message.get("content");
                if (content.isTextual()) joined.add(content.textValue());
                else for (var part : content) joined.add(part.get("text").textValue());
            }
            result.put("state", joined.toString());
        }
        if (input.systemOne()) {
            result.set("questions", input.nativeQuestions());
            return result;
        }
        var source = input.body().get("questions");
        var names = names(source);
        var questions = result.putObject("questions");
        int i = 0;
        for (var q : source) {
            var question = questions.putObject(names.get(i++));
            question.set("instructions", q.get("instructions"));
            String type = q.get("type").textValue();
            if ("predicate".equals(type)) question.put("type", "noul");
            else if ("choice".equals(type)) {
                var criteria = question.put("type", "choice").putObject("criteria");
                for (var item : q.get("choices")) criteria.set(item.get("value").asString(), item.get("description"));
            } else {
                var criteria = question.put("type", "score").putArray("criteria");
                for (var item : q.get("levels")) criteria.add(label(item));
            }
        }
        return result;
    }

    private static String label(JsonNode level) {
        String label = level.get("label").textValue();
        return level.has("description")
                ? label + ": " + level.get("description").textValue()
                : label;
    }

    static OpenAiDecisions.Result response(byte[] bytes, String alias, OpenAiDecisions.Request input) {
        var root = OpenAiDecisions.object(bytes);
        if (root == null || root.hasNonNull("error")) throw Failure.provider();
        var answers = root.path("answers");
        var questions = input.body().get("questions");
        if (!answers.isObject() || answers.size() != questions.size()) throw Failure.provider();
        var names = names(questions);
        var normalized = root.putArray("answers");
        int i = 0;
        for (var q : questions) {
            var answer = answers.path(names.get(i++));
            var type = answer.path("type").stringValue("");
            var target = normalized.addObject();
            target.set("name", q.get("name"));
            if ("refusal".equals(type)) target.put("type", "refusal");
            else if ("noul".equals(type)) target.put("type", "predicate").set("probability", answer.get("noul"));
            else {
                if (!type.equals(q.get("type").textValue())) throw Failure.provider();
                target.put("type", type);
                target.set("confidence", answer.get("confidence"));
                distribution(q, answer, target, "choice".equals(type));
            }
        }
        var usage = root.path("usage");
        var prompt = usage.path("input_tokens");
        var completion = usage.path("output_tokens");
        if (!whole(prompt) || !whole(completion) || completion.longValue() > Long.MAX_VALUE - prompt.longValue())
            throw Failure.provider();
        if (!usage.has("total_tokens"))
            ((ObjectNode) usage).put("total_tokens", prompt.longValue() + completion.longValue());
        // Reuse the strict Decisions validator for counts, ranges, selected values and distribution mass.
        return OpenAiDecisions.response(root, alias, input);
    }

    private static void distribution(JsonNode q, JsonNode answer, ObjectNode target, boolean choice) {
        var options = q.path(choice ? "choices" : "levels");
        var probs = answer.path("probabilities");
        if (!probs.isObject() || probs.size() != options.size()) throw Failure.provider();
        var legend = answer.path("legend");
        if (!choice && (!legend.isObject() || legend.size() != options.size())) throw Failure.provider();
        if (choice && !answer.path("choice").isTextual()) throw Failure.provider();
        if (!choice) target.set("score", answer.get("score"));
        var values = target.putArray("probabilities");
        int index = 0;
        for (var option : options) {
            var entry = values.addObject();
            String key;
            if (choice) {
                var value = option.get("value");
                key = value.asString();
                entry.set("value", value);
                if (key.equals(answer.get("choice").textValue())) target.set("choice", value);
            } else {
                key = Integer.toString(index);
                if (!label(option).equals(legend.path(key).stringValue(null))) throw Failure.provider();
                entry.put("value", index++).set("label", option.get("label"));
            }
            entry.set("probability", probs.get(key));
        }
    }
}

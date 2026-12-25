package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static icu.funkye.clever.llm.LlmHeadroomTranscript.MARKER;
import static icu.funkye.clever.llm.LlmHeadroomTranscript.RETRIEVE;
import static icu.funkye.clever.llm.LlmHeadroomTranscript.Wire;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** A reversible turn may append only results for its own registered retrieval hashes. */
record LlmHeadroomTurn(String id, Wire wire, Set<String> hashes) {
    static final int MAX_ROUNDS = 8;
    private static final int MAX_CALLS = 16;

    static boolean eligible(ObjectNode body, Wire wire) {
        // Injected retrieval uses modern tools; never mix it with legacy functions.
        if (wire == Wire.CHAT && body.hasNonNull("functions")) return false;
        var tools = body.path("tools");
        var choice = body.path("tool_choice");
        if (body.path("stream").asBoolean(false)
                || body.hasNonNull("previous_response_id")
                || body.path("store").asBoolean(false)
                || body.path("n").asInt(1) != 1
                || body.has("response_format")
                || OpenAiChatLogprobs.requested(body)
                || tools.size() >= 128
                || !(OpenAiTools.absent(choice)
                        || "auto".equals(choice.stringValue(null))
                        || "auto".equals(choice.path("type").stringValue(null)))
                || (wire == Wire.RESPONSES
                        && !tools.isEmpty()
                        && body.path("parallel_tool_calls").asBoolean(true))) return false;
        for (var tool : tools) {
            if (RETRIEVE.equals(tool.path("name").stringValue(null))
                    || RETRIEVE.equals(tool.path("function").path("name").stringValue(null))) return false;
        }
        return true;
    }

    void installTool(ObjectNode request, JsonNode offered) {
        JsonNode definition = null;
        for (var tool : offered) {
            if (wire == Wire.MESSAGES
                    ? RETRIEVE.equals(tool.path("name").stringValue(null))
                    : RETRIEVE.equals(tool.path("function").path("name").stringValue(null))) {
                if (definition != null) throw LlmHeadroom.invalid();
                definition = tool;
            }
        }
        if (definition == null) throw LlmHeadroom.invalid();
        var specification = wire == Wire.MESSAGES ? definition : definition.path("function");
        var schema = specification.path(wire == Wire.MESSAGES ? "input_schema" : "parameters");
        if (!schema.isObject()
                || !"object".equals(schema.path("type").stringValue(null))
                || JSON.writeValueAsBytes(specification).length > 16_384
                || (wire != Wire.MESSAGES
                        && !"function".equals(definition.path("type").stringValue(null)))) throw LlmHeadroom.invalid();
        var tool = JSON.createObjectNode();
        var output =
                switch (wire) {
                    case MESSAGES -> tool;
                    case CHAT -> tool.put("type", "function").putObject("function");
                    case RESPONSES -> tool.put("type", "function");
                };
        output.put("name", RETRIEVE);
        if (specification.path("description").isTextual()) output.set("description", specification.get("description"));
        output.set(wire == Wire.MESSAGES ? "input_schema" : "parameters", schema);
        if (!OpenAiChatJson.wellFormedJsonStrings(tool)) throw LlmHeadroom.invalid();
        var tools = request.has("tools") ? (ArrayNode) request.get("tools") : request.putArray("tools");
        tools.add(tool);
    }

    ObjectNode responseForSidecar(ObjectNode provider) {
        if (wire != Wire.RESPONSES) return provider;
        var response = JSON.createObjectNode().put("object", "chat.completion").set("id", provider.get("id"));
        var choice = response.putArray("choices").addObject().put("index", 0);
        var message = choice.putObject("message").put("role", "assistant");
        var text = new StringBuilder();
        var tools = JSON.createArrayNode();
        for (var item : provider.path("output")) {
            if ("function_call".equals(item.path("type").stringValue(null))) {
                var call = tools.addObject().put("type", "function").set("id", item.get("call_id"));
                var function = call.putObject("function");
                function.set("name", item.get("name"));
                function.set("arguments", item.get("arguments"));
            } else if (OpenAiResponses.matches(item.path("type"), "message")) {
                for (var part : item.path("content")) {
                    if (part.path("text").isTextual())
                        text.append(part.path("text").stringValue(null));
                }
            }
        }
        if (text.isEmpty()) message.putNull("content");
        else message.put("content", text.toString());
        if (!tools.isEmpty()) message.set("tool_calls", tools);
        choice.put("finish_reason", tools.isEmpty() ? "stop" : "tool_calls");
        response.set("usage", provider.get("usage"));
        return response;
    }

    boolean hasRetrieval(ObjectNode response) {
        for (var call : responseCalls(response)) if (RETRIEVE.equals(callName(call, wire))) return true;
        return false;
    }

    ObjectNode next(ObjectNode current, ObjectNode response, ObjectNode answer, int round) {
        if (!id.equals(answer.path("turn_id").stringValue(null))) throw LlmHeadroom.error();
        if ("done".equals(answer.path("action").stringValue(null))) {
            var replacement = answer.path("response");
            if (hasRetrieval(response)
                    || (!(replacement.isMissingNode() || replacement.isNull() || replacement.isObject())))
                throw LlmHeadroom.error();
            return null;
        }
        var nextRound = answer.path("round");
        if (!"redrive".equals(answer.path("action").stringValue(null))
                || round >= MAX_ROUNDS
                || !nextRound.isIntegralNumber()
                || !nextRound.canConvertToInt()
                || nextRound.intValue() != round + 1) throw LlmHeadroom.error();

        var replay = providerReplay(current, response);
        var expected = calls(replay, wire);
        var relayWire = wire == Wire.RESPONSES ? Wire.CHAT : wire;
        var history = current.path(wire.history);
        var offered = answer.path("request").path(relayWire.history);
        var prefix = wire == Wire.RESPONSES ? LlmHeadroomTranscript.responsesAsChat(history) : history;
        int start = prefix.size();
        if (!offered.isArray() || offered.size() <= start + 1 || offered.size() > start + MAX_CALLS + 1)
            throw LlmHeadroom.error();
        for (int index = 0; index < start; index++)
            if (!LlmHeadroomTranscript.sameIdentity(prefix.get(index), offered.get(index))) throw LlmHeadroom.error();

        var assistant = offered.path(start);
        if (!"assistant".equals(assistant.path("role").stringValue(null))
                || !expected.equals(calls(assistantCalls(assistant, relayWire), relayWire))) throw LlmHeadroom.error();

        var updated = current.deepCopy();
        var rows = (ArrayNode) updated.get(wire.history);
        var remaining = new HashSet<>(expected.keySet());
        if (wire == Wire.MESSAGES) {
            if (offered.size() != start + 2
                    || !"user".equals(offered.path(start + 1).path("role").stringValue(null)))
                throw LlmHeadroom.error();
            rows.addObject().put("role", "assistant").set("content", replay);
            var results = rows.addObject().put("role", "user").putArray("content");
            for (var block : offered.path(start + 1).path("content")) {
                String callId = block.path("tool_use_id").stringValue(null);
                if (!"tool_result".equals(block.path("type").stringValue(null)) || !remaining.remove(callId))
                    throw LlmHeadroom.error();
                results.addObject()
                        .put("type", "tool_result")
                        .put("tool_use_id", callId)
                        .set("content", messageResult(block.path("content")));
            }
        } else {
            if (wire == Wire.RESPONSES) {
                for (var item : responseCalls(response)) {
                    var type = item.path("type");
                    if (OpenAiResponses.matches(type, "reasoning") || OpenAiResponses.matches(type, "function_call"))
                        rows.add(item);
                }
            } else {
                var received = response.path("choices").path(0).path("message");
                var message = rows.addObject()
                        .put("role", "assistant")
                        .set("content", received.get("content"))
                        .set("tool_calls", replay);
                var reasoning = received.path("reasoning_content");
                if (reasoning.isTextual()) message.set("reasoning_content", reasoning);
            }
            for (int index = start + 1; index < offered.size(); index++) {
                var block = offered.path(index);
                String callId = block.path("tool_call_id").stringValue(null);
                if (!"tool".equals(block.path("role").stringValue(null)) || !remaining.remove(callId))
                    throw LlmHeadroom.error();
                String text = resultText(block.path("content"));
                if (wire == Wire.RESPONSES)
                    rows.addObject()
                            .put("type", "function_call_output")
                            .put("call_id", callId)
                            .put("output", text);
                else
                    rows.addObject()
                            .put("role", "tool")
                            .put("tool_call_id", callId)
                            .put("content", text);
            }
        }
        if (!remaining.isEmpty()) throw LlmHeadroom.error();
        return updated;
    }

    void cleanVisibleResponse(ObjectNode result) {
        if (hasRetrieval(result) || result.toString().contains(MARKER)) throw LlmHeadroom.error();
        if (wire == Wire.RESPONSES && result.get("tools") instanceof ArrayNode tools) {
            for (int index = tools.size() - 1; index >= 0; index--) {
                if (RETRIEVE.equals(tools.path(index).path("name").stringValue(null))) tools.remove(index);
            }
        }
    }

    // Only the validated provider reply may mix application calls with retrievals.
    // Let the model plan those calls again with the retrieved context. Never filter a relay receipt.
    private JsonNode providerReplay(ObjectNode current, ObjectNode response) {
        var blocks = responseCalls(response);
        if (wire == Wire.RESPONSES) return blocks;
        int maxCalls = wire == Wire.MESSAGES
                        && current.at("/tool_choice/disable_parallel_tool_use").asBoolean(false)
                ? 1
                : MAX_CALLS;
        var declared = new HashSet<String>();
        for (var tool : current.path("tools")) declared.add(callName(tool, wire));
        var ids = new HashSet<String>();
        var replay = JSON.createArrayNode();
        for (var block : blocks) {
            if (wire == Wire.MESSAGES && OpenAiChatJson.textEquals(block.path("type"), "text")) {
                replay.add(block);
                continue;
            }
            var id = block.path("id");
            if (!OpenAiTools.id(id) || !ids.add(id.textValue()) || ids.size() > maxCalls) throw LlmHeadroom.error();
            String name = callName(block, wire);
            if (RETRIEVE.equals(name)) replay.add(block);
            else if (!declared.contains(name)) throw LlmHeadroom.error();
        }
        return replay;
    }

    private Map<String, JsonNode> calls(JsonNode nodes, Wire format) {
        var calls = new LinkedHashMap<String, JsonNode>();
        for (var call : nodes) {
            if (format == Wire.MESSAGES && !"tool_use".equals(call.path("type").stringValue(null))) continue;
            if (format == Wire.RESPONSES
                    && !"function_call".equals(call.path("type").stringValue(null))) continue;
            if (!RETRIEVE.equals(callName(call, format)) || calls.size() >= MAX_CALLS) throw LlmHeadroom.error();
            String callId =
                    call.path(format == Wire.RESPONSES ? "call_id" : "id").stringValue(null);
            var arguments =
                    switch (format) {
                        case CHAT -> parseArguments(call.path("function").path("arguments"));
                        case MESSAGES -> call.path("input");
                        case RESPONSES -> parseArguments(call.path("arguments"));
                    };
            if (callId == null
                    || callId.isBlank()
                    || arguments == null
                    || !arguments.isObject()
                    || !arguments.path("hash").isTextual()
                    || !hashes.contains(arguments.path("hash").stringValue(null))
                    || calls.putIfAbsent(callId, arguments) != null) throw LlmHeadroom.error();
        }
        if (calls.isEmpty()) throw LlmHeadroom.error();
        return calls;
    }

    private static ObjectNode parseArguments(JsonNode arguments) {
        return arguments.isTextual()
                ? OpenAiChatJson.requestObject(arguments.stringValue(null).getBytes(StandardCharsets.UTF_8))
                : null;
    }

    private JsonNode responseCalls(ObjectNode response) {
        return switch (wire) {
            case CHAT -> response.path("choices").path(0).path("message").path("tool_calls");
            case MESSAGES -> response.path("content");
            case RESPONSES -> response.path("output");
        };
    }

    private static JsonNode assistantCalls(JsonNode row, Wire wire) {
        return row.path(wire == Wire.MESSAGES ? "content" : "tool_calls");
    }

    private static String callName(JsonNode call, Wire format) {
        return (format == Wire.CHAT ? call.path("function") : call).path("name").stringValue(null);
    }

    private static JsonNode messageResult(JsonNode content) {
        if (content.isTextual()) {
            resultText(content);
            return content;
        }
        if (!content.isArray() || content.isEmpty() || content.size() > MAX_CALLS) throw LlmHeadroom.error();
        var result = JSON.createArrayNode();
        for (var part : content) {
            if (!"text".equals(part.path("type").stringValue(null))) throw LlmHeadroom.error();
            result.addObject().put("type", "text").put("text", resultText(part.path("text")));
        }
        return result;
    }

    private static String resultText(JsonNode node) {
        String text = node.stringValue(null);
        if (text == null
                || text.isBlank()
                || text.contains(MARKER)
                || !StandardCharsets.UTF_8.newEncoder().canEncode(text)) throw LlmHeadroom.error();
        return text;
    }
}

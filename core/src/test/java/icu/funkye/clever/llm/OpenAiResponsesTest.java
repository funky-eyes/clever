package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.UPSTREAM_ERROR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiResponsesTest {
    private static final String TOOL =
            """
            "tools":[{"type":"function","name":"lookup","parameters":{"type":"object"},"strict":true}]
            """;
    private static final String RESPONSE =
            """
            {"id":"resp_1","object":"response","created_at":10,"model":"provider-private","status":"%s","output":%s}
            """;
    private static final String CALL =
            """
            {"id":"fc_1","type":"function_call","call_id":"call_1","name":"lookup","status":"%s","arguments":"%s"}
            """;

    @Test
    void requiresStatelessInputAndCorrelatesReplayResults() {
        assertThat(request("\"input\":\"hello\"").body().path("store").isBoolean())
                .isTrue();
        assertThat(request("\"input\":\"hello\"").body().path("store").booleanValue())
                .isFalse();
        var replay =
                """
                "input":[{"type":"message","role":"user","content":[{"type":"input_text","text":"你好"}]},
                  {"type":"function_call","name":"lookup","call_id":"call_1","arguments":"{}"},
                  {"type":"function_call_output","call_id":"call_1","output":"result"}]
                """;
        assertThat(request(replay).body().path("input").size()).isEqualTo(3);
        for (String unsupported : new String[] {
            "\"store\":true", "\"background\":true", "\"previous_response_id\":\"resp_1\"",
            "\"conversation\":\"conv_1\"", "\"stream\":\"true\"", "\"max_output_tokens\":3",
            "\"tool_choice\":\"required\"", "\"temperature\":1e1000"
        }) {
            assertThatThrownBy(() -> request("\"input\":\"hello\"," + unsupported))
                    .isInstanceOf(OpenAiApi.Failure.class);
        }
        assertThatThrownBy(() -> request(replay.replace("\"call_1\",\"output\"", "\"call_2\",\"output\"")))
                .isInstanceOf(OpenAiApi.Failure.class);
        assertThatThrownBy(() -> request(replay.replace(
                        "{\"type\":\"function_call_output\",\"call_id\":\"call_1\",\"output\":\"result\"}",
                        "{\"type\":\"function_call_output\",\"call_id\":\"call_1\",\"output\":\"result\"},"
                                + "{\"type\":\"function_call_output\",\"call_id\":\"call_1\",\"output\":\"result\"}")))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void acceptsCodexFunctionReplayWithoutForwardingClientHints() {
        var request = request(
                """
                "input":[{"type":"message","role":"developer","id":"msg_1",
                          "content":[{"type":"input_text","text":"Use tools"}]},
                         {"type":"function_call","name":"lookup","id":"fc_1",
                          "call_id":"call_1","arguments":"{}","status":"completed"},
                         {"type":"function_call_output","id":"output_1","call_id":"call_1","output":"result"}],
                "stream":true,"store":false,
                "client_metadata":{"session_id":"private-session","x-codex-turn-metadata":"opaque"},
                "prompt_cache_key":"private-prompt-key","include":["reasoning.encrypted_content"],
                "reasoning":{"summary":"auto","effort":"none"},
                "tools":[{"type":"function","name":"lookup","parameters":{"type":"object"},"strict":true}]
                """);
        assertThat(request.stream()).isTrue();
        assertThat(request.body().path("input").path(2).path("output").asText()).isEqualTo("result");
        assertThat(request.body().propertyNames())
                .doesNotContain("client_metadata", "prompt_cache_key", "include", "reasoning");
        assertThat(OpenAiResponsesChatBridge.request(request)
                        .path("messages")
                        .path(2)
                        .path("content")
                        .asText())
                .isEqualTo("result");
    }

    @Test
    void rejectsMalformedClientHintsAndUnimplementedControls() {
        for (String field : new String[] {
            "\"client_metadata\":[]", "\"client_metadata\":{\"session_id\":7}",
            "\"prompt_cache_key\":true", "\"prompt_cache_key\":\"\"",
            "\"include\":[\"file_search_call.results\"]", "\"include\":\"reasoning.encrypted_content\"",
            "\"reasoning\":[]", "\"reasoning\":{\"effort\":\"unknown\"}",
            "\"reasoning\":{\"summary\":\"detailed\"}"
        }) {
            assertThatThrownBy(() -> request("\"input\":\"hello\"," + field)).isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    @Test
    void acceptsSeparatelyReportedReasoningWithoutRewritingTheResponse() {
        var source = object(
                """
                {"input_tokens":100,"output_tokens":20,"total_tokens":150,"output_tokens_details":{"reasoning_tokens":30}}
                """);
        var response = JSON.createObjectNode();
        assertThat(OpenAiResponses.usage(source, response)).isEqualTo(new LlmUsageStore.Counts(100, 50, null, 150));
        assertThat(response.at("/usage/output_tokens").longValue()).isEqualTo(20);
        assertThat(response.at("/usage/output_tokens_details/reasoning_tokens").longValue())
                .isEqualTo(30);
        source.put("total_tokens", 120);
        assertThatThrownBy(() -> OpenAiResponses.usage(source, response)).isInstanceOf(OpenAiApi.Failure.class);
        source.put("total_tokens", 149);
        assertThatThrownBy(() -> OpenAiResponses.usage(source, response)).isInstanceOf(OpenAiApi.Failure.class);
        source.put("total_tokens", 120)
                .withObjectProperty("output_tokens_details")
                .put("reasoning_tokens", "30");
        assertThatThrownBy(() -> OpenAiResponses.usage(source, response)).isInstanceOf(OpenAiApi.Failure.class);
        source.remove("output_tokens_details");
        for (String field : new String[] {"input_tokens", "output_tokens", "total_tokens"}) {
            var malformed = source.deepCopy().put(field, -1);
            assertThatThrownBy(() -> OpenAiResponses.usage(malformed, response)).isInstanceOf(OpenAiApi.Failure.class);
        }
    }

    @Test
    void projectsThePublicAliasValidatesUsageAndRejectsUndeclaredCalls() {
        var request = request("\"input\":\"hello\"," + TOOL);
        var source = object(RESPONSE.formatted("completed", "[" + CALL.formatted("completed", "{}") + "]"));
        source.put("vendor_metadata", "private detail");
        var usage = source.putObject("usage")
                .put("input_tokens", 6)
                .put("output_tokens", 4)
                .put("total_tokens", 10);
        usage.putObject("input_tokens_details").put("cached_tokens", 2);
        usage.putObject("output_tokens_details").put("reasoning_tokens", 1);
        var output = OpenAiResponses.response(JSON.writeValueAsBytes(source), "public", request);
        assertThat(output.body().path("id").asText()).isEqualTo("resp_1");
        assertThat(output.body().path("model").asText()).isEqualTo("public");
        assertThat(output.body().path("output").path(0).path("call_id").asText())
                .isEqualTo("call_1");
        assertThat(output.body().toString()).doesNotContain("private");
        assertThat(output.counts()).isEqualTo(new LlmUsageStore.Counts(6, 4, 2L, 10));

        assertThatThrownBy(() -> OpenAiResponses.response(
                        JSON.writeValueAsBytes(source), "public", request("\"input\":\"hello\"")))
                .isInstanceOf(OpenAiApi.Failure.class);
        usage.put("total_tokens", Long.MAX_VALUE);
        assertThatThrownBy(() -> OpenAiResponses.response(JSON.writeValueAsBytes(source), "public", request))
                .isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void streamsCorrelatedToolArgumentsAndTerminatesOnTheCompletedEnvelope() {
        var events = new OpenAiResponseEvents("public", request("\"input\":\"hello\"," + TOOL), null);
        var created = event("response.created", 0);
        created.set("response", object(RESPONSE.formatted("in_progress", "[]")));
        assertThat(project(events, created)).contains("event: response.created", "\"model\":\"public\"");
        var added = event("response.output_item.added", 1).put("output_index", 0);
        added.set("item", object(CALL.formatted("in_progress", "")));
        project(events, added);
        var args = event("response.function_call_arguments.delta", 2)
                .put("output_index", 0)
                .put("item_id", "fc_1")
                .put("delta", "{");
        assertThat(project(events, args)).contains("\"delta\":\"{\"");
        assertThatThrownBy(() -> project(events, args)).isInstanceOf(OpenAiApi.Failure.class);
        args.put("sequence_number", 3).put("item_id", "fc_wrong");
        assertThatThrownBy(() -> project(events, args)).isInstanceOf(OpenAiApi.Failure.class);
        args.put("item_id", "fc_1").put("delta", "}");
        project(events, args);
        var done = event("response.function_call_arguments.done", 4)
                .put("output_index", 0)
                .put("item_id", "fc_1")
                .put("arguments", "{wrong}");
        assertThatThrownBy(() -> project(events, done)).isInstanceOf(OpenAiApi.Failure.class);
        project(events, done.put("arguments", "{}"));
        var item = object(CALL.formatted("completed", "{}"));
        var itemDone = event("response.output_item.done", 5).put("output_index", 0);
        itemDone.set("item", item);
        project(events, itemDone);
        var complete = event("response.completed", 6);
        var response = object(RESPONSE.formatted("completed", "[" + item + "]"));
        complete.set("response", response.put("id", "resp_wrong"));
        assertThatThrownBy(() -> project(events, complete)).isInstanceOf(OpenAiApi.Failure.class);
        response.put("id", "resp_1");
        assertThat(project(events, complete)).contains("event: response.completed", "\"arguments\":\"{}\"");
        assertThat(events.terminal()).isEqualTo(SUCCESS);
        assertThatThrownBy(() -> project(events, complete)).isInstanceOf(OpenAiApi.Failure.class);
    }

    @Test
    void rejectsEventsBeforeCreationAndTerminalSuccessWithUndeliveredItems() {
        var events = new OpenAiResponseEvents("public", request("\"input\":\"hello\""), null);
        var early = event("response.completed", 0);
        early.set("response", object(RESPONSE.formatted("completed", "[]")));
        assertThatThrownBy(() -> project(events, early)).isInstanceOf(OpenAiApi.Failure.class);
        assertThat(new String(events.error(false), StandardCharsets.UTF_8))
                .contains("event: error", "\"type\":\"error\"", "\"sequence_number\":0");
    }

    @Test
    void aCompletedResponseCarryingAnErrorIsNotASuccess() {
        var request = request("\"input\":\"hello\"");
        var completed = object(RESPONSE.formatted("completed", "[]"));
        completed
                .putObject("usage")
                .put("input_tokens", 6)
                .put("output_tokens", 4)
                .put("total_tokens", 10);
        for (var valid : List.of(completed, completed.deepCopy().putNull("error"))) {
            assertThat(OpenAiResponses.response(JSON.writeValueAsBytes(valid), "public", request)
                            .counts())
                    .isEqualTo(new LlmUsageStore.Counts(6, 4, null, 10));
        }
        var mixed = completed.deepCopy();
        mixed.putObject("error").put("code", "server_error").put("message", "private-error-detail");
        for (var invalid : List.of(
                mixed,
                completed.deepCopy().put("error", false),
                mixed.deepCopy().put("status", "failed"))) {
            assertThatThrownBy(() -> OpenAiResponses.response(JSON.writeValueAsBytes(invalid), "public", request))
                    .isInstanceOfSatisfying(OpenAiApi.Failure.class, failure -> {
                        assertThat(failure.status).isEqualTo(502);
                        assertThat(failure.code).isEqualTo("upstream_error");
                        assertThat(failure.getMessage()).doesNotContain("private-error-detail");
                    });
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aCompletedStreamEventCarryingAnErrorFailsWithoutLeakingItOrTheUsage(boolean outer) {
        var response = object(RESPONSE.formatted("completed", "[]")).putNull("error");
        response.putObject("usage")
                .put("input_tokens", 6)
                .put("output_tokens", 4)
                .put("total_tokens", 10);
        var complete = event("response.completed", 1).putNull("error").set("response", response);
        var valid = startedStream();
        assertThat(project(valid, complete)).contains("event: response.completed");
        assertThat(valid.terminal()).isEqualTo(SUCCESS);
        assertThat(valid.counts).isEqualTo(new LlmUsageStore.Counts(6, 4, null, 10));

        var events = startedStream();
        var mixed = complete.deepCopy();
        var target = outer ? mixed : mixed.withObjectProperty("response");
        target.putObject("error").put("code", "server_error").put("message", "private-error-detail");
        assertThatThrownBy(() -> project(events, mixed)).isInstanceOf(OpenAiApi.Failure.class);
        assertThat(events.terminal()).isNull();
        assertThat(events.counts).isNull();
        assertThat(new String(events.error(false), StandardCharsets.UTF_8))
                .contains("event: error", "\"code\":\"upstream_error\"", "\"sequence_number\":1")
                .doesNotContain("private-error-detail", "response.completed", "total_tokens");
    }

    @Test
    void aFailedResponseEventRetainsItsSanitizedFailure() {
        var events = startedStream();
        var failed = object(RESPONSE.formatted("failed", "[]"));
        failed.putObject("error").put("code", "private-code").put("message", "private-failed-detail");
        assertThat(project(events, event("response.failed", 1).set("response", failed)))
                .contains("event: response.failed", "\"code\":\"server_error\"")
                .doesNotContain("private-code", "private-failed-detail", "response.completed");
        assertThat(events.terminal()).isEqualTo(UPSTREAM_ERROR);
    }

    private static OpenAiResponseEvents startedStream() {
        var events = new OpenAiResponseEvents("public", request("\"input\":\"hello\""), null);
        project(events, event("response.created", 0).set("response", object(RESPONSE.formatted("in_progress", "[]"))));
        return events;
    }

    private static OpenAiResponses.Request request(String fields) {
        return OpenAiResponses.request(("{\"model\":\"public\"," + fields + "}").getBytes(StandardCharsets.UTF_8));
    }

    private static ObjectNode object(String text) {
        return (ObjectNode) JSON.readTree(text);
    }

    private static ObjectNode event(String type, int sequence) {
        return JSON.createObjectNode().put("type", type).put("sequence_number", sequence);
    }

    private static String project(OpenAiResponseEvents events, ObjectNode node) {
        return new String(events.project(JSON.writeValueAsBytes(node)), StandardCharsets.UTF_8);
    }
}

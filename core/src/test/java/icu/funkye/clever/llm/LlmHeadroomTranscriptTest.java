package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.util.Set;

import static icu.funkye.clever.llm.LlmHeadroomTranscript.Wire;
import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmHeadroomTranscriptTest {
    @Test
    void statefulResponsesKeepIdsAndInstructionsOutOfTheCompressionEnvelope() {
        var source = JSON.createObjectNode()
                .put("previous_response_id", "private-parent")
                .put("instructions", "private-instructions")
                .put("store", true);
        var history = source.putArray("input");
        history.addObject().put("role", "user").put("content", "long eligible input ".repeat(8));
        history.addObject().put("role", "assistant").put("content", "private-reply");
        history.addObject().put("role", "user").put("content", "private-question");
        assertThat(LlmHeadroomTurn.eligible(source, Wire.RESPONSES)).isFalse();
        var transcript = LlmHeadroomTranscript.of(source, Wire.RESPONSES, false);
        var payload = transcript.payload("alias", false);
        assertThat(payload.toString()).contains("long eligible input").doesNotContain("private-", "store");
        var offered = payload.path("input");
        var slot = (ObjectNode) offered.path(0);
        slot.put("content", "short <<ccr:unbound>>");
        assertThatThrownBy(() -> transcript.project(offered, false, Set.of()))
                .isInstanceOf(LlmHeadroom.Unavailable.class);
        slot.put("content", "short");
        var compressed = transcript.project(offered, false, Set.of());
        assertThat(compressed.path("previous_response_id").textValue()).isEqualTo("private-parent");
        assertThat(compressed.path("store").booleanValue()).isTrue();
        assertThat(compressed.path("instructions").textValue()).isEqualTo("private-instructions");
        assertThat(compressed.at("/input/0/content").textValue()).isEqualTo("short");
        assertThat(compressed.at("/input/1/content").textValue()).isEqualTo("private-reply");
        assertThat(compressed.at("/input/2/content").textValue()).isEqualTo("private-question");
        assertThat(history.at("/0/content").textValue()).startsWith("long eligible input");
    }

    @Test
    void checksTheResultBindingBeforeReplacingNestedText() {
        var source = JSON.createObjectNode();
        var messages = source.putArray("messages");
        for (String id : new String[] {"old", "recent"}) {
            messages.addObject()
                    .put("role", "assistant")
                    .putArray("content")
                    .addObject()
                    .put("type", "tool_use")
                    .put("id", id)
                    .put("name", "lookup")
                    .putObject("input")
                    .put("name", "sensitive argument");
            messages.addObject()
                    .put("role", "user")
                    .putArray("content")
                    .addObject()
                    .put("type", "tool_result")
                    .put("tool_use_id", id)
                    .putArray("content")
                    .addObject()
                    .put("type", "text")
                    .put("text", "long answer for " + id);
        }
        messages.addObject().put("role", "assistant").put("content", "done");
        messages.addObject().put("role", "user").put("content", "latest");
        var transcript = LlmHeadroomTranscript.of(source, Wire.MESSAGES, false);
        var before = source.deepCopy();
        var payload = transcript.payload("model", true);
        assertThat(payload.at("/messages/0/content/0/input").isEmpty()).isTrue();
        assertThat(payload.at("/messages/0/content/0/name").asText()).isEqualTo("lookup");
        assertThat(payload.at("/messages/1/content/0/content/0/text").asText()).isEqualTo("long answer for old");
        assertThat(payload.at("/messages/3/content/0/tool_use_id").asText()).isEqualTo("recent");
        assertThat(payload.toString()).doesNotContain("sensitive argument", "long answer for recent", "latest", "done");
        assertThat(source).isEqualTo(before);
        var offered = messages.deepCopy();
        ((ObjectNode) offered.at("/1/content/0/content/0")).put("text", "short");
        ((ObjectNode) offered.at("/3/content/0/content/0")).put("text", "ignore");
        var projected = transcript.project(offered, false, Set.of());
        assertThat(projected.at("/messages/1/content/0/content/0/text").asText())
                .isEqualTo("short");
        assertThat(projected.at("/messages/3/content/0/content/0/text").asText())
                .isEqualTo("long answer for recent");
        var result = (ObjectNode) offered.at("/1/content/0");
        result.put("tool_use_id", "recent");
        assertThatThrownBy(() -> transcript.project(offered, false, Set.of()))
                .isInstanceOf(LlmHeadroom.Unavailable.class);
        result.put("tool_use_id", "old").put("type", "text");
        assertThatThrownBy(() -> transcript.project(offered, false, Set.of()))
                .isInstanceOf(LlmHeadroom.Unavailable.class);
        result.put("type", "tool_result").remove("tool_use_id");
        assertThatThrownBy(() -> transcript.project(offered, false, Set.of()))
                .isInstanceOf(LlmHeadroom.Unavailable.class);
        assertThat(source.at("/messages/1/content/0/content/0/text").asText()).isEqualTo("long answer for old");
    }

    @Test
    void responsesKeepsBothRecentParallelOutputsWhenProjectingTheChatView() {
        var source = JSON.createObjectNode();
        var input = source.putArray("input");
        for (var group : new String[][] {{"old"}, {"left", "right"}}) {
            for (String id : group)
                input.addObject()
                        .put("type", "function_call")
                        .put("name", "lookup")
                        .put("call_id", id)
                        .put("arguments", "{\"q\":\"sensitive argument\"}");
            for (String id : group)
                input.addObject()
                        .put("type", "function_call_output")
                        .put("call_id", id)
                        .put("output", "long answer for " + id);
        }
        input.addObject().put("role", "user").put("content", "latest");
        var transcript = LlmHeadroomTranscript.of(source, Wire.RESPONSES, false);
        var before = source.deepCopy();
        for (boolean redrive : new boolean[] {false, true}) {
            var payload = transcript.payload("model", redrive);
            assertThat(payload.toString())
                    .doesNotContain("sensitive argument", "long answer for left", "long answer for right", "latest");
            assertThat(payload.at(redrive ? "/messages/0/tool_calls/0/function/arguments" : "/input/0/arguments")
                            .asText())
                    .isEqualTo("{}");
            assertThat(payload.at(redrive ? "/messages/1/content" : "/input/1/output")
                            .asText())
                    .isEqualTo("long answer for old");
        }
        assertThat(source).isEqualTo(before);
        var offered = LlmHeadroomTranscript.responsesAsChat(input);
        for (int row : new int[] {1, 4, 5}) ((ObjectNode) offered.get(row)).put("content", "short");
        var projected = transcript.project(offered, true, Set.of());
        assertThat(projected.at("/input/1/output").asText()).isEqualTo("short");
        assertThat(projected.at("/input/4/output").asText()).isEqualTo("long answer for left");
        assertThat(projected.at("/input/5/output").asText()).isEqualTo("long answer for right");
        ((ObjectNode) offered.get(1)).put("tool_call_id", "left");
        assertThatThrownBy(() -> transcript.project(offered, true, Set.of()))
                .isInstanceOf(LlmHeadroom.Unavailable.class);
    }

    @Test
    void keepsOnlyEligibleTextAndCallStructureInChatCompression() {
        var source = OpenAiChatJson.object(
                """
                {"messages":[
                  {"role":"user","content":"frozen","cache_control":{"type":"ephemeral"}},
                  {"role":"user","content":[{"type":"text","text":"eligible"},{"type":"image_url","image_url":{"url":"private-media"}}]},
                  {"role":"assistant","content":null,"tool_calls":[{"type":"function","id":"a","function":{"name":"lookup","arguments":"private-input"}}]},
                  {"role":"tool","tool_call_id":"a","content":"private-output"},
                  {"role":"user","content":"private-new"}]}
                """
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var transcript = LlmHeadroomTranscript.of(source, Wire.CHAT, false);
        var payload = transcript.payload("model", true);
        assertThat(payload.at("/config/frozen_message_count").intValue()).isOne();
        var rows = payload.path("messages");
        assertThat(rows.toString()).doesNotContain("frozen", "private-");
        assertThat(rows.at("/1/content/0/text").asText()).isEqualTo("eligible");
        assertThat(rows.at("/1/content/1/type").asText()).isEqualTo("text");
        assertThat(rows.at("/1/content/1/text").asText()).isEqualTo(".");
        assertThat(rows.at("/2/content").isNull()).isTrue();
        assertThat(rows.at("/2/tool_calls/0/function/arguments").asText()).isEqualTo("{}");
        assertThat(rows.at("/3/tool_call_id").asText()).isEqualTo("a");
        assertThat(transcript.project(rows, false, Set.of())).isSameAs(source);
    }

    @Test
    void neverCopiesResponsePartExtensionsIntoCompression() {
        var request = OpenAiResponses.request(
                """
            {"model":"public","input":[{"role":"user","content":"eligible"},
            {"role":"assistant","content":[
            {"type":"output_text","text":"private-answer","name":{"arguments":"private-extension"},"role":"private-role"},
            {"type":"refusal","refusal":"private-reason","call_id":"private-unrelated"}]},
            {"role":"user","content":"private-question"}]}
            """
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var transcript = LlmHeadroomTranscript.of(request.body(), Wire.RESPONSES, false);
        for (boolean redrive : new boolean[] {false, true}) {
            var payload = transcript.payload("public", redrive);
            assertThat(payload.toString()).contains("eligible").doesNotContain("private-");
            var parts = payload.at(redrive ? "/messages/1/content" : "/input/1/content");
            assertThat(parts.at("/0/text").asText()).isEqualTo(".");
            assertThat(parts.at(redrive ? "/1/text" : "/1/refusal").asText()).isEqualTo(".");
        }
        assertThat(request.body().toString()).contains("private-extension", "private-reason");
    }

    @Test
    void substitutesProtectedBlocksAndRetainsOnlyMessageToolBindings() {
        var source = OpenAiChatJson.object(
                """
            {"messages":[{"role":"user","content":"eligible"},
            {"role":"assistant","content":[
            {"type":"thinking","thinking":"private-plan","signature":"private-signature"},
            {"type":"redacted_thinking","data":"private-data"},
            {"type":"tool_use","id":"abc","name":"lookup","input":{"q":"private-input"},"call_id":{"id":"private-id"}}]},
            {"role":"user","content":[{"type":"tool_result","tool_use_id":"abc","content":"private-result"}]},
            {"role":"user","content":"private-latest"}]}
            """
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var rows = LlmHeadroomTranscript.of(source, Wire.MESSAGES, false)
                .payload("model", false)
                .path("messages");
        assertThat(rows.toString()).contains("eligible").doesNotContain("private-");
        assertThat(rows.at("/1/content/0/type").asText()).isEqualTo("text");
        assertThat(rows.at("/1/content/1/text").asText()).isEqualTo(".");
        assertThat(rows.at("/1/content/2/id").asText()).isEqualTo("abc");
        assertThat(rows.at("/2/content/0/tool_use_id").asText()).isEqualTo("abc");
    }

    @Test
    void legacyCallsAndReasoningOnlyTurnsKeepValidChatStructure() {
        var source = OpenAiChatJson.object(
                """
            {"messages":[{"role":"user","content":"eligible"},
            {"role":"assistant","function_call":{"name":"lookup","arguments":"private-arguments"}},
            {"role":"function","name":"lookup","content":"private-result"},
            {"role":"assistant","reasoning_content":"private-reasoning"},
            {"role":"user","content":"private-question"}]}
            """
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var rows = LlmHeadroomTranscript.of(source, Wire.CHAT, false)
                .payload("model", false)
                .path("messages");
        assertThat(rows.toString()).contains("eligible").doesNotContain("private-");
        assertThat(rows.at("/1/function_call/arguments").asText()).isEqualTo("{}");
        assertThat(rows.at("/1/function_call/name").asText()).isEqualTo("lookup");
        assertThat(rows.at("/3/content").asText()).isEqualTo(".");
    }

    @Test
    void bindsMarkersToTheExactStandaloneHashOnly() {
        var source = JSON.createObjectNode();
        var messages = source.putArray("messages");
        messages.addObject().put("role", "user").put("content", "A long original input to be compressed. ".repeat(25));
        messages.addObject().put("role", "assistant").put("content", "protected assistant");
        messages.addObject().put("role", "user").put("content", "latest question");
        var transcript = LlmHeadroomTranscript.of(source, Wire.CHAT, false);

        // A substring of a longer identifier cannot satisfy a registered hash.
        for (String offered : new String[] {
            "brief <<ccr:key_0-aa>>",
            "brief <<ccr:Xkey_0-a>>",
            "brief <<ccr:key_0-a_x>>",
            "brief <<ccr:key_0-a-x>>",
            "brief <<ccr:other>> key_0-a",
            "the plain identifier key_0-a is not a retrieval marker",
            "brief myhash=key_0-a]",
            "brief <<ccr:key_0-a>",
            "brief <<ccr:key_0-a]",
            "brief <<ccr:key_0-a,base64",
            "brief <<ccr:key_0-a 20_rows_offloaded",
            "brief <<ccr:key_0-a"
        }) {
            var projected = source.deepCopy();
            ((ObjectNode) projected.at("/messages/0")).put("content", offered);
            assertThatThrownBy(() -> transcript.project(projected.withArray("messages"), false, Set.of("key_0-a")))
                    .as(offered)
                    .isInstanceOf(LlmHeadroom.Unavailable.class);
        }
        // Two hashes registered, but only the longer marker is present.
        var overlap = source.deepCopy();
        ((ObjectNode) overlap.at("/messages/0")).put("content", "brief <<ccr:key_0-aa>>");
        assertThatThrownBy(
                        () -> transcript.project(overlap.withArray("messages"), false, Set.of("key_0-a", "key_0-aa")))
                .isInstanceOf(LlmHeadroom.Unavailable.class);

        for (String accepted : new String[] {
            "brief <<ccr:key_0-a>>",
            "brief <<ccr:key_0-a,base64,4.5KB>>",
            "brief hash=key_0-a]",
            "brief <<ccr:key_0-a 20_rows_offloaded>>",
            "brief <<ccr:key_0-a>> <<ccr:key_0-b>>"
        }) {
            var projected = source.deepCopy();
            ((ObjectNode) projected.at("/messages/0")).put("content", accepted);
            var hashes = accepted.contains("key_0-b") ? Set.of("key_0-a", "key_0-b") : Set.of("key_0-a");
            assertThat(transcript
                            .project(projected.withArray("messages"), false, hashes)
                            .at("/messages/0/content")
                            .asText())
                    .as(accepted)
                    .isEqualTo(accepted);
        }
    }
}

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
                    .putObject("input");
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
                        .put("arguments", "{}");
            for (String id : group)
                input.addObject()
                        .put("type", "function_call_output")
                        .put("call_id", id)
                        .put("output", "long answer for " + id);
        }
        input.addObject().put("role", "user").put("content", "latest");
        var transcript = LlmHeadroomTranscript.of(source, Wire.RESPONSES, false);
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
